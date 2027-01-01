# -*- coding: utf-8 -*-
"""
sanitize_dict.py — 对 pinyin_dict.db 脱敏，生成可安全开源的干净词库
====================================================================
脱敏策略（白名单重建，而不是就地 DELETE）：
  - 全量保留：android_metadata、chars、phrases（含 source='user' 的 51015 条用户词，
    freq / source / updated_at 原样保留，保证用户词继续可更新、可命中）
  - 清空含用户个人隐私的表（保留空表结构，保证 app 代码不报错）：
      favorites       用户收藏（可能含手机号、姓名、业务文案）
      clipboard       用户剪贴板 / 复制过的文本
      hot_sentences   用户热句
      ngram_adjacency 个人输入产生的邻接词
  - 自增 id 从 1 重新编号，不复制 sqlite_sequence
  - 输出到全新文件而非覆盖源库：物理上不留 freelist / 未用 cell 的明文残留，
    因此源库里删掉的手机号、收藏内容无法从开源文件二进制中恢复。
  - 生成后自检：integrity_check + 隐私表必须为空 + 敏感串（手机号、收藏/剪贴板片段）
    在输出文件字节中出现次数必须为 0，否则报错并删除输出文件。

用法：
  python -X utf8 tools/sanitize_dict.py --dry-run   # 只统计将被清除的隐私数据，不写文件
  python -X utf8 tools/sanitize_dict.py             # 生成 tools/pinyin_dict.sanitized.db
  python -X utf8 tools/sanitize_dict.py --dst PATH  # 指定输出路径
  python -X utf8 tools/sanitize_dict.py --in-place  # 脱敏后替换源库（不保留含隐私的备份）
"""
import os
import re
import sys
import time
from pathlib import Path
import sqlite3

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC = os.path.join(ROOT, 'tools', 'pinyin_dict.db')
DST = os.path.join(ROOT, 'tools', 'pinyin_dict.sanitized.db')

# 白名单：保留的表 -> INSERT 时选取的列 + 过滤条件（None 表示全量）
# 不带 id 列，让自增主键从 1 重新编号，避免残留用户词规模信息
KEEP = [
    ('android_metadata', 'locale', None),
    ('chars', 'hanzi,pinyin,freq,digit_seq', None),
    ('phrases', 'digit_seq,phrase,freq,source,updated_at', None),
]
# 只保留空表结构的隐私表
EMPTY_TABLES = ['favorites', 'clipboard', 'hot_sentences', 'ngram_adjacency']


def get_arg(flag):
    return sys.argv[sys.argv.index(flag) + 1] if flag in sys.argv else None


def table_exists(conn, name):
    return conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)
    ).fetchone() is not None


def ro_uri(path):
    """以只读 URI 打开源库，避免误写。"""
    return Path(path).resolve().as_uri() + '?mode=ro'


def collect_markers(src):
    """从源库隐私数据中提取敏感串探针（手机号、收藏/剪贴板文本片段）。"""
    markers = set()
    phone_re = re.compile(r'1[3-9]\d{9}')
    # 探针只取自将被清空的隐私表，不取 phrases（phrases 全量保留，本身会留在输出里）
    for tbl, col in [('favorites', 'text'), ('clipboard', 'text'),
                     ('hot_sentences', 'sentence'),
                     ('ngram_adjacency', 'context'), ('ngram_adjacency', 'next_word')]:
        if not table_exists(src, tbl):
            continue
        for (val,) in src.execute('SELECT %s FROM %s' % (col, tbl)):
            if not val:
                continue
            for m in phone_re.findall(val):
                markers.add(m)
            if tbl in ('favorites', 'clipboard') and len(val) >= 12:
                s = re.sub(r'\s+', ' ', val).strip()
                if len(s) >= 12:
                    markers.add(s[:24])
    return sorted(markers)


def main():
    dry = '--dry-run' in sys.argv
    in_place = '--in-place' in sys.argv
    src = get_arg('--src') or SRC
    dst = src if in_place else (get_arg('--dst') or DST)

    if not os.path.exists(src):
        print('[ERROR] 源库不存在: %s' % src)
        return 1
    if not dry and os.path.abspath(src) == os.path.abspath(dst) and not in_place:
        print('[ERROR] 输出路径与源库相同，若就地脱敏请显式加 --in-place')
        return 1

    src = os.path.abspath(src)
    dst = os.path.abspath(dst)
    s = sqlite3.connect(ro_uri(src), uri=True)
    t0 = time.time()

    # ---- 隐私数据统计 ----
    print('=== 源库：%s (%.2f MB) ===' % (src, os.path.getsize(src) / 1048576))
    priv_counts = {}
    for tbl in EMPTY_TABLES:
        priv_counts[tbl] = s.execute('SELECT COUNT(*) FROM %s' % tbl).fetchone()[0] if table_exists(s, tbl) else 0
    user_phrases = s.execute("SELECT COUNT(*) FROM phrases WHERE source!='system'").fetchone()[0]
    sys_phrases = s.execute("SELECT COUNT(*) FROM phrases WHERE source='system'").fetchone()[0]
    chars_cnt = s.execute('SELECT COUNT(*) FROM chars').fetchone()[0]
    for tbl, n in priv_counts.items():
        print('  清除 %-16s %8d 行' % (tbl, n))
    print('  保留 %-16s %8d 行' % ('chars', chars_cnt))
    print('  保留 %-16s %8d 行 (system %d + user %d)'
          % ('phrases', sys_phrases + user_phrases, sys_phrases, user_phrases))

    if dry:
        print('\n[DRY-RUN] 未写任何文件。')
        s.close()
        return 0

    # ---- 在临时文件中白名单重建 ----
    tmp = dst + '.tmp'
    for p in (tmp,):
        if os.path.exists(p):
            os.remove(p)
    d = sqlite3.connect(tmp, uri=True)
    d.execute('ATTACH DATABASE ? AS src', (ro_uri(src),))

    # 按 sqlite_master 原始顺序创建表与索引（跳过 sqlite_sequence，由其自动生成）
    objects = s.execute(
        "SELECT type,name,sql FROM sqlite_master WHERE sql IS NOT NULL "
        "AND name!='sqlite_sequence' ORDER BY rowid"
    ).fetchall()
    tables = [(name, sql) for typ, name, sql in objects if typ == 'table']
    indexes = [(name, sql) for typ, name, sql in objects if typ == 'index']

    for name, sql in tables:
        d.execute(sql)
    for name, cols, where in KEEP:
        if not table_exists(d, name):
            continue
        sql = 'INSERT INTO main.%s(%s) SELECT %s FROM src.%s' % (name, cols, cols, name)
        if where:
            sql += ' WHERE ' + where
        d.execute(sql)
    for name, sql in indexes:
        d.execute(sql)
    d.commit()

    # ---- 自检 ----
    problems = []
    ic = d.execute('PRAGMA integrity_check').fetchone()[0]
    if ic != 'ok':
        problems.append('integrity_check=%s' % ic)
    for tbl in EMPTY_TABLES:
        if table_exists(d, tbl):
            n = d.execute('SELECT COUNT(*) FROM %s' % tbl).fetchone()[0]
            if n:
                problems.append('%s 仍有 %d 行' % (tbl, n))
    # phrases 全量保留：行数与 source 分布必须与源库完全一致
    d_ps = d.execute('SELECT COUNT(*), SUM(source=\'system\'), SUM(source!=\'system\') FROM phrases').fetchone()
    if d_ps != (sys_phrases + user_phrases, sys_phrases, user_phrases):
        problems.append('phrases 全量保留校验失败: 目标 %s != 源 (system=%d, user=%d)'
                        % (d_ps, sys_phrases, user_phrases))

    d.execute('DETACH DATABASE src')
    d.close()
    s.close()

    # 字节级敏感串残留检查（防止任何明文从空闲页/索引残留）
    markers = collect_markers(sqlite3.connect(ro_uri(src), uri=True))
    with open(tmp, 'rb') as f:
        data = f.read()
    hits = [m for m in markers if m.encode('utf-8') in data]
    if hits:
        problems.append('输出文件命中 %d 个敏感串，例如: %s' % (len(hits), hits[:3]))

    if problems:
        os.remove(tmp)
        print('\n[ERROR] 脱敏自检未通过，已删除临时文件：')
        for p in problems:
            print('  -', p)
        return 1

    # ---- 落盘 ----
    if in_place:
        os.replace(tmp, src)
        final = src
    else:
        os.replace(tmp, dst)
        final = dst

    print('\n[OK] 脱敏完成，耗时 %.1fs' % (time.time() - t0))
    print('  输出：%s (%.2f MB)' % (final, os.path.getsize(final) / 1048576))
    print('  校验：integrity_check=ok · 隐私表全空 · 敏感串探针 %d 个命中 0 · 无自增规模残留'
          % len(markers))
    if in_place:
        print('  注意：源库已就地覆盖，且未保留含隐私的备份。')
    return 0


if __name__ == '__main__':
    sys.exit(main())
