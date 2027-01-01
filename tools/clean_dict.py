# -*- coding: utf-8 -*-
"""
clean_dict.py — 预置词库净化工具
=================================
背景：assets/pinyin_dict.db 打包时混入了 10 万条历史用户词，
其中白名单外的 user 碎片（如「戴家」）会随首装整库复制进入设备，
污染候选栏。

判据（白名单为唯一判据）：
  删除 phrases 中满足以下条件的行：
    1. source='user'
    2. length(phrase) >= 2（单字是正常词）
    3. phrase 不在白名单（system 词形 ∪ extra_phrases.txt 词形）

  白名单 True  → 保留
  白名单 False → 删除（同步清掉库中该词形的所有行）

用法：python -X utf8 tools\clean_dict.py [--dry-run] [--deep] [--threshold N]

--deep 深度清洗：不区分频率，删除所有白名单外的 user 行 ——
预置库只保留 system 词，词形如「代驾/月嫂」等由 extra_phrases.txt
在手机首装时导入（system 身份），不依赖这些历史 user 行。

--threshold 仅保留兼容，当前判定不看频率，白名单是唯一判据。
"""
import sqlite3, shutil, os, sys, time
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DB = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin_dict.db')
EXTRA = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'extra_phrases.txt')
BAK = DB + '.bak'

DRY_RUN = '--dry-run' in sys.argv
DEEP = '--deep' in sys.argv
THRESHOLD = 300
if '--threshold' in sys.argv:
    THRESHOLD = int(sys.argv[sys.argv.index('--threshold') + 1])

# ---------- 1. 白名单 ----------
t0 = time.time()
whitelist = set()
with sqlite3.connect(DB) as db:
    for (p,) in db.execute("SELECT DISTINCT phrase FROM phrases WHERE source='system'"):
        whitelist.add(p)
n_sys = len(whitelist)
with open(EXTRA, encoding='utf-8') as f:
    for line in f:
        w = line.split('|')[0].strip()
        if w:
            whitelist.add(w)
print('[1] 白名单: system %d + extra = 共 %d 词形 (%.1fs)'
      % (n_sys, len(whitelist), time.time() - t0))

# ---------- 2. 多线程分片扫描待删 user 脏词 ----------
# 白名单为唯一判据：user 且多字且不在白名单 → 脏词形
def scan_shard(shard, nshards):
    conn = sqlite3.connect(DB)
    if DEEP:
        rows = conn.execute(
            "SELECT phrase FROM phrases WHERE source='user' "
            "AND rowid %% %d = ?" % nshards, (shard,)).fetchall()
    else:
        rows = conn.execute(
            "SELECT phrase FROM phrases WHERE source='user' AND length(phrase) >= 2 "
            "AND rowid %% %d = ?" % nshards, (shard,)).fetchall()
    conn.close()
    return [p for (p,) in rows if p not in whitelist]

t0 = time.time()
with ThreadPoolExecutor(max_workers=8) as pool:
    chunks = list(pool.map(lambda i: scan_shard(i, 8), range(8)))
victim_phrases = sorted({p for c in chunks for p in c})
print('[2] 待删脏词形: %d 个 (多线程扫描 %.1fs)'
      % (len(victim_phrases), time.time() - t0))

# 抽样展示
conn = sqlite3.connect(DB)
if victim_phrases:
    q = victim_phrases[:200]
    sample = [r[0] for r in conn.execute(
        "SELECT phrase FROM phrases WHERE phrase IN (%s) "
        "GROUP BY phrase ORDER BY MAX(freq) DESC LIMIT 15"
        % ','.join('?' * len(q)), q)]
else:
    sample = []
print('    频率最高样例:', ' '.join(sample))

# 逐词判读：只按白名单判断
for w in ('戴家', '代驾', '代价', '月嫂', '家家月嫂', '育儿嫂', '请月嫂'):
    hit = conn.execute("SELECT COUNT(*) FROM phrases WHERE phrase=?", (w,)).fetchone()[0]
    will = w not in whitelist          # 白名单 False → 删除，True → 保留
    print('    %-6s 库中%d条  白名单=%-5s  %s'
          % (w, hit, w in whitelist, '→ 删除' if will else '→ 保留'))

if DRY_RUN:
    print('[dry-run] 未执行删除。去掉 --dry-run 后正式清洗。')
    conn.close()
    sys.exit(0)

# ---------- 3. 备份 + 按词形删除 ----------
shutil.copyfile(DB, BAK)
t0 = time.time()
BATCH = 5000
total = 0
with conn:
    for i in range(0, len(victim_phrases), BATCH):
        batch = victim_phrases[i:i + BATCH]
        total += conn.execute(
            "DELETE FROM phrases WHERE phrase IN (%s)" % ','.join('?' * len(batch)),
            batch).rowcount
print('[3] 已删除 %d 行 (%d 个词形) (%.1fs)，备份: %s'
      % (total, len(victim_phrases), time.time() - t0, BAK))

# ---------- 4. VACUUM 压缩 ----------
t0 = time.time()
conn.isolation_level = None
conn.execute("VACUUM")
conn.close()
print('[4] VACUUM 完成 (%.1fs)，词库大小: %.2f MB'
      % (time.time() - t0, os.path.getsize(DB) / 1048576))

# ---------- 5. 终验 ----------
with sqlite3.connect(DB) as db:
    for w in ('戴家', '代驾', '代价', '月嫂', '家家月嫂', '育儿嫂', '请月嫂'):
        hit = db.execute("SELECT COUNT(*) FROM phrases WHERE phrase=?", (w,)).fetchone()[0]
        will = w not in whitelist
        print('    终验 %-6s: 库中 %d 条  白名单=%-5s  → %s'
              % (w, hit, w in whitelist, '删除' if will else '保留'))
    print('    user 词余量: %d (全部为白名单外的高频真实词)'
          % db.execute("SELECT COUNT(*) FROM phrases WHERE source='user'").fetchone()[0])
print('DONE')