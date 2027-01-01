package com.ijiazhen.pinyin9x;

import android.content.Context;
import java.util.*;

/**
 * 九宫格拼音引擎
 * 音节表常量，字词通过 DictDBHelper 从 SQLite 查询
 */
public class PinyinEngine {

    private static DictDBHelper dbHelper;

    // 字母到数字键映射
    private static final int[] LETTER_TO_DIGIT = new int[26];
    static {
        String[] groups = {"", "", "abc", "def", "ghi", "jkl", "mno", "pqrs", "tuv", "wxyz"};
        for (int d = 2; d <= 9; d++) {
            for (char c : groups[d].toCharArray()) {
                LETTER_TO_DIGIT[c - 'a'] = d;
            }
        }
    }

    // 数字序列 -> 拼音音节列表
    private static final Map<String, List<String>> DIGIT_TO_SYL = new HashMap<>();

    // [性能优化-2026-11-18] 复用最近一次 segment 结果：
    // 一次按键中 getCandidates() 与 getPinyinDisplay() 会对同一数字串各做一次
    // O(n²) DP 分段。输入法候选计算都在主线程顺序执行，单槽缓存即可命中且无需加锁。
    private static String lastSegKey;
    private static List<List<String>> lastSegResult;

    // 完整拼音音节表 (415条)
    private static final String[] SYLLABLES = {
        "a","ai","an","ang","ao",
        "ba","bai","ban","bang","bao","bei","ben","beng","bi","bian","biao","bie","bin","bing","bo","bu",
        "ca","cai","can","cang","cao","ce","cen","ceng","cha","chai","chan","chang","chao","che","chen","cheng","chi","chong","chou","chu","chua","chuai","chuan","chuang","chui","chun","chuo","ci","cong","cou","cu","cuan","cui","cun","cuo",
        "da","dai","dan","dang","dao","de","dei","den","deng","di","dian","diao","die","ding","diu","dong","dou","du","duan","dui","dun","duo",
        "e","ei","en","eng","er",
        "fa","fan","fang","fei","fen","feng","fo","fou","fu",
        "ga","gai","gan","gang","gao","ge","gei","gen","geng","gong","gou","gu","gua","guai","guan","guang","gui","gun","guo",
        "ha","hai","han","hang","hao","he","hei","hen","heng","hong","hou","hu","hua","huai","huan","huang","hui","hun","huo",
        "ji","jia","jian","jiang","jiao","jie","jin","jing","jiong","jiu","ju","juan","jue","jun",
        "ka","kai","kan","kang","kao","ke","ken","keng","kong","kou","ku","kua","kuai","kuan","kuang","kui","kun","kuo",
        "la","lai","lan","lang","lao","le","lei","leng","li","lia","lian","liang","liao","lie","lin","ling","liu","long","lou","lu","luan","lun","luo","lv","lve",
        "m","ma","mai","man","mang","mao","me","mei","men","meng","mi","mian","miao","mie","min","ming","miu","mo","mou","mu",
        "n","na","nai","nan","nang","nao","ne","nei","nen","neng","ni","nian","niang","niao","nie","nin","ning","niu","nong","nou","nu","nuan","nuo","nv","nve",
        "o","ou",
        "pa","pai","pan","pang","pao","pei","pen","peng","pi","pian","piao","pie","pin","ping","po","pou","pu",
        "qi","qia","qian","qiang","qiao","qie","qin","qing","qiong","qiu","qu","quan","que","qun",
        "ran","rang","rao","re","ren","reng","ri","rong","rou","ru","ruan","rui","run","ruo",
        "sa","sai","san","sang","sao","se","sen","seng","sha","shai","shan","shang","shao","she","shei","shen","sheng","shi","shou","shu","shua","shuai","shuan","shuang","shui","shun","shuo","si","song","sou","su","suan","sui","sun","suo",
        "ta","tai","tan","tang","tao","te","teng","ti","tian","tiao","tie","ting","tong","tou","tu","tuan","tui","tun","tuo",
        "wa","wai","wan","wang","wei","wen","weng","wo","wu",
        "xi","xia","xian","xiang","xiao","xie","xin","xing","xiong","xiu","xu","xuan","xue","xun",
        "ya","yan","yang","yao","ye","yi","yin","ying","yo","yong","you","yu","yuan","yue","yun",
        "za","zai","zan","zang","zao","ze","zei","zen","zeng","zha","zhai","zhan","zhang","zhao","zhe","zhei","zhen","zheng","zhi","zhong","zhou","zhu","zhua","zhuai","zhuan","zhuang","zhui","zhun","zhuo","zi","zong","zou","zu","zuan","zui","zun","zuo"
    };

    static {
        for (String syl : SYLLABLES) {
            String digits = toDigits(syl);
            if (!DIGIT_TO_SYL.containsKey(digits)) {
                DIGIT_TO_SYL.put(digits, new ArrayList<String>());
            }
            DIGIT_TO_SYL.get(digits).add(syl);
        }
    }

    static class Candidate {
        public String text;
        public String pinyin;
        public String type;
        public double score;
        public Candidate(String t, String p, String ty, double s) {
            text = t; pinyin = p; type = ty; score = s;
        }
    }

    private static String toDigits(String syl) {
        StringBuilder sb = new StringBuilder();
        for (char c : syl.toCharArray()) {
            int idx = c - 'a';
            if (idx >= 0 && idx < 26) sb.append(LETTER_TO_DIGIT[idx]);
        }
        return sb.toString();
    }

    public static void init(Context ctx) {
        dbHelper = DictDBHelper.getInstance(ctx);
    }

    /**
     * [模糊音兼容-2026-08-09] 返回音节的模糊音变体列表
     * 支持 in↔ing, an↔ang, en↔eng 三组模糊音
     * 例如 bin→[bin, bing], bing→[bing, bin], an→[an, ang]
     */
    public static List<String> getFuzzySyllables(String syl) {
        List<String> result = new ArrayList<>();
        if (syl == null || syl.isEmpty()) return result;
        result.add(syl);

        // in ↔ ing
        if (syl.endsWith("in") && !syl.endsWith("ing")) {
            result.add(syl + "g");
        } else if (syl.endsWith("ing")) {
            result.add(syl.substring(0, syl.length() - 1));
        }

        // an ↔ ang
        if (syl.endsWith("an") && !syl.endsWith("ang")) {
            result.add(syl + "g");
        } else if (syl.endsWith("ang")) {
            result.add(syl.substring(0, syl.length() - 1));
        }

        // en ↔ eng
        if (syl.endsWith("en") && !syl.endsWith("eng")) {
            result.add(syl + "g");
        } else if (syl.endsWith("eng")) {
            result.add(syl.substring(0, syl.length() - 1));
        }

        return result;
    }

    /**
     * [模糊音兼容-2026-08-09] 扩展拼音列表，加入模糊音变体
     */
    private static List<String> expandFuzzy(List<String> pinyins) {
        List<String> result = new ArrayList<>();
        for (String syl : pinyins) {
            for (String f : getFuzzySyllables(syl)) {
                if (!result.contains(f)) result.add(f);
            }
        }
        return result;
    }

    /**
     * 获取数字串的候选列表
     */
    public static List<Candidate> getCandidates(String digitStr) {
        List<Candidate> results = new ArrayList<>();
        if (dbHelper == null || digitStr.isEmpty()) return results;

        // [用户词排序加权-2026-11-02] 意图：兑现"写一次过，下次就能组词"。
        // 旧逻辑只按 freq 排序：用户新学的词 freq 仅 300，会被同期学到的
        // 4 字噪声词(freq 700/450/350)挤到候选后面甚至第二页，
        // 表现就是"明明学过、库里也有，却怎么都打不出来"。
        long nowSec = System.currentTimeMillis() / 1000;

        // 1. 已知词组查询
        // [入库即命中-2027-01-01] 上限放宽到 1000（覆盖当前库最大同码词数 623）：
        // 只要词进了 phrases 表，哪怕 freq=0 也必须能命中，不允许按 freq DESC 排序后被 LIMIT 截掉。
        List<DictDBHelper.PhraseEntry> phrases = dbHelper.queryPhrasesByDigitSeq(digitStr, 1000);
        for (DictDBHelper.PhraseEntry p : phrases) {
            results.add(new Candidate(p.text, digitStr, "known", scoreFor(p, nowSec)));
        }

        // [词组前缀匹配-2026-08-05] 输入部分数字串时，匹配 digit_seq 以该串开头的词组
        // 例如输入"阿"(2)时匹配"阿姨"(294)，权重低于精确匹配，高于 DP 组合
        // [入库即命中-2027-01-01] 同上，放宽到 1000，避免低频前缀词被截断
        List<DictDBHelper.PhraseEntry> prefixPhrases = dbHelper.queryPhrasesByDigitSeqPrefix(digitStr, 1000);
        for (DictDBHelper.PhraseEntry p : prefixPhrases) {
            results.add(new Candidate(p.text, digitStr, "prefix", scoreFor(p, nowSec) * 0.5));
        }

        // 2. DP 分段候选
        List<List<String>> segmentations = segment(digitStr);
        // [移除乱拼组合-2026-08-09] 主候选只展示词库真实词，不再用 generateCombinations 拼组合；
        // 词库无精确/前缀词且输入有歧义时，主候选为空，靠 +组词 三步上栏精确选拼音组词
        // [单音节单字优先-2026-08-09] 输入恰为完整单音节编码(如 bin=246)时，单字候选绝对优先于词组(known/prefix)
        boolean singlePriority = DIGIT_TO_SYL.containsKey(digitStr);
        double singleBoost = singlePriority ? 1e9 : 0;
        for (List<String> segs : segmentations) {
            // [性能优化-2026-11-18] 原实现无条件对每个分段调用 queryCharsByPinyins，
            // 但 chars 结果只在 segs.size()==1（完整单音节）分支中被使用；
            // 多字拼音分段的这次 SQLite 查询纯属浪费，直接跳过。
            if (segs.size() != 1) continue;

            // [模糊音兼容-2026-08-09] 扩展查询拼音列表，使 bin 也能查到 bing 的字
            List<String> expandedSegs = expandFuzzy(segs);
            List<DictDBHelper.CharEntry> chars = dbHelper.queryCharsByPinyins(expandedSegs, 300);

            List<DictDBHelper.CharEntry> posChars = new ArrayList<>();
            // [模糊音兼容-2026-08-09] 匹配所有模糊音变体
            List<String> fuzzySyls = getFuzzySyllables(segs.get(0));
            for (DictDBHelper.CharEntry ce : chars) {
                if (fuzzySyls.contains(ce.pinyin)) posChars.add(ce);
            }
            if (posChars.isEmpty()) {
                String syl = segs.get(0);
                posChars.add(new DictDBHelper.CharEntry(syl.charAt(0), syl, 0));
            }
            int rank = 0;
            for (DictDBHelper.CharEntry ce : posChars) {
                if (rank >= 50) break;
                results.add(new Candidate(String.valueOf(ce.character), ce.pinyin, "single", ce.frequency * 3 + singleBoost));
                rank++;
            }
        }

        // 3. 前缀/部分匹配 - 查以该数字串开头的所有拼音对应的字
        List<String> prefixPinyins = new ArrayList<>();
        for (Map.Entry<String, List<String>> e : DIGIT_TO_SYL.entrySet()) {
            if (e.getKey().startsWith(digitStr) && e.getKey().length() > digitStr.length()) {
                for (String syl : e.getValue()) {
                    if (!prefixPinyins.contains(syl)) prefixPinyins.add(syl);
                }
            }
        }
        if (!prefixPinyins.isEmpty() && prefixPinyins.size() <= 30) {
            List<DictDBHelper.CharEntry> prefixChars = dbHelper.queryCharsByPinyins(prefixPinyins, 30);
            for (DictDBHelper.CharEntry ce : prefixChars) {
                results.add(new Candidate(String.valueOf(ce.character), ce.pinyin, "partial", ce.frequency * 0.3));
            }
        }

        // 排序去重
        Map<String, Candidate> seen = new LinkedHashMap<>();
        results.sort((a, b) -> Double.compare(b.score, a.score));
        for (Candidate c : results) {
            if (!seen.containsKey(c.text)) {
                seen.put(c.text, c);
            }
        }
        return new ArrayList<>(seen.values());
    }

    /**
     * [用户词排序加权-2026-11-02] 意图：让用户自己学过的词在候选中真正排到前面。
     *
     * 背景实测：系统词库仅 37637 条、抽查日常二字词缺失 63.6%，
     * 用户只能先单字输入；自动学习写入后 freq 仅 300，
     * 而同期被错误分词学到的 4 字词 freq 达 700/450/350，
     * 纯按 freq 排序会把刚学的常用词挤到后面 —— 即"学不会"的体感来源。
     *
     * 加权规则：
     *   用户词(source='user')         × 3.0  —— 用户亲手输入过的优先于系统词
     *   7 天内学过                    × 1.5  —— 最近用过的更容易被再次选中
     *   30 天内学过                   × 1.2
     */
    private static double scoreFor(DictDBHelper.PhraseEntry p, long nowSec) {
        double s = p.frequency * 10.0;
        if ("user".equals(p.source)) s *= 3.0;
        if (p.updatedAt > 0) {
            long ageDays = (nowSec - p.updatedAt) / 86400L;
            if (ageDays <= 7) s *= 1.5;
            else if (ageDays <= 30) s *= 1.2;
        }
        return s;
    }

    /**
     * DP 拼音分段 - segLen² 加权
     */
    private static List<List<String>> segment(String digitStr) {
        // [性能优化-2026-11-18] 复用最近一次分段结果：
        // getCandidates() 生成候选后，getPinyinDisplay() 会用同一数字串再算一遍。
        if (digitStr.equals(lastSegKey) && lastSegResult != null) return lastSegResult;
        int n = digitStr.length();
        if (n == 0) return new ArrayList<>();

        @SuppressWarnings("unchecked")
        List<List<String>>[] dp = new List[n + 1];
        double[] best = new double[n + 1];
        // 2026-08-09: 用 -inf 初始化，使单音节惩罚后的负分路径(如 a/e/o 独立成音节)仍可被记录
        for (int i = 1; i <= n; i++) best[i] = Double.NEGATIVE_INFINITY;
        best[0] = 0;
        dp[0] = new ArrayList<>();

        for (int i = 1; i <= n; i++) {
            for (int j = 0; j < i; j++) {
                String sub = digitStr.substring(j, i);
                List<String> syls = DIGIT_TO_SYL.get(sub);
                if (syls != null && best[j] != Double.NEGATIVE_INFINITY) {
                    // 2026-08-09: 单字母音节(a/e/o/m/n/ng)强惩罚，避免切出孤立的单字音节(如 que/a/bin)
                    double score = best[j] + (sub.length() == 1 ? -100 : sub.length() * sub.length());
                    if (score > best[i]) {
                        best[i] = score;
                        List<List<String>> newDp = new ArrayList<>();
                        if (dp[j].isEmpty()) {
                            for (String syl : syls) {
                                List<String> single = new ArrayList<>();
                                single.add(syl);
                                newDp.add(single);
                            }
                        } else {
                            for (List<String> prefix : dp[j]) {
                                for (String syl : syls) {
                                    List<String> combined = new ArrayList<>(prefix);
                                    combined.add(syl);
                                    newDp.add(combined);
                                }
                            }
                        }
                        dp[i] = newDp;
                    }
                }
            }
        }

        // 前缀匹配
        if (dp[n] == null || dp[n].isEmpty()) {
            for (Map.Entry<String, List<String>> e : DIGIT_TO_SYL.entrySet()) {
                if (e.getKey().startsWith(digitStr) && e.getKey().length() > digitStr.length()) {
                    if (dp[n] == null) dp[n] = new ArrayList<>();
                    for (String syl : e.getValue()) {
                        List<String> seg = new ArrayList<>();
                        seg.add(syl);
                        dp[n].add(seg);
                    }
                }
            }
        }

        List<List<String>> result = dp[n] != null ? dp[n] : new ArrayList<List<String>>();
        lastSegKey = digitStr;
        lastSegResult = result;
        return result;
    }

    /**
     * 获取最佳分段的拼音选项（只返回每个位置的可能拼音，不拼接组合）
     * 返回 null 表示无法完全分段
     */
    public static List<List<String>> getBestSegmentedPinyins(String digitStr) {
        int n = digitStr.length();
        int[] best = new int[n + 1];
        @SuppressWarnings("unchecked")
        List<String>[] dpSegments = new List[n + 1];

        for (int i = 1; i <= n; i++) best[i] = -1;
        best[0] = 0;
        dpSegments[0] = new ArrayList<>();

        for (int i = 1; i <= n; i++) {
            for (int j = 0; j < i; j++) {
                String sub = digitStr.substring(j, i);
                if (DIGIT_TO_SYL.containsKey(sub) && best[j] >= 0) {
                    int score = best[j] + sub.length() * sub.length();
                    if (score > best[i]) {
                        best[i] = score;
                        dpSegments[i] = new ArrayList<>(dpSegments[j]);
                        dpSegments[i].add(sub);
                    }
                }
            }
        }

        if (best[n] < 0) return null;

        List<List<String>> result = new ArrayList<>();
        for (String seg : dpSegments[n]) {
            result.add(DIGIT_TO_SYL.get(seg));
        }
        return result;
    }

    public static List<List<String>> getPinyinSequences(String digitStr) {
        List<List<String>> results = new ArrayList<>();
        enumerateSequences(digitStr, 0, new ArrayList<String>(), results, 30);
        results.sort((a, b) -> Integer.compare(a.size(), b.size()));
        return results;
    }

    /**
     * 2026-08-09: 动态获取拼音选择下一步的可行音节选项
     * 取剩余数字串开头1-6位子串，查内存拼音表 DIGIT_TO_SYL，命中即列出。
     * 不查数据库，不递归，纯 HashMap 查找。
     */
    public static List<String> getNextPinyinOptions(String digitStr, int consumedLen) {
        List<String> result = new ArrayList<>();
        if (digitStr == null || consumedLen < 0 || consumedLen >= digitStr.length()) return result;
        String remaining = digitStr.substring(consumedLen);
        int n = remaining.length();

        // 取开头1-6位子串，查内存拼音表
        for (int len = 1; len <= Math.min(6, n); len++) {
            String sub = remaining.substring(0, len);
            List<String> syls = DIGIT_TO_SYL.get(sub);
            if (syls != null) {
                for (String syl : syls) {
                    // [模糊音兼容-2026-08-09] 加入模糊音变体，使查找/组词也能选到 bing 等
                    for (String f : getFuzzySyllables(syl)) {
                        if (!result.contains(f)) result.add(f);
                    }
                }
            }
        }

        return result;
    }

    /** 返回拼音音节的数字串长度，用于计算已选音节覆盖的位数 */
    public static int pinyinDigitLength(String syl) {
        if (syl == null) return 0;
        return toDigits(syl).length();
    }

    private static void enumerateSequences(String digits, int pos,
                                            List<String> current, List<List<String>> results, int limit) {
        if (results.size() >= limit) return;
        if (pos >= digits.length()) {
            if (!current.isEmpty()) {
                results.add(new ArrayList<>(current));
            }
            return;
        }
        for (int len = 1; len <= Math.min(6, digits.length() - pos); len++) {
            String sub = digits.substring(pos, pos + len);
            List<String> syls = DIGIT_TO_SYL.get(sub);
            if (syls != null) {
                for (String syl : syls) {
                    current.add(syl);
                    enumerateSequences(digits, pos + len, current, results, limit);
                    current.remove(current.size() - 1);
                }
            }
        }
    }

    // [修复-2026-12-22 12:58:08] 意图：数字串末尾无法成合法音节时（如 946644=zhong+4），
    // 整串枚举会返回空导致组合列表消失。这里把末尾剩余数字按 T9 首字母转成字母（4→g），
    // 生成 zhong'g 这类「完整音节 + 不完整尾音」组合，避免左列变空、回显消失。
    private static final char[] DIGIT_TAIL_LETTER = {0, 0, 'a', 'd', 'g', 'j', 'm', 'p', 't', 'w'};

    private static String digitsToTailLetters(String digits) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < digits.length(); i++) {
            int d = digits.charAt(i) - '0';
            if (d >= 2 && d <= 9) sb.append(DIGIT_TAIL_LETTER[d]);
        }
        return sb.toString();
    }

    /** 枚举「完整音节前缀 + 末尾剩余数字转字母」组合，仅当整串无法完整切分时兜底调用 */
    private static void enumerateWithTail(String digits, int pos, List<String> current,
                                          List<List<String>> results, int limit) {
        if (results.size() >= limit) return;
        boolean matched = false;
        for (int len = Math.min(6, digits.length() - pos); len >= 1; len--) {
            String sub = digits.substring(pos, pos + len);
            List<String> syls = DIGIT_TO_SYL.get(sub);
            if (syls != null) {
                matched = true;
                for (String syl : syls) {
                    current.add(syl);
                    enumerateWithTail(digits, pos + len, current, results, limit);
                    current.remove(current.size() - 1);
                }
            }
        }
        if (!matched && pos < digits.length() && !current.isEmpty()) {
            String tail = digitsToTailLetters(digits.substring(pos));
            if (!tail.isEmpty()) {
                List<String> combo = new ArrayList<>(current);
                combo.add(tail);
                results.add(combo);
            }
        }
    }

    public static List<DictDBHelper.CharEntry> getCharsByPinyin(String pinyin, int page, int pageSize) {
        if (dbHelper == null) return new ArrayList<>();
        return dbHelper.queryCharsByPinyin(pinyin, page * pageSize, pageSize);
    }

    public static int getCharCountByPinyin(String pinyin) {
        if (dbHelper == null) return 0;
        return dbHelper.getCharCountByPinyin(pinyin);
    }

    /**
     * [模糊音选字-2026-08-09] 获取拼音及模糊变体的字，合并按频率降序后分页
     * [性能优化-2026-11-18] 分页下推 SQL，不再一次取 9999 行到内存全量排序。
     * 例如 pinyin="bin" 时同时查 bin 和 bing 的字，合并排序后返回指定页
     */
    public static List<DictDBHelper.CharEntry> getCharsByPinyinFuzzy(String pinyin, int page, int pageSize) {
        if (dbHelper == null) return new ArrayList<>();
        List<String> fuzzySyls = getFuzzySyllables(pinyin);
        return dbHelper.queryCharsByPinyinsPaged(fuzzySyls, page * pageSize, pageSize);
    }

    /**
     * [模糊音选字-2026-08-09] 统计拼音及模糊变体的总字数
     * [性能优化-2026-11-18] 多次 COUNT 合并为一条 IN 查询。
     */
    public static int getCharCountByPinyinFuzzy(String pinyin) {
        if (dbHelper == null) return 0;
        return dbHelper.getCharCountByPinyins(getFuzzySyllables(pinyin));
    }

    /**
     * [生成即合法-2026-11-02] 记录用户主动「+组词」三步上栏生成的词。
     * 走 learnUserComposedPhrase（初始频率 600），与手误碎片（300）区分，
     * 使其在任何清理阈值下都不会被误删 —— 生成的词无论是否用过都是合法词。
     */
    public static void addLearnedPhrase(String digitStr, String phrase) {
        if (dbHelper != null) dbHelper.learnUserComposedPhrase(digitStr, phrase);
    }

    // 2026-07-29: 将字符串逐字转拼音数字序列，用于热词自动学习
    // [缺陷标注-2026-11-02] 本方法逐字取「最高频读音」，多音字会写错编码。
    // 全库 534 个多音字受影响，实测 phrases 表已有 1088 条(0.8%)错编码记录
    // （如 银行/行业/同行 被写进 xing 的编码，用 yin hang 永远搜不到）。
    // 新代码请优先使用 toDigitSeq(text, pinyinSeq) 按用户实际读音编码；
    // 本方法仅作为拿不到用户输入拼音时的兜底。
    public static String toDigitSeq(String text) {
        if (dbHelper == null || text.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch < 0x4e00 || ch > 0x9fff) return ""; // 非汉字不处理
            String py = dbHelper.getPinyinForChar(ch);
            if (py == null) return "";
            sb.append(toDigits(py));
        }
        return sb.toString();
    }

    /**
     * [热词编码修正-2026-11-02] 意图：热词入库按「用户实际输入的拼音」编码，
     * 而不是逐字取最高频读音，根治多音字热词写错位导致检索不到的问题。
     *
     * @param text      上屏的汉字串
     * @param pinyinSeq 用户实际选定的拼音音节序列；为 null 或长度不等于字数时
     *                  回退到 toDigitSeq(text)（最高频读音兜底）
     */
    public static String toDigitSeq(String text, List<String> pinyinSeq) {
        if (text == null || text.isEmpty()) return "";
        if (pinyinSeq == null || pinyinSeq.size() != text.length()) {
            return toDigitSeq(text); // 无法逐字对应，走兜底
        }
        StringBuilder sb = new StringBuilder();
        for (String py : pinyinSeq) {
            if (py == null || py.isEmpty()) return toDigitSeq(text);
            sb.append(toDigits(py));
        }
        return sb.toString();
    }

    /** [热词编码修正-2026-11-02] 对外暴露字母→数字键映射，供 IME 侧编码复用 */
    public static int letterToDigit(char c) {
        int idx = c - 'a';
        if (idx < 0 || idx >= 26) return 0;
        return LETTER_TO_DIGIT[idx];
    }

    // ====== [修复-2026-12-22 11:55:00] 意图：九宫左列拼音组合 + 回显按日常词频排序 ======
    // 背景：旧 getPinyinDisplay() 取 segment().get(0)，segment 的 DP 只按 segLen² 打分，
    // 音节表按字母序排列，导致 nihao(64426) 回显成 mi'gan（mi/gan 排在 ni/hao 前面），
    // 而词库里 你好 freq=332885 远大于 蜜柑 7539 —— 用户体感是"你好不是第一位"。
    // 方案：枚举完整拼音组合，用真实词组词频（user×3、近7天×1.5）打分，单字字频兜底，
    // 过滤含单字母音节的垃圾切分，按分数降序返回。
    private static String lastComboKey;
    private static List<List<String>> lastComboRanked;

    private static class RankedCombo {
        List<String> seq;
        double score;
        RankedCombo(List<String> s, double sc) { seq = s; score = sc; }
    }

    /** [修复-2026-12-22 11:55:00] 意图：把词组按汉字最高频读音还原成音节序列，用于区分同数字串的不同拼音 */
    private static List<String> pinyinSeqForPhrase(String phrase, Map<Character, String> cache) {
        if (phrase == null || phrase.isEmpty() || dbHelper == null) return null;
        List<String> syls = new ArrayList<>();
        for (int i = 0; i < phrase.length(); i++) {
            char ch = phrase.charAt(i);
            if (ch < 0x4e00 || ch > 0x9fff) return null;
            String py = cache.get(ch);
            if (py == null) {
                py = dbHelper.getPinyinForChar(ch);
                cache.put(ch, py);
            }
            if (py == null || py.isEmpty()) return null;
            syls.add(py);
        }
        return syls;
    }

    /**
     * [修复-2026-12-22 11:55:00] 意图：为九宫左列提供「按日常词频排序」的拼音组合。
     * 组合条数不固定为 5，由调用方 limit 决定（UI 侧滚动翻页展示）。
     */
    public static List<List<String>> getRankedPinyinCombos(String digitStr, int limit) {
        if (dbHelper == null || digitStr == null || digitStr.isEmpty()) return new ArrayList<>();
        if (digitStr.equals(lastComboKey) && lastComboRanked != null) {
            return new ArrayList<>(lastComboRanked.subList(0, Math.min(limit, lastComboRanked.size())));
        }

        // 1. 枚举完整切分，过滤 e+ai 之类含单字母音节的垃圾组合
        List<List<String>> raw = new ArrayList<>();
        enumerateSequences(digitStr, 0, new ArrayList<String>(), raw, 200);
        // [修复-2026-12-22 12:58:08] 意图：整串无法完整切分（如 946644）时枚举为空，
        // 补入「zhong'g」这类含末尾不完整音节的组合，避免组合列表为空导致显示消失。
        if (raw.isEmpty()) {
            enumerateWithTail(digitStr, 0, new ArrayList<String>(), raw, 200);
        }
        List<List<String>> combos = new ArrayList<>();
        for (List<String> seq : raw) {
            if (seq.size() > 1) {
                boolean junk = false;
                // [修复-2026-12-22 12:58:08] 意图：末尾单字母（zhong'g 的 g）是合法不完整音节，
                // 不再当垃圾过滤；仅过滤非末尾位置的单字母（如 e+ai+jia 的 e）。
                for (int k = 0; k < seq.size(); k++) {
                    if (seq.get(k).length() < 2 && k < seq.size() - 1) { junk = true; break; }
                }
                if (junk) continue;
            }
            combos.add(seq);
        }
        if (combos.isEmpty()) combos = raw;

        // 2. 词组词频打分：同一数字串下所有组合共享 digit_seq，
        //    必须把词组还原成音节序列，才能区分 ni'hao 与 mi'gan。
        Map<Character, String> pyCache = new HashMap<>();
        Map<String, Double> phraseScore = new HashMap<>();
        long nowSec = System.currentTimeMillis() / 1000;
        List<DictDBHelper.PhraseEntry> phrases = dbHelper.queryPhrasesByDigitSeq(digitStr, 200);
        // [修复-2026-12-22 12:42:03] 意图：DFS 枚举被 200 上限截断，短音节垃圾组合先占满名额，
        //   导致 shai|xuan 这类高频词对应的正确组合根本没进候选（只剩 qi'bi'yuan 之类）。
        //   这里把词库命中词组的读音序列补进 combos 并去重，保证常用词的拼音一定在列表里。
        Set<String> comboKeys = new HashSet<>();
        for (List<String> seq : combos) comboKeys.add(String.join("|", seq));
        // [修复-2026-12-22 12:43:06] 意图：输入恰为完整单音节时（如 shai=7424），
        // DFS 枚举会被短音节组合占满名额漏掉它，且 phrases 表只存词组、单字 shai 不在其中。
        // 这里把完整单音节直接补进 combos，保证"输入 shai 就出 shai"，符合人类思维。
        if (DIGIT_TO_SYL.containsKey(digitStr)) {
            for (String syl : DIGIT_TO_SYL.get(digitStr)) {
                if (comboKeys.add(syl)) {
                    List<String> single = new ArrayList<>();
                    single.add(syl);
                    combos.add(single);
                }
            }
        }
        for (DictDBHelper.PhraseEntry p : phrases) {
            List<String> syls = pinyinSeqForPhrase(p.text, pyCache);
            if (syls == null || syls.isEmpty()) continue;
            String key = String.join("|", syls);
            if (comboKeys.add(key)) combos.add(syls);
            double s = scoreFor(p, nowSec);
            Double old = phraseScore.get(key);
            if (old == null || s > old) phraseScore.put(key, s);
        }

        // 3. 单字字频兜底：批量查一次，避免无词组命中时组合顺序随机
        Set<String> sylSet = new HashSet<>();
        for (List<String> seq : combos) sylSet.addAll(seq);
        Map<String, Double> sylFreq = new HashMap<>();
        List<DictDBHelper.CharEntry> chars = dbHelper.queryCharsByPinyins(new ArrayList<>(sylSet), 5000);
        for (DictDBHelper.CharEntry ce : chars) {
            Double old = sylFreq.get(ce.pinyin);
            if (old == null || ce.frequency > old) sylFreq.put(ce.pinyin, (double) ce.frequency);
        }

        // 4. 合并打分降序
        // [修复-2026-12-22 12:43:06] 意图：与 getCandidates 的 singlePriority 一致——
        // 整串数字恰为完整音节时，单音节组合绝对优先于 qi'ci 等多音节切分（人类思维：
        // 敲 shai 就是要 shai，不该被拆成 qi+ci）。
        boolean wholeSyllable = DIGIT_TO_SYL.containsKey(digitStr);
        List<RankedCombo> ranked = new ArrayList<>();
        for (List<String> seq : combos) {
            Double hit = phraseScore.get(String.join("|", seq));
            double score = hit == null ? 0 : hit;
            double fallback = 0;
            for (String syl : seq) {
                Double f = sylFreq.get(syl);
                fallback += Math.log1p(f == null ? 0 : f);
            }
            double boost = (wholeSyllable && seq.size() == 1) ? 1e10 : 0;
            ranked.add(new RankedCombo(seq, score + fallback * 10 + boost));
        }
        Collections.sort(ranked, (a, b) -> Double.compare(b.score, a.score));

        List<List<String>> all = new ArrayList<>();
        for (RankedCombo rc : ranked) all.add(rc.seq);
        lastComboKey = digitStr;
        lastComboRanked = all;
        return new ArrayList<>(all.subList(0, Math.min(limit, all.size())));
    }

    /**
     * [修复-2026-12-22 12:14:51] 意图：左列拼音组合改为「按选中拼音精确检索」。
     * 旧实现（11:55 版）只把读音匹配的词加 1e12 提到前面，读音不符的词
     * （如点 mi'gao 时的「你好」）仍留在候选里，用户体感是"点了组合没生效"。
     * 现改为只保留读音序列与选中组合完全一致的词，其余一律剔除。
     */
    public static List<Candidate> getCandidatesForCombo(String digitStr, List<String> combo) {
        List<Candidate> base = getCandidates(digitStr);
        if (combo == null || combo.isEmpty() || dbHelper == null) return base;
        String target = String.join("|", combo);
        Map<Character, String> pyCache = new HashMap<>();
        List<Candidate> out = new ArrayList<>();
        for (Candidate c : base) {
            String key;
            if ("single".equals(c.type) || "partial".equals(c.type)) {
                key = c.pinyin;
            } else {
                List<String> syls = pinyinSeqForPhrase(c.text, pyCache);
                key = syls == null ? "" : String.join("|", syls);
            }
            if (target.equals(key)) out.add(c);
        }
        // [修复-2026-12-22 12:14:51] 意图：生僻组合无词命中时回退原候选，避免空候选栏
        return out.isEmpty() ? base : out;
    }

    /**
     * 获取数字串对应的拼音显示
     * [修复-2026-12-22 11:55:00] 意图：改用按词频排序的组合，修复 nihao 回显成 migan
     */
    public static List<String> getPinyinDisplay(String digitStr) {
        List<List<String>> combos = getRankedPinyinCombos(digitStr, 1);
        if (!combos.isEmpty()) return combos.get(0);
        return new ArrayList<>();
    }

    /**
     * 获取前缀拼音
     */
    public static List<String> getPrefixPinyin(String digitStr) {
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : DIGIT_TO_SYL.entrySet()) {
            if (entry.getKey().startsWith(digitStr) && entry.getKey().length() > digitStr.length()) {
                for (String syl : entry.getValue()) {
                    if (!result.contains(syl)) result.add(syl);
                }
            }
        }
        if (result.size() > 10) result = result.subList(0, 10);
        return result;
    }
}
