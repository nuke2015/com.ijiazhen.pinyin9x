# -*- coding: utf-8 -*-
"""
merge_user_db.py — 把 user.db 的用户增量数据合并进 pinyin_dict.db
================================================================
合并策略：所有导入内容（含 freq / updated_at）一律以 user.db 的数值为准：
  1. phrases：仅 user.db 中 source='user' 的用户热词
       - 已存在 (digit_seq, phrase)：freq、updated_at 直接覆盖为 user.db 的值
       - 不存在：插入，source='user'
  2. ngram_adjacency（邻接词）：
       - 已存在 (context, next_word)：freq、updated_at 直接覆盖为 user.db 的值
       - 不存在：插入
  3. favorites（收藏夹）：按 text 去重，仅插入目标库没有的
  4. clipboard（剪切记录）：按 text 去重，仅插入目标库没有的
全程单事务、幂等（可重复执行结果一致）；备份写在 tools/ 下避免打进 APK。

用法：
  python -X utf8 tools/merge_user_db.py --dry-run   # 只统计，不写入
  python -X utf8 tools/merge_user_db.py             # 执行合并
  python -X utf8 tools/merge_user_db.py --src PATH --dst PATH
"""
import os, sys, sqlite3, shutil, time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, 'tools', 'user.db')
# 默认合并到 tools/pinyin_dict.db，便于在 index.html demo 里先验证；
# 验证 OK 后再手动复制到 app/src/main/assets/pinyin_dict.db（或用 --dst 指定）
DST = os.path.join(ROOT, 'tools', 'pinyin_dict.db')


def get_arg(flag):
    return sys.argv[sys.argv.index(flag) + 1] if flag in sys.argv else None


def table_exists(conn, name):
    return conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone() is not None


def main():
    dry = '--dry-run' in sys.argv
    src = get_arg('--src') or SRC
    dst = get_arg('--dst') or DST

    for p in (src, dst):
        if not os.path.exists(p):
            print('[ERROR] 文件不存在: %s' % p)
            return

    u = sqlite3.connect(src)
    d = sqlite3.connect(dst)
    u.row_factory = sqlite3.Row
    d.row_factory = sqlite3.Row
    t0 = time.time()

    # ---- 预览统计 ----
    u_ps = {(r['digit_seq'], r['phrase']): (r['freq'], r['updated_at'])
            for r in u.execute("SELECT digit_seq, phrase, freq, updated_at FROM phrases WHERE source='user'")}
    d_ps = {(r['digit_seq'], r['phrase']): (r['freq'], r['updated_at'])
            for r in d.execute('SELECT digit_seq, phrase, freq, updated_at FROM phrases')}
    ps_ins = [k for k in u_ps if k not in d_ps]
    ps_upd = [k for k in u_ps if k in d_ps and
              (u_ps[k][0] != d_ps[k][0] or (u_ps[k][1] or 0) != (d_ps[k][1] or 0))]

    u_adj = {(r['context'], r['next_word']): (r['freq'], r['updated_at'])
             for r in u.execute('SELECT context, next_word, freq, updated_at FROM ngram_adjacency')}
    d_adj = {(r['context'], r['next_word']): (r['freq'], r['updated_at'])
             for r in d.execute('SELECT context, next_word, freq, updated_at FROM ngram_adjacency')}
    adj_ins = [k for k in u_adj if k not in d_adj]
    adj_upd = [k for k in u_adj if k in d_adj and
               (u_adj[k][0] != d_adj[k][0] or (u_adj[k][1] or 0) != (d_adj[k][1] or 0))]

    u_fav = {r['text']: (r['timestamp'], r['pinned'])
             for r in u.execute('SELECT text, timestamp, pinned FROM favorites')} if table_exists(u, 'favorites') else {}
    d_fav = {r['text'] for r in d.execute('SELECT text FROM favorites')} if table_exists(d, 'favorites') else set()
    fav_ins = [k for k in u_fav if k not in d_fav]

    u_clip = {r['text']: r['timestamp']
              for r in u.execute('SELECT text, timestamp FROM clipboard')} if table_exists(u, 'clipboard') else {}
    d_clip = {r['text'] for r in d.execute('SELECT text FROM clipboard')} if table_exists(d, 'clipboard') else set()
    clip_ins = [k for k in u_clip if k not in d_clip]

    print('源库: %s' % src)
    print('目标: %s' % dst)
    print('用户热词(source=user): 共 %d | 新增 %d，更新 %d' % (len(u_ps), len(ps_ins), len(ps_upd)))
    print('邻接词: 共 %d | 新增 %d，更新 %d' % (len(u_adj), len(adj_ins), len(adj_upd)))
    print('收藏夹: 共 %d | 新增 %d' % (len(u_fav), len(fav_ins)))
    print('剪切记录: 共 %d | 新增 %d' % (len(u_clip), len(clip_ins)))
    print('预览耗时 %.1fs' % (time.time() - t0))

    if dry:
        print('[dry-run] 未写入')
        u.close(); d.close()
        return

    # ---- 备份目标库到 tools/ ----
    bak = os.path.join(ROOT, 'tools', 'pinyin_dict.db.bak')
    d.close()
    shutil.copyfile(dst, bak)
    d = sqlite3.connect(dst)
    d.row_factory = sqlite3.Row

    t1 = time.time()
    c = d.cursor()
    merged_ps = merged_adj = merged_fav = merged_clip = 0

    try:
        c.execute('BEGIN')

        # 1. 用户热词：freq、updated_at 直接覆盖为 user.db 的数值
        for (ds, phrase), (freq, ua) in u_ps.items():
            row = c.execute(
                'SELECT 1 FROM phrases WHERE digit_seq=? AND phrase=?', (ds, phrase)).fetchone()
            if row:
                c.execute('UPDATE phrases SET freq=?, updated_at=? WHERE digit_seq=? AND phrase=?',
                          (freq, ua, ds, phrase))
            else:
                c.execute("INSERT INTO phrases (digit_seq, phrase, freq, source, updated_at) "
                          "VALUES (?, ?, ?, 'user', ?)", (ds, phrase, freq, ua))
            merged_ps += 1

        # 2. 邻接词：freq、updated_at 直接覆盖为 user.db 的数值
        for (ctx, nxt), (freq, ua) in u_adj.items():
            row = c.execute(
                'SELECT 1 FROM ngram_adjacency WHERE context=? AND next_word=?', (ctx, nxt)).fetchone()
            if row:
                c.execute('UPDATE ngram_adjacency SET freq=?, updated_at=? WHERE context=? AND next_word=?',
                          (freq, ua, ctx, nxt))
            else:
                c.execute('INSERT INTO ngram_adjacency (context, next_word, freq, updated_at) '
                          'VALUES (?, ?, ?, ?)', (ctx, nxt, freq, ua))
            merged_adj += 1

        # 3. 收藏夹：按 text 去重
        for text, (ts, pinned) in u_fav.items():
            if not c.execute('SELECT 1 FROM favorites WHERE text=?', (text,)).fetchone():
                c.execute('INSERT INTO favorites (text, timestamp, pinned) VALUES (?, ?, ?)',
                          (text, ts, pinned or 0))
                merged_fav += 1

        # 4. 剪切记录：按 text 去重
        for text, ts in u_clip.items():
            if not c.execute('SELECT 1 FROM clipboard WHERE text=?', (text,)).fetchone():
                c.execute('INSERT INTO clipboard (text, timestamp) VALUES (?, ?)', (text, ts))
                merged_clip += 1

        c.execute('COMMIT')
    except Exception:
        c.execute('ROLLBACK')
        raise

    integrity = c.execute('PRAGMA integrity_check').fetchone()[0]
    print('合并完成 %.1fs：用户热词 %d，邻接词 %d，收藏 +%d，剪切 +%d，integrity=%s'
          % (time.time() - t1, merged_ps, merged_adj, merged_fav, merged_clip, integrity))
    print('备份: %s' % bak)
    u.close(); d.close()


if __name__ == '__main__':
    main()
