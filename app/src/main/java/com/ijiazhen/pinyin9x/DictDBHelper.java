package com.ijiazhen.pinyin9x;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.*;
import java.util.*;

/**
 * 词库数据库管理器
 * 首次启动从 assets 复制预构建 SQLite 数据库到应用私有目录
 */
public class DictDBHelper {

    private static final String DB_NAME = "pinyin_dict.db";
    private static DictDBHelper instance;
    private SQLiteDatabase db;
    private final String dbPath;

    // ====== [词库版本化-2026-11-02] ======
    // 意图：修复「装过旧版后新词库永不生效」。旧逻辑只在 db 文件不存在时才复制
    // assets，已安装的设备永远拿不到新版词库 —— 这是"很多日常用词打不出来"的总闸门：
    // 系统词库仅 37637 条，抽查 88 个日常二字词缺失 56 个(63.6%)，
    // 代价/代驾/上班/代理/价值/价格/保姆/护理/合同/地址 等均不在系统词库内。
    // 现改为记录已升级到的版本号，落后时增量合并 assets 中的系统词（不覆盖用户词）。
    private static final String PREFS_NAME = "dict_meta";
    private static final String KEY_DICT_VERSION = "dict_version";
    // 每次更新 assets/pinyin_dict.db 或 assets/extra_phrases.txt 后，请 +1 以触发老设备补词
    // [修复-2026-12-22 11:55:00] 意图：2→3 触发老设备重新导入补充词表，
    //   一并覆盖上一轮代价/代驾修复与本轮常用成语补充（一举两得/岁月静好等）。
    private static final int DICT_VERSION = 3;

    //新增对外获取方法
    public static DictDBHelper getInstance(){
        return instance;
    }

    private DictDBHelper(Context ctx) {
        dbPath = ctx.getDatabasePath(DB_NAME).getAbsolutePath();
        // [词库版本化-2026-11-02] 区分「首次安装」与「老库升级」，后者需增量补词
        boolean freshCopy = !new File(dbPath).exists();
        if (freshCopy) {
            copyFromAssets(ctx);
        }
        int localVer = freshCopy ? 0
                : ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                     .getInt(KEY_DICT_VERSION, 0);
        db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE);
        // [性能优化-2026-11-18] 启用 WAL：词库写入已移到后台线程，WAL 让 UI 线程的
        // 候选查询与后台写入并发进行，避免写事务持锁阻塞打字。minSdk 21 原生支持。
        try {
            db.enableWriteAheadLogging();
        } catch (Exception ignored) {
            // 个别设备不支持时退回默认 rollback journal，功能不受影响
        }
        db.execSQL("CREATE TABLE IF NOT EXISTS clipboard (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "text TEXT NOT NULL, " +
            "timestamp INTEGER NOT NULL)");
        db.execSQL("CREATE TABLE IF NOT EXISTS favorites (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "text TEXT NOT NULL, " +
            "timestamp INTEGER NOT NULL, " +
            "pinned INTEGER DEFAULT 0)");
        // [移除热句功能-2026-08-05 05:27:52] 已删除 hot_sentences 建表语句（新库不再创建该表，老库数据保留）
        // 2026-08-02: N-Gram 邻接词表 — 记录词与词的上下文跟随关系
        // 例如用户输入"你好"后接着输入"我们是"，记录 (你好, 我们是, freq)
        db.execSQL("CREATE TABLE IF NOT EXISTS ngram_adjacency (" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "context TEXT NOT NULL, " +      // 上文（已上屏的最后一个词）
            "next_word TEXT NOT NULL, " +    // 跟随词
            "freq INTEGER NOT NULL DEFAULT 1, " +
            "updated_at INTEGER NOT NULL, " +
            "UNIQUE(context, next_word))");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ngram_context ON ngram_adjacency(context)");
        // [性能优化-2026-11-18] 候选查询索引：
        // phrases 原本只有 UNIQUE(digit_seq, phrase) 隐式索引，ORDER BY freq 仍需临时排序；
        // chars 若无拼音索引，IN + ORDER BY 会退化为全表扫描 + 排序。
        // IF NOT EXISTS 保证只在首次创建；try-catch 防止老库字段异常拖垮输入法启动。
        try {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_phrases_digit_seq_freq ON phrases(digit_seq, freq)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_chars_pinyin_freq ON chars(pinyin, freq)");
        } catch (Exception ignored) {
            // 老库结构异常时保留原有查询路径，不影响可用性
        }
        // [垃圾词清理-2026-11-02] 标准词形白名单：用于识别「手误产生的非词碎片」
        db.execSQL("CREATE TABLE IF NOT EXISTS system_lexicon (phrase TEXT PRIMARY KEY)");
        // [崩溃修复-2026-11-02] 用户手动保名词表，永久免疫清理。
        // 必须与 system_lexicon 分开：后者在每次词库升级时被 DELETE 重建，
        // 保名词若写进去会被静默清空。
        // 【关键】建表语句此前缺失，而清理判据 JUNK_WHERE 引用了本表，
        // 导致清理时抛 SQLiteException("no such table: protected_lexicon")，
        // 异常发生在后台线程且无捕获 → 线程死掉、等待框永不消失、一条都没删。
        db.execSQL("CREATE TABLE IF NOT EXISTS protected_lexicon (phrase TEXT PRIMARY KEY)");
        // [清理再生防护-2026-11-02] 已清理过的手误碎片黑名单。
        // 仅靠删除不够：unknownRun 兜底会在用户下次手误时把它原样学回来，
        // 表现为「清完了过两天戴家又出现」。故删除时一并拉黑。
        db.execSQL("CREATE TABLE IF NOT EXISTS junk_blacklist (" +
            "phrase TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL DEFAULT 0)");
        // 2026-07-31: 确保 phrases 表有 source 列，区分系统词与用户词（老库自动迁移）
        Cursor pc = db.rawQuery("PRAGMA table_info(phrases)", null);
        boolean hasSource = false;
        while (pc.moveToNext()) {
            if ("source".equals(pc.getString(1))) { hasSource = true; break; }
        }
        pc.close();
        if (!hasSource) {
            db.execSQL("ALTER TABLE phrases ADD COLUMN source TEXT NOT NULL DEFAULT 'system'");
        }
        // 2026-08-05 02:20: 确保 phrases 表有 updated_at 列，支撑热词"按最近最新"排序（老库自动迁移）
        Cursor uc = db.rawQuery("PRAGMA table_info(phrases)", null);
        boolean hasUpdatedAt = false;
        while (uc.moveToNext()) {
            if ("updated_at".equals(uc.getString(1))) { hasUpdatedAt = true; break; }
        }
        uc.close();
        if (!hasUpdatedAt) {
            db.execSQL("ALTER TABLE phrases ADD COLUMN updated_at INTEGER NOT NULL DEFAULT 0");
            // 老数据统一初始化为当前时间，避免排序退化为全 0
            db.execSQL("UPDATE phrases SET updated_at=?", new Object[]{System.currentTimeMillis() / 1000});
        }
        // [词库版本化-2026-11-02] 补词动作统一收拢到「版本落后时」执行一次：
        // 原先每次启动都全量导入 extra_phrases.txt（3 万条 INSERT）会拖慢启动，
        // 现改为仅在版本落后时补词，并增量合并 assets 系统词。
        if (localVer < DICT_VERSION) {
            importExtraPhrases(ctx);
            mergeSystemDictFromAssets(ctx);
            buildSystemLexicon(ctx);
            // [预置库污染修复-2026-11-02] 实测 assets/pinyin_dict.db 被打进了
            // 10 万条历史用户词（含"戴家"及约 4.8 万条 freq<=300 的手误碎片），
            // 首次安装的整库复制会把它们原样带进设备 —— 这是"装完就有戴家"的源头。
            // 首装时（白名单已就绪）自动清理一遍：代驾/代价/月嫂/家家月嫂/育儿嫂/
            // 请月嫂 等均在白名单内不受影响；被清碎片落黑名单，不会被 unknownRun 学回。
            // 老设备不自动清理（user 词是真实积累，交由用户手动批量清理）。
            if (freshCopy) {
                try {
                    int n = deleteJunkUserPhrases(FREQ_JUNK_UNKNOWN_RUN);
                    android.util.Log.i("DictDBHelper",
                        "首装预置库净化：已清理预置手误碎片 " + n + " 条");
                } catch (Exception e) {
                    android.util.Log.w("DictDBHelper", "首装预置库净化失败（不影响使用）", e);
                }
            }
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
               .edit().putInt(KEY_DICT_VERSION, DICT_VERSION).apply();
        }
        // [超6字丢弃-2026-09-25] 意图：启动时清理历史超过6字的用户热词与邻接词
        db.execSQL("DELETE FROM ngram_adjacency WHERE length(context) > 6 OR length(next_word) > 6");
        db.execSQL("DELETE FROM phrases WHERE source='user' AND length(phrase) > 6");
    }

    private static final int[] EXTRA_LETTER_TO_DIGIT = new int[26];
    static {
        String[] groups = {"", "", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"};
        for (int d = 2; d <= 9; d++) {
            for (char c : groups[d].toCharArray()) {
                EXTRA_LETTER_TO_DIGIT[c - 'a'] = d;
            }
        }
    }

    /**
     * 2026-08-09: 从 assets/extra_phrases.txt 导入常用词补充表
     * 每行格式：词组|拼音|频率，幂等导入（INSERT OR IGNORE 依赖 UNIQUE(digit_seq, phrase)）
     */
    private void importExtraPhrases(Context ctx) {
        try (InputStream in = ctx.getAssets().open("extra_phrases.txt");
             BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
            db.beginTransaction();
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    String[] parts = line.split("\\|");
                    if (parts.length != 3) continue;
                    String phrase = parts[0].trim();
                    String pinyin = parts[1].trim();
                    long freq;
                    try {
                        freq = Long.parseLong(parts[2].trim());
                    } catch (NumberFormatException e) {
                        continue;
                    }
                    StringBuilder digits = new StringBuilder();
                    boolean valid = true;
                    for (char c : pinyin.toCharArray()) {
                        int idx = c - 'a';
                        if (idx < 0 || idx >= 26) { valid = false; break; }
                        digits.append(EXTRA_LETTER_TO_DIGIT[idx]);
                    }
                    if (!valid || digits.length() == 0) continue;
                    db.execSQL("INSERT OR IGNORE INTO phrases (digit_seq, phrase, freq, source, updated_at) VALUES (?,?,?,'system',?)",
                        new Object[]{digits.toString(), phrase, freq, System.currentTimeMillis() / 1000});
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (IOException e) {
            // [补词兜底告警-2026-11-02] 意图：本表是老库升级补词的唯一兜底链路，
            // 原先空 catch 静默吞掉异常，导致缺词问题长期无法被发现。改为显式告警，
            // 便于定位 assets 打包遗漏（历史原因：该文件从未真正加入仓库）。
            android.util.Log.w("DictDBHelper",
                "extra_phrases.txt 未找到或读取失败，老库将缺少常用词补充: " + e.getMessage());
        }
    }

    /**
     * [词库版本化-2026-11-02] 意图：让已安装的设备也能拿到新版词库。
     * 旧逻辑仅在 db 文件不存在时复制 assets，装过旧版的设备永远停留在老词库。
     *
     * 合并策略：只补充本地缺失的 (digit_seq, phrase) 组合，
     * 已存在的记录一律保留原样 —— 不覆盖用户自己学出来的词频与时间。
     */
    private void mergeSystemDictFromAssets(Context ctx) {
        File tmp = new File(ctx.getCacheDir(), "dict_merge_" + System.currentTimeMillis() + ".db");
        try {
            InputStream in = ctx.getAssets().open(DB_NAME);
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
            } finally {
                out.close();
                in.close();
            }

            // ATTACH 不能处于事务中，因此先挂载再开事务
            // [崩溃防护-2026-11-02] ATTACH/DETACH 抛的是 SQLException（非 IOException），
            // 原先外层只 catch IOException，会让异常穿透到构造函数导致输入法启动即崩溃。
            db.execSQL("ATTACH DATABASE ? AS srcdict", new Object[]{tmp.getAbsolutePath()});
            try {
                db.beginTransaction();
                db.execSQL(
                    "INSERT OR IGNORE INTO phrases (digit_seq, phrase, freq, source, updated_at) " +
                    "SELECT digit_seq, phrase, freq, 'system', ? FROM srcdict.phrases WHERE source='system'",
                    new Object[]{System.currentTimeMillis() / 1000});
                db.setTransactionSuccessful();
            } catch (android.database.SQLException e) {
                // 表结构不一致(如极老版本)时降级：不影响启动，仅缺增量词
                android.util.Log.w("DictDBHelper", "词库增量合并失败，沿用现有词库", e);
            } finally {
                db.endTransaction();
                try { db.execSQL("DETACH DATABASE srcdict"); } catch (Exception ignore) { }
            }
        } catch (Exception e) {
            android.util.Log.w("DictDBHelper", "词库增量合并失败：无法读取 assets 词库", e);
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    /**
     * [垃圾词清理-2026-11-02] 构建标准词形白名单。
     *
     * 意图：为「手误垃圾词」清理提供判据基准。
     *
     * 垃圾词成因（实测确认）：segmentForHotWords 用 FMM 切词时，连续未匹配单字
     * 会进入 unknownRun 缓冲，收尾时只要长度 >= 2 就整体当作"新词候选"入库。
     * 例：想打「代驾」但词库没有 → 逐字上屏「戴」「家」
     *     → unknownRun="戴家" 以 324542 入库 → 之后打 324542 时污染候选栏。
     * 实测这类未登录碎片共 69312 条，占全部用户词的 69%
     * （样例：她记得的 / 树百获 / 圣超凡 / 上添花 / 见倾心 / 洋洒洒）。
     *
     * 白名单 = assets 词库中 source='system' 的词形 ∪ extra_phrases.txt 的词形。
     * 重建式导入：每次升级清空重灌，保证与 assets 一致。
     */
    private void buildSystemLexicon(Context ctx) {
        File tmp = new File(ctx.getCacheDir(), "lexicon_src_" + System.currentTimeMillis() + ".db");
        try {
            InputStream in = ctx.getAssets().open(DB_NAME);
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
            } finally {
                out.close();
                in.close();
            }

            db.execSQL("ATTACH DATABASE ? AS lexsrc", new Object[]{tmp.getAbsolutePath()});
            try {
                db.beginTransaction();
                db.execSQL("DELETE FROM system_lexicon");
                db.execSQL("INSERT OR IGNORE INTO system_lexicon (phrase) " +
                    "SELECT DISTINCT phrase FROM lexsrc.phrases WHERE source='system'");
                db.setTransactionSuccessful();
            } catch (android.database.SQLException e) {
                android.util.Log.w("DictDBHelper", "标准词形白名单构建失败", e);
            } finally {
                db.endTransaction();
                try { db.execSQL("DETACH DATABASE lexsrc"); } catch (Exception ignore) { }
            }
        } catch (Exception e) {
            android.util.Log.w("DictDBHelper", "标准词形白名单构建失败：无法读取 assets 词库", e);
        } finally {
            if (tmp.exists()) tmp.delete();
        }

        // extra_phrases.txt 的词形同样视为标准词（纯文本，无需 ATTACH）
        try (InputStream in = ctx.getAssets().open("extra_phrases.txt");
             BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
            db.beginTransaction();
            try {
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    String[] parts = line.split("\\|");
                    if (parts.length != 3) continue;
                    db.execSQL("INSERT OR IGNORE INTO system_lexicon (phrase) VALUES (?)",
                        new Object[]{parts[0].trim()});
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (IOException e) {
            android.util.Log.w("DictDBHelper", "extra_phrases.txt 未找到，白名单仅含系统词", e);
        }
        // 白名单已重建，作废缓存以便下次重新统计
        lexiconSizeCache = -1;
    }

    // ====== [垃圾词清理-2026-11-02] ======
    // 意图：批量清除「手误逐字上屏后被自动学习错绑」的非词碎片。
    // 安全约束（五条全满足才删）：
    //   1. source='user'                    不碰系统词
    //   2. length(phrase) >= 2              不碰单字
    //   3. freq <= 阈值 且 freq < 500       硬上限：主动组词(600)/邻接转热词(500) 永远保护
    //   4. phrase NOT IN system_lexicon    品牌词、职业词等标准词形一律保留
    //   5. phrase NOT IN favorites         收藏过的词永不清理
    // 另：白名单为空时直接返回 0，绝不删词（防 assets 读取失败导致数据被清空）。

    /**
     * 清理判据的 SQL 条件（不含 WHERE 关键字）。
     * 统计 / 取样 / 删除三处共用同一段条件，作为单一事实来源，
     * 避免同一判据在多处各自维护而产生逻辑漂移。
     * 占位符顺序：1 = maxFreq 阈值，2 = JUNK_SAFE_FREQ_CAP 硬上限。
     * 用 NOT EXISTS 而非 NOT IN：语义上不受 NULL 影响，
     * 且 SQLite 能更稳定地将其优化为 anti-join。
     */
    private static final String JUNK_WHERE =
        "source='user' " +
        "AND length(phrase) >= 2 " +
        "AND freq <= ? AND freq < ? " +
        "AND NOT EXISTS (SELECT 1 FROM system_lexicon s WHERE s.phrase = phrases.phrase) " +
        "AND NOT EXISTS (SELECT 1 FROM protected_lexicon p WHERE p.phrase = phrases.phrase) " +
        "AND NOT EXISTS (SELECT 1 FROM favorites f WHERE f.text = phrases.phrase)";

    /** JUNK_WHERE 的两个参数：频率阈值与硬上限 */
    private static String[] junkArgs(int maxFreq) {
        return new String[]{String.valueOf(maxFreq), String.valueOf(JUNK_SAFE_FREQ_CAP)};
    }

    // 白名单规模缓存（-1 = 未加载）。白名单内容只在构造期重建，故可安全缓存，
    // 避免管理页每次刷新都重复执行 COUNT(*)。
    private int lexiconSizeCache = -1;

    /** 白名单规模；为 0 表示不可用，此时禁止任何清理（否则会误删全部用户词） */
    public int getLexiconSize() {
        if (lexiconSizeCache < 0) {
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM system_lexicon", null);
            lexiconSizeCache = c.moveToFirst() ? c.getInt(0) : 0;
            c.close();
        }
        return lexiconSizeCache;
    }

    /** 预览：符合清理条件的垃圾词数量 */
    public int countJunkUserPhrases(int maxFreq) {
        if (getLexiconSize() <= 0) return 0;
        // [口径统一-2026-11-02] 与取样、删除共用 JUNK_WHERE。
        // 此前统计用一段内联 SQL（缺 protected_lexicon 保护），
        // 会出现「显示可清 300 条、预览却是 0 条」的自相矛盾。
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM phrases WHERE " + JUNK_WHERE,
            junkArgs(maxFreq));
        int n = 0;
        if (c.moveToFirst()) n = c.getInt(0);
        c.close();
        return n;
    }

    /** 预览：垃圾词样例（词形 + 数字串 + 频率），供用户确认后再删 */
    public List<PhraseEntry> getJunkSamples(int maxFreq, int limit) {
        List<PhraseEntry> result = new ArrayList<>();
        if (getLexiconSize() <= 0) return result;
        String[] a = junkArgs(maxFreq);
        Cursor c = db.rawQuery(
            "SELECT phrase, digit_seq, freq FROM phrases WHERE " + JUNK_WHERE +
            " ORDER BY freq DESC LIMIT ?",
            new String[]{a[0], a[1], String.valueOf(limit)});
        while (c.moveToNext()) {
            PhraseEntry p = new PhraseEntry(c.getString(0), c.getInt(2));
            p.digitSeq = c.getString(1);
            result.add(p);
        }
        c.close();
        return result;
    }

    /**
     * 执行清理：删除未登录的非词碎片，返回删除条数。
     * 白名单为空时直接返回 0，绝不删词 —— 防止 assets 读取失败导致数据被清空。
     */
    public int deleteJunkUserPhrases(int maxFreq) {
        if (getLexiconSize() <= 0) return 0;
        int n;
        db.beginTransaction();
        try {
            // [清理再生防护-2026-11-02] 先把本次删除的词形落入黑名单再删。
            // 否则 unknownRun 兜底会在下次手误时把「戴家」原样学回来。
            long now = System.currentTimeMillis() / 1000;
            String[] a = junkArgs(maxFreq);
            db.execSQL("INSERT OR IGNORE INTO junk_blacklist (phrase, deleted_at) " +
                "SELECT phrase, ? FROM phrases WHERE " + JUNK_WHERE,
                new Object[]{now, a[0], a[1]});
            // 用 db.delete 直接取受影响行数，省掉删除前再跑一次 COUNT 全表扫描
            n = db.delete("phrases", JUNK_WHERE, junkArgs(maxFreq));
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return n;
    }

    // [判定方案备忘-2026-11-02] 曾实现过「同编码下被 >=N 倍高频词碾压即清除」的模式，已废弃。
    // 废弃原因（实测）：常用词频次天然呈长尾分布，
    // 如 82636 下「他们」(35万) 会碾压「她们」(1.5万)、「它们」(1.4万)，
    // 该判据会把 她们/它们/以及/哪个/语言/可惜 等大量真实常用词误删。
    // 结论：不可仅凭「同编码相对频次」判定垃圾词，现统一采用「未登录非词碎片」判据。

    public static synchronized DictDBHelper getInstance(Context ctx) {
        if (instance == null) {
            instance = new DictDBHelper(ctx.getApplicationContext());
        }
        return instance;
    }

    public static synchronized void resetInstance() {
        if (instance != null && instance.db != null) {
            instance.db.close();
        }
        instance = null;
    }

    private void copyFromAssets(Context ctx) {
        try {
            File dir = new File(dbPath).getParentFile();
            if (!dir.exists()) dir.mkdirs();
            InputStream in = ctx.getAssets().open(DB_NAME);
            FileOutputStream out = new FileOutputStream(dbPath);
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
            out.close();
            in.close();
        } catch (IOException e) {
            throw new RuntimeException("Failed to copy dictionary database", e);
        }
    }

    /**
     * 按拼音查询候选字，按频率降序
     */
    public List<CharEntry> queryCharsByPinyins(List<String> pinyins, int limit) {
        List<CharEntry> result = new ArrayList<>();
        if (pinyins.isEmpty()) return result;

        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < pinyins.size(); i++) {
            if (i > 0) placeholders.append(",");
            placeholders.append("?");
        }
        String sql = "SELECT hanzi, pinyin, freq FROM chars WHERE pinyin IN (" + placeholders + ") ORDER BY freq DESC LIMIT ?";
        String[] args = new String[pinyins.size() + 1];
        for (int i = 0; i < pinyins.size(); i++) args[i] = pinyins.get(i);
        args[pinyins.size()] = String.valueOf(limit);
        Cursor c = db.rawQuery(sql, args);
        while (c.moveToNext()) {
            result.add(new CharEntry(c.getString(0).charAt(0), c.getString(1), c.getInt(2)));
        }
        c.close();
        return result;
    }

    /**
     * [性能优化-2026-11-18] 分页版拼音候选查询：把 LIMIT/OFFSET 下推到 SQL，
     * 避免调用方一次拉取上千行再在内存里排序分页。
     */
    public List<CharEntry> queryCharsByPinyinsPaged(List<String> pinyins, int offset, int limit) {
        List<CharEntry> result = new ArrayList<>();
        if (pinyins.isEmpty()) return result;
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < pinyins.size(); i++) {
            if (i > 0) placeholders.append(",");
            placeholders.append("?");
        }
        String sql = "SELECT hanzi, pinyin, freq FROM chars WHERE pinyin IN (" + placeholders + ") " +
                     "ORDER BY freq DESC LIMIT ? OFFSET ?";
        String[] args = new String[pinyins.size() + 2];
        for (int i = 0; i < pinyins.size(); i++) args[i] = pinyins.get(i);
        args[pinyins.size()] = String.valueOf(limit);
        args[pinyins.size() + 1] = String.valueOf(offset);
        Cursor c = db.rawQuery(sql, args);
        while (c.moveToNext()) {
            result.add(new CharEntry(c.getString(0).charAt(0), c.getString(1), c.getInt(2)));
        }
        c.close();
        return result;
    }

    /**
     * [性能优化-2026-11-18] 多拼音候选总数：把多个 COUNT 合并为一条 IN 查询。
     */
    public int getCharCountByPinyins(List<String> pinyins) {
        if (pinyins.isEmpty()) return 0;
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < pinyins.size(); i++) {
            if (i > 0) placeholders.append(",");
            placeholders.append("?");
        }
        String sql = "SELECT COUNT(*) FROM chars WHERE pinyin IN (" + placeholders + ")";
        Cursor c = db.rawQuery(sql, pinyins.toArray(new String[0]));
        int count = 0;
        if (c.moveToFirst()) count = c.getInt(0);
        c.close();
        return count;
    }

    /**
     * 按数字序列查询已知词组
     */
    public List<PhraseEntry> queryPhrasesByDigitSeq(String digitSeq, int limit) {
        List<PhraseEntry> result = new ArrayList<>();
        // [用户词排序加权-2026-11-02] 额外取出 source / updated_at，
        // 让候选打分能识别「用户自己学过的词」与「最近刚学的词」。
        Cursor c = db.rawQuery(
            "SELECT phrase, freq, source, updated_at FROM phrases WHERE digit_seq=? ORDER BY freq DESC LIMIT ?",
            new String[]{digitSeq, String.valueOf(limit)});
        while (c.moveToNext()) {
            PhraseEntry p = new PhraseEntry(c.getString(0), c.getInt(1));
            p.source = c.getString(2);
            p.updatedAt = c.isNull(3) ? 0 : c.getLong(3);
            result.add(p);
        }
        c.close();
        return result;
    }

    // [词组前缀匹配-2026-08-05] 按数字序列前缀查询词组，使输入部分数字时也能匹配到完整词组
    // 例如输入"阿"(2)时匹配"阿姨"(294)、"阿鼻地狱"等
    public List<PhraseEntry> queryPhrasesByDigitSeqPrefix(String digitSeqPrefix, int limit) {
        List<PhraseEntry> result = new ArrayList<>();
        // [用户词排序加权-2026-11-02] 同 queryPhrasesByDigitSeq，补充 source / updated_at
        // [性能优化-2026-11-18] 用范围查询替代 LIKE ? || '%'：
        // LIKE 前缀在 SQLite 中通常无法利用索引，短前缀（如 "2"）会全表扫描 + 排序；
        // digit_seq 由数字组成，prefix + '\uFFFF' 是所有以 prefix 开头字符串的上界。
        Cursor c = db.rawQuery(
            "SELECT phrase, freq, source, updated_at FROM phrases " +
            "WHERE digit_seq >= ? AND digit_seq < ? AND digit_seq != ? " +
            "ORDER BY freq DESC LIMIT ?",
            new String[]{digitSeqPrefix, digitSeqPrefix + '\uFFFF', digitSeqPrefix, String.valueOf(limit)});
        while (c.moveToNext()) {
            PhraseEntry p = new PhraseEntry(c.getString(0), c.getInt(1));
            p.source = c.getString(2);
            p.updatedAt = c.isNull(3) ? 0 : c.getLong(3);
            result.add(p);
        }
        c.close();
        return result;
    }

    /**
     * 按多个数字序列查询词组
     */
    public List<PhraseEntry> queryPhrasesByDigitSeqs(List<String> digitSeqs, int limit) {
        List<PhraseEntry> result = new ArrayList<>();
        if (digitSeqs.isEmpty()) return result;

        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < digitSeqs.size(); i++) {
            if (i > 0) placeholders.append(",");
            placeholders.append("?");
        }
        Cursor c = db.rawQuery(
            "SELECT phrase, freq FROM phrases WHERE digit_seq IN (" + placeholders + ") ORDER BY freq DESC LIMIT ?",
            appendArg(digitSeqs.toArray(new String[0]), String.valueOf(limit)));
        while (c.moveToNext()) {
            result.add(new PhraseEntry(c.getString(0), c.getInt(1)));
        }
        c.close();
        return result;
    }

    public List<CharEntry> queryCharsByPinyin(String pinyin, int offset, int limit) {
        List<CharEntry> result = new ArrayList<>();
        Cursor c = db.rawQuery(
            "SELECT hanzi, pinyin, freq FROM chars WHERE pinyin=? ORDER BY freq DESC LIMIT ? OFFSET ?",
            new String[]{pinyin, String.valueOf(limit), String.valueOf(offset)});
        while (c.moveToNext()) {
            result.add(new CharEntry(c.getString(0).charAt(0), c.getString(1), c.getInt(2)));
        }
        c.close();
        return result;
    }

    public int getCharCountByPinyin(String pinyin) {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM chars WHERE pinyin=?", new String[]{pinyin});
        int count = 0;
        if (c.moveToFirst()) count = c.getInt(0);
        c.close();
        return count;
    }

    public void upsertPhrase(String digitSeq, String phrase, int delta, int initFreq) {
        // [超6字丢弃-2026-09-25] 意图：热词超过6个字自动丢弃，不入库
        if (phrase == null || phrase.length() > 6) return;
        // [清理再生防护-2026-11-02] 已被用户清理过的手误碎片不再自动学回来。
        // initFreq=600 是用户主动「+组词」生成，属明确意图，不受黑名单限制
        // （该路径会在 learnUserComposedPhrase 中解除黑名单）。
        if (initFreq < FREQ_USER_COMPOSED && isJunkBlacklisted(phrase)) return;
        long now = System.currentTimeMillis() / 1000;
        Cursor c = db.rawQuery("SELECT freq FROM phrases WHERE digit_seq=? AND phrase=?",
            new String[]{digitSeq, phrase});
        if (c.moveToFirst()) {
            int oldFreq = c.getInt(0);
            c.close();
            // 2026-07-31: 用户学习入口（组词/句子拆分）命中的词也标记为用户词
            // 2026-08-05 02:20: 命中时同步刷新 updated_at，支撑热词"按最近最新"排序
            db.execSQL("UPDATE phrases SET freq=?, source=?, updated_at=? WHERE digit_seq=? AND phrase=?",
                new Object[]{oldFreq + delta, "user", now, digitSeq, phrase});
        } else {
            c.close();
            // 2026-08-05 02:20: 新词记录创建时间 updated_at
            db.execSQL("INSERT INTO phrases (digit_seq, phrase, freq, source, updated_at) VALUES (?, ?, ?, ?, ?)",
                new Object[]{digitSeq, phrase, initFreq, "user", now});
        }
    }

    // [频率分级-2026-11-02] 意图：用「初始频率区间」标记词的来源，
    // 使垃圾词清理能精准命中手误碎片，同时保护用户主动生成的合法词
    // （品牌词、职业词等，如「家家月嫂」「育儿嫂」「请月嫂」—— 生成即合法，与是否用过无关）。
    //   300 手误碎片：segmentForHotWords 的 unknownRun 兜底产物（唯一清理目标）
    //   500 邻接词归转热词：hotUpsert
    //   600 主动组词生成：用户「+组词」三步上屏，learnUserComposedPhrase
    // 清理 SQL 强制 freq < 500，故 500 / 600 两档在任何阈值下都不会被删除。
    public static final int FREQ_JUNK_UNKNOWN_RUN = 300;
    public static final int FREQ_HOT_CONVERTED = 500;
    public static final int FREQ_USER_COMPOSED = 600;
    /** 清理硬上限：低于此频率才可能是手误碎片，防止用户误调大阈值删掉合法词 */
    public static final int JUNK_SAFE_FREQ_CAP = 500;

    public void upsertPhrase(String digitSeq, String phrase) {
        upsertPhrase(digitSeq, phrase, 50, FREQ_JUNK_UNKNOWN_RUN);
    }

    public void hotUpsert(String digitSeq, String phrase) {
        upsertPhrase(digitSeq, phrase, 200, FREQ_HOT_CONVERTED);
    }

    /**
     * [生成即合法-2026-11-02] 记录用户「主动生成」的词（「+组词」三步上栏上屏）。
     *
     * 意图：用户有明确职业背景，会主动造品牌词 / 职业词（家家月嫂、育儿嫂、请月嫂…）。
     * 这类词一旦生成即为合法词，哪怕之后一次都没再用过，也不能当垃圾词清掉。
     * 手误碎片（戴家）来自 unknownRun 兜底，初始频率 300；
     * 这里用 600 一档区分开，清理判据的硬上限 500 保证其永不被删。
     */
    public void learnUserComposedPhrase(String digitSeq, String phrase) {
        // 用户明确要这个词 → 解除黑名单（可能此前被当手误碎片清理过）
        unblacklistPhrase(phrase);
        upsertPhrase(digitSeq, phrase, 60, FREQ_USER_COMPOSED);
    }

    /**
     * [清理再生防护-2026-11-02] 该词形是否在垃圾词黑名单中。
     * 表异常时宁可放行（不拦学习），也不阻断输入主链路。
     */
    private boolean isJunkBlacklisted(String phrase) {
        try {
            Cursor c = db.rawQuery("SELECT 1 FROM junk_blacklist WHERE phrase=? LIMIT 1",
                new String[]{phrase});
            boolean hit = c.moveToFirst();
            c.close();
            return hit;
        } catch (Exception e) {
            return false;
        }
    }

    /** 从垃圾词黑名单解除（主动组词 / 手动保名时调用） */
    public void unblacklistPhrase(String phrase) {
        if (phrase == null || phrase.trim().isEmpty()) return;
        try {
            db.execSQL("DELETE FROM junk_blacklist WHERE phrase=?",
                new Object[]{phrase.trim()});
        } catch (Exception ignore) { }
    }

    /** 黑名单规模（供界面展示与「清空黑名单」入口） */
    public int getBlacklistCount() {
        try {
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM junk_blacklist", null);
            int n = c.moveToFirst() ? c.getInt(0) : 0;
            c.close();
            return n;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 清空黑名单（被清理的词允许重新自动学习） */
    public void clearJunkBlacklist() {
        try {
            db.execSQL("DELETE FROM junk_blacklist");
        } catch (Exception ignore) { }
    }

    /**
     * [生成即合法-2026-11-02] 将指定词形加入标准词形白名单，永久免疫垃圾词清理。
     * 供用户手动保名（品牌词、职业词等）使用，幂等。
     */
    public void protectPhrase(String phrase) {
        if (phrase == null || phrase.trim().isEmpty()) return;
        // 保名是明确意图，若此前被误清理拉黑过则一并解除
        unblacklistPhrase(phrase);
        db.execSQL("INSERT OR IGNORE INTO protected_lexicon (phrase) VALUES (?)",
            new Object[]{phrase.trim()});
    }

    /**
     * [生成即合法-2026-11-02] 批量保名：把收藏夹（favorites）里的短文本
     * 全部纳入白名单。收藏是用户最明确的"我要留住它"信号。
     * @return 新增保名条数
     */
    public int protectFavorites() {
        int before = getProtectedCount();
        db.beginTransaction();
        try {
            db.execSQL("INSERT OR IGNORE INTO protected_lexicon (phrase) " +
                "SELECT DISTINCT text FROM favorites " +
                "WHERE length(text) >= 2 AND length(text) <= 6");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        return getProtectedCount() - before;
    }

    /** 用户保名词数量（供界面展示） */
    public int getProtectedCount() {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM protected_lexicon", null);
        int n = c.moveToFirst() ? c.getInt(0) : 0;
        c.close();
        return n;
    }

    /**
     * 2026-08-02: 查询短语是否存在（用于 FMM 分词）
     * 返回 true 表示该短语在词典中存在
     */
    public boolean phraseExists(String phrase) {
        Cursor c = db.rawQuery(
            "SELECT 1 FROM phrases WHERE phrase=? LIMIT 1",
            new String[]{phrase});
        boolean exists = c.moveToFirst();
        c.close();
        return exists;
    }

    /**
     * 2026-08-02: N-Gram 邻接学习 — 记录"上文→跟随词"共现关系
     * 例如用户先输入"你好"，再输入"我们是"，记录 (你好 → 我们是, freq+1)
     * @param context  上一个上屏的词/字
     * @param nextWord 本次上屏的词/字
     */
    public void learnAdjacency(String context, String nextWord) {
        if (context == null || context.isEmpty() || nextWord == null || nextWord.isEmpty()) return;
        // [超6字丢弃-2026-09-25] 意图：邻接词超过6个字自动丢弃，不入库
        if (context.length() > 6 || nextWord.length() > 6) return;
        // 只学习中文上下文
        if (!isAllChineseText(context)) return;

        long now = System.currentTimeMillis() / 1000;
        Cursor c = db.rawQuery(
            "SELECT freq FROM ngram_adjacency WHERE context=? AND next_word=?",
            new String[]{context, nextWord});
        if (c.moveToFirst()) {
            int oldFreq = c.getInt(0);
            c.close();
            db.execSQL("UPDATE ngram_adjacency SET freq=?, updated_at=? WHERE context=? AND next_word=?",
                new Object[]{oldFreq + 1, now, context, nextWord});
        } else {
            c.close();
            db.execSQL("INSERT INTO ngram_adjacency (context, next_word, freq, updated_at) VALUES (?, ?, ?, ?)",
                new Object[]{context, nextWord, 1, now});
        }
    }

    /**
     * 2026-08-02: 查询邻接词 — 给定上文，返回最常跟随的词组列表
     * 支持多级回溯：先精确匹配完整上文，没有则用末尾2字、末尾1字回退
     * @param context  已上屏的文本（取末尾1-4字作为查询key）
     * @param limit    返回条数
     */
    public List<PhraseEntry> queryAdjacency(String context, int limit) {
        List<PhraseEntry> result = new ArrayList<>();
        if (context == null || context.isEmpty()) return result;
        if (!isAllChineseText(context)) return result;

        // 多级回溯：4字 → 3字 → 2字 → 1字
        for (int len = Math.min(4, context.length()); len >= 1; len--) {
            String key = context.substring(context.length() - len);
            // [排序调整-2026-08-05] 改为最近优先(updated_at DESC)，频次次之(freq DESC)
            Cursor c = db.rawQuery(
                "SELECT next_word, freq, updated_at FROM ngram_adjacency WHERE context=? ORDER BY updated_at DESC, freq DESC LIMIT ?",
                new String[]{key, String.valueOf(limit)});
            while (c.moveToNext()) {
                PhraseEntry p = new PhraseEntry(c.getString(0), c.getInt(1));
                p.updatedAt = c.getLong(2);
                result.add(p);
            }
            c.close();
            if (!result.isEmpty()) break; // 命中就不再回退
        }
        return result;
    }

    /**
     * 2026-08-02: 判断字符串是否全中文
     */
    private boolean isAllChineseText(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x4e00 || c > 0x9fff) return false;
        }
        return true;
    }

    /**
     * 2026-08-02: 正向最大匹配（FMM）分词
     * 利用已有 phrases 词典，将句子切分为有意义的词组
     * 连续未匹配单字合并为"新词候选"（如"育婴师"→"育婴师"）
     */
    public List<String> segmentByFMM(String text) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isEmpty()) return result;

        int pos = 0;
        int maxWordLen = 6;
        StringBuilder unknownRun = new StringBuilder(); // 连续未匹配单字缓冲

        while (pos < text.length()) {
            int matchedLen = 0;
            for (int len = Math.min(maxWordLen, text.length() - pos); len >= 2; len--) {
                String sub = text.substring(pos, pos + len);
                if (phraseExists(sub)) {
                    matchedLen = len;
                    // 先把之前积累的连续单字作为一个新词输出
                    if (unknownRun.length() >= 2) {
                        result.add(unknownRun.toString());
                    } else if (unknownRun.length() == 1) {
                        result.add(unknownRun.toString());
                    }
                    unknownRun.setLength(0);
                    result.add(sub);
                    break;
                }
            }
            if (matchedLen == 0) {
                char c = text.charAt(pos);
                if (c >= '0' && c <= '9') {
                    // 数字合并到连续单字缓冲（如"预留2周"中"2"归入未知段）
                    unknownRun.append(c);
                } else {
                    unknownRun.append(c);
                }
                pos++;
            } else {
                pos += matchedLen;
            }
        }
        // 收尾：把最后积累的连续单字作为一个新词输出
        if (unknownRun.length() >= 2) {
            result.add(unknownRun.toString());
        } else if (unknownRun.length() == 1) {
            result.add(unknownRun.toString());
        }
        return result;
    }

    // [自动热词标准-2026-09-25] 意图：正向最短匹配(优先2字)切有意义的词，孤立单字并入后词
    // 例：多一些人生机缘才好 → 多一些 / 人生 / 机缘 / 才好
    public List<String> segmentForHotWords(String text) {
        List<String> result = new ArrayList<>();
        if (text == null || text.isEmpty()) return result;

        int pos = 0;
        int maxWordLen = 6;
        StringBuilder unknownRun = new StringBuilder();

        while (pos < text.length()) {
            int matchedLen = 0;
            int remain = text.length() - pos;
            int upper = Math.min(maxWordLen, remain);
            for (int len = 2; len <= upper; len++) {
                String sub = text.substring(pos, pos + len);
                if (phraseExists(sub)) {
                    matchedLen = len;
                    break;
                }
            }
            if (matchedLen > 0) {
                String matched = text.substring(pos, pos + matchedLen);
                if (unknownRun.length() == 1) {
                    String merged = unknownRun.toString() + matched;
                    if (merged.length() <= maxWordLen) result.add(merged);
                    else result.add(matched);
                } else {
                    if (unknownRun.length() >= 2 && unknownRun.length() <= maxWordLen) {
                        result.add(unknownRun.toString());
                    }
                    result.add(matched);
                }
                unknownRun.setLength(0);
                pos += matchedLen;
            } else {
                unknownRun.append(text.charAt(pos));
                pos++;
            }
        }
        if (unknownRun.length() >= 2 && unknownRun.length() <= maxWordLen) {
            result.add(unknownRun.toString());
        } else if (unknownRun.length() == 1 && !result.isEmpty()) {
            String last = result.get(result.size() - 1);
            if (last.length() + 1 <= maxWordLen) {
                result.set(result.size() - 1, last + unknownRun.toString());
            }
        }
        return result;
    }

    /**
     * 查汉字的拼音
     */
    public String getPinyinForChar(char hanzi) {
        Cursor c = db.rawQuery(
            "SELECT pinyin FROM chars WHERE hanzi=? ORDER BY freq DESC LIMIT 1",
            new String[]{String.valueOf(hanzi)});
        String result = null;
        if (c.moveToFirst()) result = c.getString(0);
        c.close();
        return result;
    }

    public List<PhraseEntry> getAllPhrases(int offset, int limit) {
        List<PhraseEntry> result = new ArrayList<>();
        Cursor c = db.rawQuery(
            "SELECT phrase, digit_seq, freq FROM phrases ORDER BY freq DESC LIMIT ? OFFSET ?",
            new String[]{String.valueOf(limit), String.valueOf(offset)});
        while (c.moveToNext()) {
            PhraseEntry p = new PhraseEntry(c.getString(0), c.getInt(2));
            p.digitSeq = c.getString(1);
            result.add(p);
        }
        c.close();
        return result;
    }

    public int getPhraseCount() {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM phrases", null);
        int count = 0;
        if (c.moveToFirst()) count = c.getInt(0);
        c.close();
        return count;
    }

    // 2026-07-31: 仅查询用户词（组词/句子拆分产生的词），系统预置词不在此列
    // 2026-08-05 02:20: 排序改为按最近更新优先，rowid 作次级键保证老数据顺序稳定
    public List<PhraseEntry> getAllUserPhrases(int offset, int limit) {
        List<PhraseEntry> result = new ArrayList<>();
        Cursor c = db.rawQuery(
            "SELECT phrase, digit_seq, freq, updated_at FROM phrases WHERE source='user' " +
            "ORDER BY updated_at DESC, rowid DESC LIMIT ? OFFSET ?",
            new String[]{String.valueOf(limit), String.valueOf(offset)});
        while (c.moveToNext()) {
            PhraseEntry p = new PhraseEntry(c.getString(0), c.getInt(2));
            p.digitSeq = c.getString(1);
            p.updatedAt = c.getLong(3);
            result.add(p);
        }
        c.close();
        return result;
    }

    public int getUserPhraseCount() {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM phrases WHERE source='user'", null);
        int count = 0;
        if (c.moveToFirst()) count = c.getInt(0);
        c.close();
        return count;
    }

    public void deletePhrase(String digitSeq, String phrase) {
        db.execSQL("DELETE FROM phrases WHERE digit_seq=? AND phrase=?",
            new Object[]{digitSeq, phrase});
    }

    public long getDictDbSize() {
        File f = new File(dbPath);
        return f.exists() ? f.length() : 0;
    }

    public String getDbPath() {
        return dbPath;
    }

    /**
     * [性能优化-2026-11-18] WAL 模式下把 -wal 中未落盘的数据 checkpoint 回主库文件。
     * 直接复制 .db 文件备份/迁移前必须调用，否则会丢失最近的学习数据。
     * 用 TRUNCATE 模式：checkpoint 后清空 wal 文件，确保单文件备份完整。
     */
    public void checkpoint() {
        try {
            if (db != null && db.isOpen() && db.isWriteAheadLoggingEnabled()) {
                android.database.Cursor c = db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null);
                if (c.moveToFirst()) c.close();
            }
        } catch (Exception ignored) {
        }
    }

    public SQLiteDatabase getDatabase() {
        return db;
    }

    // [移除热句功能-2026-08-05 05:27:52] 已删除 learnHotSentence / queryHotNextSegment / queryHotSentenceFull / seedHotSentences 共4个热句方法

    // ====== 2026-08-05 02:50: N-Gram 邻接词管理 ======

    /**
     * 分页查询全部邻接词，按最近更新排序（updated_at 为主键，rowid 兜底保证顺序稳定）
     */
    public List<AdjacencyEntry> getAllAdjacency(int offset, int limit) {
        List<AdjacencyEntry> result = new ArrayList<>();
        Cursor c = db.rawQuery(
            "SELECT id, context, next_word, freq, updated_at FROM ngram_adjacency " +
            "ORDER BY updated_at DESC, rowid DESC LIMIT ? OFFSET ?",
            new String[]{String.valueOf(limit), String.valueOf(offset)});
        while (c.moveToNext()) {
            result.add(new AdjacencyEntry(c.getInt(0), c.getString(1), c.getString(2),
                c.getInt(3), c.getLong(4)));
        }
        c.close();
        return result;
    }

    public int getAdjacencyCount() {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM ngram_adjacency", null);
        int count = 0;
        if (c.moveToFirst()) count = c.getInt(0);
        c.close();
        return count;
    }

    // [邻接词归转热词-2026-08-24] 归转结果: int[]{新增数, 加强数}
    private static final int CONVERT_ADDED = 0;
    private static final int CONVERT_BOOSTED = 1;

    /**
     * 邻接词归转热词 — 将 ngram_adjacency 中有意义的部分转为 phrases 热词
     * 组合单位: context+next_word 拼接(2~6字) 例: 家家+月嫂 → 家家月嫂
     * 最小单位: context 与 next_word 各自(2~6字) 例: 家家、月嫂
     * 长词拆分: 超6字长词用 FMM 拆出子词
     * 热词不存在则新增，已存在则 upsert 加强频率排序
     * @return int[]{新增数, 加强数}
     */
    public int[] convertAdjacencyToPhrases() {
        int added = 0, boosted = 0;
        int offset = 0;
        final int page = 200;
        while (true) {
            List<AdjacencyEntry> batch = getAllAdjacency(offset, page);
            if (batch.isEmpty()) break;
            for (AdjacencyEntry e : batch) {
                int[] r = convertAdjacencyPair(e.context, e.nextWord);
                added += r[CONVERT_ADDED];
                boosted += r[CONVERT_BOOSTED];
            }
            offset += page;
            if (batch.size() < page) break;
        }
        return new int[]{added, boosted};
    }

    private int[] convertAdjacencyPair(String context, String nextWord) {
        int added = 0, boosted = 0;
        List<String> units = new ArrayList<>();
        if (isConvertibleUnit(context)) units.add(context);
        if (isConvertibleUnit(nextWord)) units.add(nextWord);
        addSplitUnits(units, context);
        addSplitUnits(units, nextWord);
        String combo = context + nextWord;
        if (combo.length() >= 2 && combo.length() <= 6 && isAllChineseText(combo)) {
            units.add(combo);
        }
        Set<String> seen = new LinkedHashSet<>(units);
        for (String w : seen) {
            if (w.length() < 2 || !isAllChineseText(w)) continue;
            String d = toDigitSeqFor(w);
            if (d.isEmpty()) continue;
            if (phraseExists(w)) {
                upsertPhrase(d, w);
                boosted++;
            } else {
                upsertPhrase(d, w);
                added++;
            }
        }
        return new int[]{added, boosted};
    }

    private boolean isConvertibleUnit(String s) {
        return s != null && s.length() >= 2 && s.length() <= 6 && isAllChineseText(s);
    }

    // 超6字长词用 FMM 拆出 2~6 字子词加入候选
    private void addSplitUnits(List<String> units, String s) {
        if (s == null || s.length() <= 6 || !isAllChineseText(s)) return;
        List<String> subs = segmentForHotWords(s);
        for (String sub : subs) {
            if (sub.length() >= 2 && sub.length() <= 6 && isAllChineseText(sub)) {
                units.add(sub);
            }
        }
    }

    // 汉字串 → 拼音数字串（不依赖 PinyinEngine 初始化）
    private String toDigitSeqFor(String text) {
        if (text == null || text.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 0x4e00 || ch > 0x9fff) return "";
            String py = getPinyinForChar(ch);
            if (py == null || py.isEmpty()) return "";
            for (int j = 0; j < py.length(); j++) {
                char c = py.charAt(j);
                int idx = c - 'a';
                if (idx < 0 || idx >= 26) return "";
                sb.append(EXTRA_LETTER_TO_DIGIT[idx]);
            }
        }
        return sb.toString();
    }

    /**
     * 统计跟随词字数 >= minLen 的邻接词条数
     */
    public int getAdjacencyCountByMinLen(int minLen) {
        Cursor c = db.rawQuery(
            "SELECT COUNT(*) FROM ngram_adjacency WHERE length(next_word) >= ?",
            new String[]{String.valueOf(minLen)});
        int count = 0;
        if (c.moveToFirst()) count = c.getInt(0);
        c.close();
        return count;
    }

    /**
     * 单条删除邻接词记录
     */
    public void deleteAdjacencyById(int id) {
        db.execSQL("DELETE FROM ngram_adjacency WHERE id=?", new Object[]{id});
    }

    /**
     * 批量删除跟随词字数 >= minLen 的邻接词，返回删除条数
     */
    public int deleteAdjacencyByMinLen(int minLen) {
        int n = getAdjacencyCountByMinLen(minLen);
        db.execSQL("DELETE FROM ngram_adjacency WHERE length(next_word) >= ?",
            new Object[]{minLen});
        return n;
    }

    // ====== [新增多种清理模式-2026-08-05 05:27:52] ======
    // 意图：为邻接词/热词管理页提供多种批量清理方式，返回删除条数供 UI 反馈。

    /** 邻接词：删除 freq <= maxFreq 的记录，返回删除条数 */
    public int deleteAdjacencyByMaxFreq(int maxFreq) {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM ngram_adjacency WHERE freq <= ?",
            new String[]{String.valueOf(maxFreq)});
        int n = 0;
        if (c.moveToFirst()) n = c.getInt(0);
        c.close();
        db.execSQL("DELETE FROM ngram_adjacency WHERE freq <= ?", new Object[]{maxFreq});
        return n;
    }

    /** 邻接词：删除 updated_at 早于 days 天前的记录，返回删除条数 */
    public int deleteAdjacencyBeforeDays(int days) {
        long cutoff = (System.currentTimeMillis() / 1000) - (long) days * 24 * 3600;
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM ngram_adjacency WHERE updated_at < ?",
            new String[]{String.valueOf(cutoff)});
        int n = 0;
        if (c.moveToFirst()) n = c.getInt(0);
        c.close();
        db.execSQL("DELETE FROM ngram_adjacency WHERE updated_at < ?", new Object[]{cutoff});
        return n;
    }

    /** 热词(用户词)：删除 freq <= maxFreq 的用户词，返回删除条数 */
    public int deleteUserPhraseByMaxFreq(int maxFreq) {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM phrases WHERE source='user' AND freq <= ?",
            new String[]{String.valueOf(maxFreq)});
        int n = 0;
        if (c.moveToFirst()) n = c.getInt(0);
        c.close();
        db.execSQL("DELETE FROM phrases WHERE source='user' AND freq <= ?", new Object[]{maxFreq});
        return n;
    }

    /** 热词(用户词)：删除 updated_at 早于 days 天前的用户词，返回删除条数 */
    public int deleteUserPhraseBeforeDays(int days) {
        long cutoff = (System.currentTimeMillis() / 1000) - (long) days * 24 * 3600;
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM phrases WHERE source='user' AND updated_at < ?",
            new String[]{String.valueOf(cutoff)});
        int n = 0;
        if (c.moveToFirst()) n = c.getInt(0);
        c.close();
        db.execSQL("DELETE FROM phrases WHERE source='user' AND updated_at < ?", new Object[]{cutoff});
        return n;
    }

    /** 热词(用户词)：删除 length(phrase) >= minLen 的用户词，返回删除条数 */
    public int deleteUserPhraseByMinLen(int minLen) {
        Cursor c = db.rawQuery("SELECT COUNT(*) FROM phrases WHERE source='user' AND length(phrase) >= ?",
            new String[]{String.valueOf(minLen)});
        int n = 0;
        if (c.moveToFirst()) n = c.getInt(0);
        c.close();
        db.execSQL("DELETE FROM phrases WHERE source='user' AND length(phrase) >= ?", new Object[]{minLen});
        return n;
    }

    private static String[] appendArg(String[] src, String append) {
        String[] result = new String[src.length + 1];
        System.arraycopy(src, 0, result, 0, src.length);
        result[src.length] = append;
        return result;
    }

    // ====== [新增手动增量还原-2026-08-05 05:27:52] ======
    // 意图：从用户选择的备份库中合并用户数据到本地库，不覆盖本地数据库文件。
    // 合并策略：phrases(用户词) 频率取较大、updated_at 取较新；
    //           ngram_adjacency(邻接词) 频率相加、updated_at 取较新；
    //           clipboard/favorites 按 text 去重，本地没有的才插入。
    // 全程在一个事务内完成，返回各表合并条数的报告字符串。
    public String mergeFromBackup(SQLiteDatabase backupDb) {
        int mergedPhrases = 0, mergedAdj = 0, mergedClip = 0, mergedFav = 0;

        db.beginTransaction();
        try {
            // 1. phrases(用户词) — 仅合并备份中 source='user' 的词
            if (tableHasColumn(backupDb, "phrases", "source")) {
                Cursor bc = backupDb.rawQuery(
                    "SELECT digit_seq, phrase, freq, updated_at FROM phrases WHERE source='user'", null);
                long now = System.currentTimeMillis() / 1000;
                while (bc.moveToNext()) {
                    String digitSeq = bc.getString(0);
                    String phrase = bc.getString(1);
                    int bFreq = bc.getInt(2);
                    long bUpdatedAt = bc.isNull(3) ? now : bc.getLong(3);

                    Cursor lc = db.rawQuery(
                        "SELECT freq, updated_at FROM phrases WHERE digit_seq=? AND phrase=?",
                        new String[]{digitSeq, phrase});
                    if (lc.moveToFirst()) {
                        int lFreq = lc.getInt(0);
                        long lUpdatedAt = lc.isNull(1) ? now : lc.getLong(1);
                        lc.close();
                        int maxFreq = Math.max(lFreq, bFreq);
                        long maxUpdatedAt = Math.max(lUpdatedAt, bUpdatedAt);
                        db.execSQL("UPDATE phrases SET freq=?, updated_at=? WHERE digit_seq=? AND phrase=?",
                            new Object[]{maxFreq, maxUpdatedAt, digitSeq, phrase});
                    } else {
                        lc.close();
                        db.execSQL("INSERT INTO phrases (digit_seq, phrase, freq, source, updated_at) VALUES (?, ?, ?, 'user', ?)",
                            new Object[]{digitSeq, phrase, bFreq, bUpdatedAt});
                    }
                    mergedPhrases++;
                }
                bc.close();
            }

            // 2. ngram_adjacency(邻接词) — 频率相加、updated_at 取较新
            if (tableExists(backupDb, "ngram_adjacency")) {
                Cursor bc = backupDb.rawQuery(
                    "SELECT context, next_word, freq, updated_at FROM ngram_adjacency", null);
                long now = System.currentTimeMillis() / 1000;
                while (bc.moveToNext()) {
                    String context = bc.getString(0);
                    String nextWord = bc.getString(1);
                    int bFreq = bc.getInt(2);
                    long bUpdatedAt = bc.isNull(3) ? now : bc.getLong(3);

                    Cursor lc = db.rawQuery(
                        "SELECT freq, updated_at FROM ngram_adjacency WHERE context=? AND next_word=?",
                        new String[]{context, nextWord});
                    if (lc.moveToFirst()) {
                        int lFreq = lc.getInt(0);
                        long lUpdatedAt = lc.isNull(1) ? now : lc.getLong(1);
                        lc.close();
                        int sumFreq = lFreq + bFreq;
                        long maxUpdatedAt = Math.max(lUpdatedAt, bUpdatedAt);
                        db.execSQL("UPDATE ngram_adjacency SET freq=?, updated_at=? WHERE context=? AND next_word=?",
                            new Object[]{sumFreq, maxUpdatedAt, context, nextWord});
                    } else {
                        lc.close();
                        db.execSQL("INSERT INTO ngram_adjacency (context, next_word, freq, updated_at) VALUES (?, ?, ?, ?)",
                            new Object[]{context, nextWord, bFreq, bUpdatedAt});
                    }
                    mergedAdj++;
                }
                bc.close();
            }

            // 3. clipboard(剪切记录) — 按 text 去重，本地没有的插入
            if (tableExists(backupDb, "clipboard")) {
                Cursor bc = backupDb.rawQuery("SELECT text, timestamp FROM clipboard", null);
                while (bc.moveToNext()) {
                    String text = bc.getString(0);
                    long ts = bc.getLong(1);
                    Cursor lc = db.rawQuery("SELECT 1 FROM clipboard WHERE text=?", new String[]{text});
                    if (!lc.moveToFirst()) {
                        lc.close();
                        db.execSQL("INSERT INTO clipboard (text, timestamp) VALUES (?, ?)",
                            new Object[]{text, ts});
                        mergedClip++;
                    } else {
                        lc.close();
                    }
                }
                bc.close();
            }

            // 4. favorites(收藏) — 按 text 去重，本地没有的插入
            if (tableExists(backupDb, "favorites")) {
                Cursor bc = backupDb.rawQuery("SELECT text, timestamp FROM favorites", null);
                while (bc.moveToNext()) {
                    String text = bc.getString(0);
                    long ts = bc.getLong(1);
                    Cursor lc = db.rawQuery("SELECT 1 FROM favorites WHERE text=?", new String[]{text});
                    if (!lc.moveToFirst()) {
                        lc.close();
                        db.execSQL("INSERT INTO favorites (text, timestamp, pinned) VALUES (?, ?, 0)",
                            new Object[]{text, ts});
                        mergedFav++;
                    } else {
                        lc.close();
                    }
                }
                bc.close();
            }

            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }

        return "增量还原完成:\n用户词 +" + mergedPhrases +
            "\n邻接词 +" + mergedAdj +
            "\n剪切记录 +" + mergedClip +
            "\n收藏 +" + mergedFav;
    }

    // [新增手动增量还原-2026-08-05 05:27:52] 判断备份库中某表是否存在
    private boolean tableExists(SQLiteDatabase backupDb, String tableName) {
        Cursor c = backupDb.rawQuery(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", new String[]{tableName});
        boolean exists = c.moveToFirst();
        c.close();
        return exists;
    }

    // [新增手动增量还原-2026-08-05 05:27:52] 判断备份库某表是否有指定列（兼容老库）
    private boolean tableHasColumn(SQLiteDatabase backupDb, String tableName, String columnName) {
        Cursor c = backupDb.rawQuery("PRAGMA table_info(" + tableName + ")", null);
        boolean has = false;
        while (c.moveToNext()) {
            if (columnName.equals(c.getString(1))) { has = true; break; }
        }
        c.close();
        return has;
    }

    public static class CharEntry {
        public char character;
        public String pinyin;
        public int frequency;
        CharEntry(char c, String p, int f) { character = c; pinyin = p; frequency = f; }
    }

    public static class PhraseEntry {
        public String text;
        public String digitSeq;
        public int frequency;
        public long updatedAt; // 2026-08-05: 最近学习时间，支撑热词排序
        public String source;  // [用户词排序加权-2026-11-02] 'user' 用户学过的词 / 'system' 系统词
        PhraseEntry(String t, int f) { text = t; frequency = f; }
    }

    /**
     * 2026-08-05 02:50: N-Gram 邻接词记录
     */
    public static class AdjacencyEntry {
        public int id;
        public String context;
        public String nextWord;
        public int freq;
        public long updatedAt;
        AdjacencyEntry(int id, String context, String nextWord, int freq, long updatedAt) {
            this.id = id;
            this.context = context;
            this.nextWord = nextWord;
            this.freq = freq;
            this.updatedAt = updatedAt;
        }
    }
}
