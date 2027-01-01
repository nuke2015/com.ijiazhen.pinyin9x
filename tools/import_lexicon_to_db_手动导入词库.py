# -*- coding: utf-8 -*-
"""
import_lexicon_to_db.py — 把 merged_lexicon_formatted.txt 导入 pinyin_dict.db
========================================================================
解决「nihao 只出 4 个候选 / 你好、恭喜发财 等词打不出来」：
  txt 里有 62.9 万词（含你好、恭喜发财），但 app 只读 db，txt 未被导入，
  导致 phrases 表缺这些词条。本脚本按拼音映射 digit_seq，幂等写入 phrases。

规则与 app 一致（DictDBHelper.EXTRA_LETTER_TO_DIGIT / PinyinEngine.LETTER_TO_DIGIT）：
  a-c→2 d-f→3 g-i→4 j-l→5 m-o→6 p-s→7 t-v→8 w-z→9
  仅导入拼音全为 a-z 的行；INSERT OR IGNORE 依赖 UNIQUE(digit_seq, phrase)，
  source='system'，不覆盖已有记录（含用户词频）。

用法：
  python -X utf8 tools/import_lexicon_to_db.py --dry-run   # 只统计影响，不写入
  python -X utf8 tools/import_lexicon_to_db.py             # 导入到 assets/pinyin_dict.db
  python -X utf8 tools/import_lexicon_to_db.py --max 5000  # 只导入频率最高的前 5000 个新词
  python -X utf8 tools/import_lexicon_to_db.py --db PATH   # 指定目标 db
"""
import os, sys, sqlite3, shutil, time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LEX = os.path.join(ROOT, 'tools', 'merged_lexicon_formatted.txt')
DEFAULT_DB = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin_dict.db')
BATCH = 20000

GROUPS = {2: 'abc', 3: 'def', 4: 'ghi', 5: 'jkl', 6: 'mno', 7: 'pqrs', 8: 'tuv', 9: 'wxyz'}
L2D = {ord(c) - 97: d for d, g in GROUPS.items() for c in g}


def to_digit_seq(pinyin):
    sb = []
    for c in pinyin:
        i = ord(c) - 97
        if i < 0 or i >= 26:
            return None
        sb.append(str(L2D[i]))
    return ''.join(sb) if sb else None


def get_arg(flag):
    return sys.argv[sys.argv.index(flag) + 1] if flag in sys.argv else None


def main():
    dry = '--dry-run' in sys.argv
    max_new = int(get_arg('--max')) if get_arg('--max') else 0
    target_db = get_arg('--db') or DEFAULT_DB

    t0 = time.time()
    conn = sqlite3.connect(target_db)
    existing = {(ds, p) for (ds, p) in conn.execute('SELECT digit_seq, phrase FROM phrases')}
    print('目标 db: %s' % target_db)
    print('现有 phrases: %d 条' % len(existing))

    # 解析 txt，计算可新增的 (digit_seq, phrase, freq)
    todo = []
    seen = set()
    bad = 0
    with open(LEX, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith('#'):
                continue
            parts = line.split('|')
            if len(parts) != 3:
                bad += 1
                continue
            phrase, pinyin, freq_s = parts[0].strip(), parts[1].strip(), parts[2].strip()
            ds = to_digit_seq(pinyin)
            try:
                freq = int(freq_s)
            except ValueError:
                bad += 1
                continue
            if not ds or not phrase:
                bad += 1
                continue
            key = (ds, phrase)
            if key in existing or key in seen:
                continue
            seen.add(key)
            todo.append((ds, phrase, freq))
    print('解析完成 %.1fs：可新增 %d 条，跳过非法/注释 %d 行' % (time.time() - t0, len(todo), bad))

    # 若限定了新增条数，按频率降序取前 max_new
    if max_new and len(todo) > max_new:
        todo.sort(key=lambda x: -x[2])
        todo = todo[:max_new]
        print('按 --max %d 截取后：%d 条' % (max_new, len(todo)))

    # 展示 nihao(64426) 的预期变化
    sample = [p for ds, p, _ in todo if ds == '64426']
    print('其中 64426(nihao) 新增 %d 条: %s' % (len(sample), ' '.join(sample[:20])))

    if dry:
        print('[dry-run] 未写入')
        conn.close()
        return

    # 备份放到 tools/ 下，避免落在 assets/ 里被一起打包进 APK
    bak = os.path.join(ROOT, 'tools', 'pinyin_dict.db.bak')
    conn.close()
    shutil.copyfile(target_db, bak)
    conn = sqlite3.connect(target_db)
    t1 = time.time()
    with conn:
        for i in range(0, len(todo), BATCH):
            conn.executemany(
                "INSERT OR IGNORE INTO phrases (digit_seq, phrase, freq, source, updated_at) "
                "VALUES (?,?,?,'system',0)", todo[i:i + BATCH])
    conn.execute('VACUUM')
    total = conn.execute('SELECT COUNT(*) FROM phrases').fetchone()[0]
    integrity = conn.execute('PRAGMA integrity_check').fetchone()[0]
    conn.close()
    print('导入 %d 条完成，耗时 %.1fs，phrases 增至 %d，integrity=%s，备份: %s'
          % (len(todo), time.time() - t1, total, integrity, bak))


if __name__ == '__main__':
    main()
