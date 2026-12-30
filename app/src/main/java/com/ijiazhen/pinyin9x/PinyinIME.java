package com.ijiazhen.pinyin9x;

import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.*;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.*;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.*;
import android.graphics.drawable.GradientDrawable;

import java.util.*;

/**
 * 九宫格拼音输入法 - InputMethodService 主类
 * 行业最佳实践: View 缓存、InputConnection 安全调用、生命周期管理
 */
public class PinyinIME extends InputMethodService {

    // === 模式常量 ===
    private static final int MODE_PINYIN = 0;
    private static final int MODE_QWERTY = 1;
    private static final int MODE_SYMBOL = 2;
    private static final int MODE_CURSOR = 3;
    private static final int MODE_NUMBER = 4;
    private static final int MODE_CLIPBOARD = 5;
    private static final int MODE_FAVORITES = 6;

    // === 状态 ===
    private int currentMode = MODE_PINYIN;
    private boolean shiftOn = false;
    private boolean capsLock = false;
    private StringBuilder pinyinDigits = new StringBuilder();
    private List<PinyinEngine.Candidate> candidates = new ArrayList<>();
    private int candidatePage = 0;
    // [候选条数12-2026-08-17] 候选/翻页/查找三处每页统一12条，滚动查看更方便
    private static final int PAGE_SIZE = 12;
    // 2026-08-09: 剪切/收藏列表懒加载分页 — 每页12条，滚动到底追加
    private static final int LIST_PAGE_SIZE = 12;
    private int clipPage = 0;
    private int favPage = 0;
    private boolean clipLoading = false;
    private boolean favLoading = false;
    private boolean selMode = false;
    private KeyButton selToggleBtn;
    private TextView expandToggleBtn;
    private boolean expandMode = false;
    private int expandPage = 0;
    // [候选条数12-2026-08-17] 翻页展开每页12条
    private static final int EXPAND_LOAD = 12;
    private boolean composingExpandMode = false;
    private int composingExpandPage = 0;
    // [候选条数12-2026-08-17] 组词翻页展开每页12条
    private static final int COMPOSING_EXPAND_LOAD = 12;

    // === 三步上栏状态 ===
    private boolean isComposing = false;
    private List<String> composingPinyins;
    private StringBuilder composingChars;
    private int composingIndex;
    private int composingCharPage;
    private int lastComposingIndex = -1;
    private String composingDigitStr;
    // [候选条数12-2026-08-17] 组词选字每页12条
    private static final int COMPOSING_PAGE_SIZE = 12;
    // [拼音组合候选200-2026-08-24] 三步上栏拼音选择阶段候选每页200条
    private static final int PINYIN_SELECT_PAGE_SIZE = 200;

    // 2026-08-09: 撤消缓冲 — 单级一次性，仅记录最近一次删除/清空内容
    private String lastDeleted = null;

    // [热词拆分-2026-08-24] 手动输入缓冲区 — 记录上屏单位序列，用于热词最小词+组合学习
    // [热词编码修正-2026-11-02] 元素由 String 升级为 InputUnit：除文本外还保存
    // 用户实际输入的拼音，使热词入库按真实读音编码，多音字不再写错位。
    private final List<InputUnit> manualInputBuffer = new ArrayList<>();
    private static final int MAX_BUFFER_LEN = 200;

    /**
     * [热词编码修正-2026-11-02] 上屏单位。
     * text    — 上屏的汉字串
     * pinyins — 用户实际选定的拼音音节序列（逐字），长度应等于 text 长度；
     *           拿不到时为 null，此时 splitAndLearn 回退到按字取最高频读音。
     */
    private static class InputUnit {
        final String text;
        final List<String> pinyins;
        InputUnit(String text, List<String> pinyins) {
            this.text = text;
            this.pinyins = pinyins;
        }
    }
    // [热词拆分-2026-08-24] 组合单位总长上限（与 FMM maxWordLen 一致）
    private static final int MAX_COMBO_LEN = 6;

    // [性能优化-2026-08-09] 通用主线程 Handler，用于异步加载剪切/收藏列表后回主线程更新 UI
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // [性能优化-2026-11-18] 单线程后台执行器：串行执行所有词库写入（邻接学习/热词分词/组词），
    // 避免阻塞 UI 线程造成打字卡顿。单线程保证写入顺序，SQLite + WAL 保证与 UI 读并发安全。
    private static final java.util.concurrent.ExecutorService LEARN_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "ime-learn");
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });

    /** 提交一个词库写入任务到后台串行线程；任务内部异常不影响线程继续处理后续任务 */
    private static void runOnLearnThread(Runnable task) {
        try {
            LEARN_EXECUTOR.execute(() -> {
                try {
                    task.run();
                } catch (Throwable ignored) {
                    // 学习失败不影响输入，静默丢弃
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // [移除语音-2026-09-25] 意图：全部去掉语音入口与识别模块

    // [移除热句功能-2026-08-05 05:27:52] 已删除热句渐进式补全状态变量及 lastCommitted

    // === 2026-08-02: N-Gram 邻接联想状态 ===
    private String lastContext = "";              // 上一次上屏的中文文本（非标点），用于逐词邻接学习
    private String segmentFirstWord = "";         // 当前标点段内的第一个词，用于短语邻接学习
    // [增强邻接学习-2026-08-05] 段首词之后的累计文本，用于学习 段首词→后续完整短语
    private String segmentAfterFirst = "";

    // === 符号键盘状态 ===
    // 2026-07-27: 去除分类tab，保留分类标题直接滚动浏览全部符号
    private static final java.util.Map<String, String> BRACKET_PAIRS = new java.util.HashMap<>();
    static {
        BRACKET_PAIRS.put("(", ")");
        BRACKET_PAIRS.put("[", "]");
        BRACKET_PAIRS.put("{", "}");
        // 2026-07-31: 小于号属于数字运算符，不参与自动配对
        BRACKET_PAIRS.put("\u300a", "\u300b");
        BRACKET_PAIRS.put("\u3010", "\u3011");
    }
    private static final String[] SYMBOL_CAT_NAMES = {
        "中文符号", "半角符号", "括号", "数学运算", "特殊符号"
    };
    private static final String[][] SYMBOL_CAT_DATA = {
        // 中文符号 (16个)
        {"，", "。", "？", "！", "；", "：", "、", "…",
         "‘", "’", "\u201c", "\u201d", "【", "】", "《", "》"},
        // 半角符号 (24个)
        {",", ".", "?", "!", ";", ":", "\"", "'",
         "-", "_", "—", "~", "@", "#", "$", "%",
         "\\", "/", "&", "|", "^", "*", "`", "·"},
        // 括号 (8个)
        {"(", ")", "[", "]", "{", "}", "<", ">"},
        // 数学运算 (16个)
        {"+", "-", "×", "÷", "=", "≈", "≠", "±",
         "<", ">", "≤", "≥", "∑", "∏", "√", "∞"},
        // 特殊符号 (16个)
        {"©", "®", "™", "°", "℃", "￥", "€", "£",
         "★", "☆", "◆", "◇", "●", "○", "■", "□"},
    };
    // === 视图 ===
    private LinearLayout rootView;
    private LinearLayout candidateBar;
    private TextView pinyinText;
    private HorizontalScrollView candidateScroll;
    private LinearLayout candidateList;
    // [性能优化-2026-11-18] 候选栏 TextView 复用池：避免每次按键 removeAllViews + new TextView
    private final List<TextView> candidateViewPool = new ArrayList<>();
    private LinearLayout navBar;
    private FrameLayout keyboardContainer;
    private View currentKeyboard;

    // 各键盘视图（缓存）
    private View kbPinyin, kbQwerty, kbSymbol, kbCursor, kbNumber, kbClipboard, kbFavorites;

    // [修复-2026-12-22 11:55:00] 意图：九宫左列双态——标点 / 可滚动翻页拼音组合
    private LinearLayout punctColumn, comboColumn, comboList, comboPager;
    // [修复-2026-12-22 12:49:26] 意图：保存拼音九宫「撤消」按钮引用，按有无输入切换文案 撤消/重置
    private KeyButton pinyinUndoBtn;
    private ScrollView comboScroll;
    private TextView comboPageInfo;
    private int comboPage = 0;
    private static final int COMBO_PAGE_SIZE = 8;   // 每页条数（翻页用，总条数不限制为5）
    private static final int COMBO_ITEM_HEIGHT_DP = 40;
    private static final int COMBO_MAX = 60;        // 左列最多展示组合数
    private List<List<String>> currentCombos = new ArrayList<>();

    // 展开面板
    private View expandPanel;

    // === 管理器 ===
    private ClipDBHelper clipDb;
    private SharedPreferences prefs;

    // === 颜色 (白色主题) ===
    private static final int COLOR_BG = 0xFFF2F2F7;
    private static final int COLOR_SURFACE = 0xFFFFFFFF;
    private static final int COLOR_KEY_BG = 0xFFFFFFFF;
    private static final int COLOR_KEY_HOVER = 0xFFDCDCDC;
    private static final int COLOR_ACCENT = 0xFF007AFF;
    private static final int COLOR_TEXT = 0xFF1C1C1E;
    private static final int COLOR_TEXT_DIM = 0xFF8E8E93;
    private static final int COLOR_TEXT_BRIGHT = 0xFF1C1C1E;
    private static final int COLOR_CANDIDATE_BG = 0xFFE8E8ED;
    private static final int COLOR_NAV_BG = 0xFFF9F9FB;
    private static final int COLOR_NAV_ACTIVE = 0xFF007AFF;
    private static final int COLOR_DIVIDER = 0xFFDCDCE0;

    @Override
    public void onCreate() {
        super.onCreate();
        prefs = getSharedPreferences("pinyin_ime", Context.MODE_PRIVATE);
        PinyinEngine.init(this);
        // [移除热句功能-2026-08-05 05:27:52] 已删除 seedHotSentences 调用
        clipDb = ClipDBHelper.getInstance(this);
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.addPrimaryClipChangedListener(() -> {
                android.content.ClipData cd = cm.getPrimaryClip();
                if (cd != null && cd.getItemCount() > 0) {
                    CharSequence cs = cd.getItemAt(0).getText();
                    if (cs != null && cs.length() > 0) {
                        // 1. 保存到应用内剪切列表 — [性能优化-2026-11-18] 写库移到后台
                        final String clipText = cs.toString();
                        runOnLearnThread(() -> clipDb.addClip(clipText));
                        // 2. 立即清空系统剪切板，防止第三方读取
                        //    用 post 延迟，确保本次回调完成后再清空，避免递归
                        mainHandler.post(() -> {
                            try {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                    cm.clearPrimaryClip();
                                } else {
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("", ""));
                                }
                            } catch (Exception ignored) {}
                        });
                    }
                }
            });
        }
    }

    @Override
    public View onCreateInputView() {
        if (rootView != null) return rootView;
        buildUI();
        return rootView;
    }

    @Override
    public View onCreateCandidatesView() {
        // 候选栏直接集成在键盘视图中，不使用系统 candidates view
        return null;
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        // 智能键盘选择：纯数字验证码才打开数字键盘，否则默认九宫中文
        if (info != null && isNumericVerification(info)) {
            switchToKeyboard(MODE_NUMBER);
        } else {
            switchToKeyboard(MODE_PINYIN);
        }
        updateCandidates();
    }

    private boolean isNumericVerification(EditorInfo info) {
        int inputType = info.inputType & 0x0000000F; // type mask
        if (inputType == android.text.InputType.TYPE_CLASS_NUMBER
            || inputType == android.text.InputType.TYPE_CLASS_PHONE) {
            return true;
        }
        // 检查 numeric 或 numberPassword
        int variation = info.inputType & 0x000000F0;
        if (inputType == android.text.InputType.TYPE_CLASS_NUMBER
            && (variation == android.text.InputType.TYPE_NUMBER_VARIATION_NORMAL
                || variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD)) {
            return true;
        }
        return false;
    }

    // 2026-07-29: 收起键盘时触发热词学习
    @Override
    public void onWindowHidden() {
        super.onWindowHidden();
        // [全模式自动学习-2026-09-16] 意图：收起键盘时不再限定拼音模式，任何模式都自动构建邻接词与用户热词
        splitAndLearn();
        // [增强邻接学习-2026-08-05] 收起键盘时兜底学习 段首词→后续短语（用户未输入标点的情况）
        if (!segmentFirstWord.isEmpty()) {
            learnAdjacencyFromScreen(getCurrentInputConnection(), segmentFirstWord);
            segmentFirstWord = "";
            segmentAfterFirst = "";
            lastContext = "";
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
    }

    // ====== UI 构建 ======
    private void buildUI() {
        Context ctx = this;
        rootView = new LinearLayout(ctx);
        rootView.setOrientation(LinearLayout.VERTICAL);
        rootView.setBackgroundColor(COLOR_BG);

        // 候选栏
        buildCandidateBar(ctx);

        // 导航栏
        buildNavBar(ctx);

        // 键盘容器 — 统一 0.35 屏高度
        keyboardContainer = new FrameLayout(ctx);
        int halfScreenHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.35f);
        keyboardContainer.setLayoutParams(new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, halfScreenHeight));

        // 构建所有键盘
        kbPinyin = buildPinyinKeyboard(ctx);
        kbQwerty = buildQwertyKeyboard(ctx);
        kbSymbol = buildSymbolKeyboard(ctx);
        kbCursor = buildCursorKeyboard(ctx);
        kbNumber = buildNumberKeyboard(ctx);
        kbClipboard = buildClipboardPanel(ctx);
        kbFavorites = buildFavoritesPanel(ctx);

        FrameLayout.LayoutParams kbLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        keyboardContainer.addView(kbPinyin, kbLp);
        keyboardContainer.addView(kbQwerty, kbLp);
        keyboardContainer.addView(kbSymbol, kbLp);
        keyboardContainer.addView(kbCursor, kbLp);
        keyboardContainer.addView(kbNumber, kbLp);
        keyboardContainer.addView(kbClipboard, kbLp);
        keyboardContainer.addView(kbFavorites, kbLp);

        currentKeyboard = kbPinyin;
        switchToKeyboard(MODE_PINYIN);

        rootView.addView(keyboardContainer);
    }

    private void buildCandidateBar(Context ctx) {
        candidateBar = new LinearLayout(ctx);
        candidateBar.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable candidateBorder = new GradientDrawable();
        candidateBorder.setColor(COLOR_SURFACE);
        candidateBorder.setStroke(dp(1), COLOR_TEXT_DIM, dp(5), dp(3));
        candidateBar.setBackground(candidateBorder);
        candidateBar.setPadding(8, 6, 8, 4);

        pinyinText = new TextView(ctx);
        pinyinText.setTextSize(15);
        pinyinText.setTextColor(COLOR_TEXT_DIM);
        // [拼音显示不下沉-2026-08-09] 垂直居中+增大最小高度，避免查找时拼音贴底被遮挡
        pinyinText.setGravity(Gravity.CENTER_VERTICAL);
        pinyinText.setMinHeight(dp(24));

        LinearLayout candidateRow = new LinearLayout(ctx);
        candidateRow.setOrientation(LinearLayout.HORIZONTAL);
        candidateRow.setGravity(Gravity.CENTER_VERTICAL);

        // 2026-07-29: 候选栏最左边添加收起键盘按钮
        // [两侧边距调大一倍-2026-08-17] 收起键盘按钮左/右/上下 padding 翻倍，避免贴边按不到
        TextView hideBtn = new TextView(ctx);
        hideBtn.setText("\u24D2");
        hideBtn.setTextSize(18);
        hideBtn.setTextColor(COLOR_ACCENT);
        hideBtn.setPadding(dp(24), dp(8), dp(8), dp(8));
        hideBtn.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        hideBtn.setOnClickListener(v -> requestHideSelf(0));

        candidateScroll = new HorizontalScrollView(ctx);
        candidateScroll.setHorizontalScrollBarEnabled(false);
        candidateScroll.setLayoutParams(new LinearLayout.LayoutParams(
            0, dp(42), 1));
        candidateList = new LinearLayout(ctx);
        candidateList.setOrientation(LinearLayout.HORIZONTAL);
        candidateList.setGravity(Gravity.CENTER_VERTICAL);
        candidateScroll.addView(candidateList, new ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)));

        // [两侧边距调大一倍-2026-08-17] 翻页按钮左/右/上下 padding 翻倍，避免贴边按不到
        TextView expandBtn = new TextView(ctx);
        expandBtn.setText("\u25BC");
        expandBtn.setTextSize(14);
        expandBtn.setTextColor(COLOR_ACCENT);
        expandBtn.setPadding(dp(8), dp(8), dp(12), dp(8));
        expandBtn.setOnClickListener(v -> toggleExpand());

        candidateRow.addView(hideBtn);
        candidateRow.addView(candidateScroll);
        candidateRow.addView(expandBtn);

        candidateBar.addView(pinyinText);
        candidateBar.addView(candidateRow);
        rootView.addView(candidateBar);
    }

    private void buildNavBar(Context ctx) {
        navBar = new LinearLayout(ctx);
        navBar.setOrientation(LinearLayout.VERTICAL);
        navBar.setBackgroundColor(COLOR_NAV_BG);
        navBar.setPadding(0, 0, 0, 0);

        LinearLayout navRow = new LinearLayout(ctx);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setBackgroundColor(COLOR_NAV_BG);
        navRow.setPadding(0, 0, 0, 0);

        // [导航去收藏剪切平摊-2026-10-14 01:08] 意图：去掉收藏、剪切两个入口，工具间隔拉大并平摊整行
        // [导航顺序调整-2026-11-18] 意图：保留光标入口，顺序调整为 光标 符 英 数 中
        String[] labels = {"光标", "符", "英", "数", "中"};
        final int[] modes = {MODE_CURSOR, MODE_SYMBOL, MODE_QWERTY, MODE_NUMBER, MODE_PINYIN};

        for (int i = 0; i < labels.length; i++) {
            final int mode = modes[i];
            TextView btn = new TextView(ctx);
            btn.setText(labels[i]);
            // [导航字号放大-2026-09-16] 意图：导航工具栏字体放大至 20，提升可读性
            btn.setTextSize(20);
            btn.setTextColor(COLOR_TEXT_DIM);
            btn.setGravity(Gravity.CENTER);
            // [导航间隔拉大-2026-10-14 01:08] 意图：左右 padding 由 2 增大到 12，工具项间距明显拉大
            btn.setPadding(dp(12), dp(8), dp(12), dp(8));
            btn.setOnClickListener(v -> switchToKeyboard(mode));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            navRow.addView(btn, lp);
            btn.setTag("nav_" + mode);
        }

        navBar.addView(navRow);
        rootView.addView(navBar);
    }

    private void switchToKeyboard(int mode) {
        // [全模式自动学习-2026-09-16] 意图：切换键盘即视为一段输入结束，先落盘当前缓冲，确保任何模式下都自动构建邻接词与用户热词
        splitAndLearn();
        // 2026-08-05 02:40: 切换键盘时取消候选栏确认状态
        cancelCandidateConfirm();
        currentMode = mode;
        shiftOn = false;
        capsLock = false;
        selMode = false;
        if (selToggleBtn != null) selToggleBtn.setBackgroundColor(COLOR_KEY_BG);

        kbPinyin.setVisibility(mode == MODE_PINYIN ? View.VISIBLE : View.GONE);
        kbQwerty.setVisibility(mode == MODE_QWERTY ? View.VISIBLE : View.GONE);
        kbSymbol.setVisibility(mode == MODE_SYMBOL ? View.VISIBLE : View.GONE);
        kbCursor.setVisibility(mode == MODE_CURSOR ? View.VISIBLE : View.GONE);
        kbNumber.setVisibility(mode == MODE_NUMBER ? View.VISIBLE : View.GONE);
        kbClipboard.setVisibility(mode == MODE_CLIPBOARD ? View.VISIBLE : View.GONE);
        kbFavorites.setVisibility(mode == MODE_FAVORITES ? View.VISIBLE : View.GONE);

        LinearLayout navRow = (LinearLayout) navBar.getChildAt(0);
        for (int i = 0; i < navRow.getChildCount(); i++) {
            TextView btn = (TextView) navRow.getChildAt(i);
            String tag = (String) btn.getTag();
            boolean active = tag.equals("nav_" + mode);
            btn.setTextColor(active ? COLOR_NAV_ACTIVE : COLOR_TEXT_DIM);
            btn.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
        }

        // 任何键盘切换都清空候选项
        pinyinDigits.setLength(0);
        candidates.clear();
        candidatePage = 0;
        if (expandMode || composingExpandMode) {
            expandMode = false;
            composingExpandMode = false;
            if (expandPanel != null) expandPanel.setVisibility(View.GONE);
            if (currentKeyboard != null) currentKeyboard.setVisibility(View.VISIBLE);
        }
        isComposing = false;
        composingDigitStr = null;
        composingPinyins = null;
        composingChars = null;
        composingIndex = 0;
        composingCharPage = 0;
        lastComposingIndex = 0;
        updateCandidates();

        // 刷新特殊面板
        if (mode == MODE_CLIPBOARD) refreshClipboardList();
        if (mode == MODE_FAVORITES) refreshFavoritesList();
        // 2026-07-27: 切换到符号键盘时刷新内容，修复空白bug
        if (mode == MODE_SYMBOL) refreshSymbolKeyboard();

        updateShiftVisual();
    }

    // ====== 键盘构建 (使用嵌套 LinearLayout，行业推荐做法) ======
    // 2026-07-28 T010+T011+T012: 重构为5×4面板，左侧标点列+底部功能键
    // [修复-2026-12-22 11:55:00] 意图：保持5×4几何不变，把左一列改为双态容器
    //   （标点态 / 拼音组合态）；组合态可滚动翻页，纯文字渲染，不引入 bitmap。
    private View buildPinyinKeyboard(Context ctx) {
        LinearLayout kb = new LinearLayout(ctx);
        kb.setOrientation(LinearLayout.HORIZONTAL);
        kb.setPadding(dp(2), dp(2), dp(2), dp(2));

        // 2026-07-29: 隐藏数字2~9，只显示字母
        String[] t9digits = {"@","2","3","4","5","6","7","8","9"};
        String[] t9labels = {"@","abc","def","ghi","jkl","mno","pqrs","tuv","wxyz"};
        String[] puncts = {"，", "。", "？", "：", "（）"};

        // ---- 左一列：符号列 / 拼音组合列 互斥切换 ----
        // [修复-2026-12-22 12:37:37] 意图：按用户确认恢复 FrameLayout 叠放互斥方案——
        //   有输入且组合非空显示组合列，无输入/上屏后显示符号列；两列不同屏。
        FrameLayout leftSlot = new FrameLayout(ctx);

        // 符号列：原有标点键逻辑原样保留
        punctColumn = new LinearLayout(ctx);
        punctColumn.setOrientation(LinearLayout.VERTICAL);
        for (int r = 0; r < 5; r++) {
            final String punct = puncts[r];
            KeyButton punctBtn = makeKey(ctx, punct, null, COLOR_KEY_BG);
            punctBtn.setOnClickListener(v -> {
                commitText(punct);
                splitAndLearn();
            });
            // [修复-2026-12-22 12:35:00] 意图：符号列是竖直布局，keyLp(1) 的宽度为 0 会把符号键压成 0 宽
            // （weight 在竖直布局只作用于高度），导致符号一直看不见。改为 MATCH_PARENT 宽让符号正常显示。
            LinearLayout.LayoutParams punctLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56));
            punctLp.setMargins(dp(1), dp(1), dp(1), dp(1));
            punctColumn.addView(punctBtn, punctLp);
        }
        // [修复-2026-12-22 12:37:37] 意图：改回 FrameLayout 叠放参数，符号列占满整列
        leftSlot.addView(punctColumn, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 组合态：可滚动列表 + 底部翻页条（全量展示，不限制5条）
        comboColumn = new LinearLayout(ctx);
        comboColumn.setOrientation(LinearLayout.VERTICAL);
        comboColumn.setVisibility(View.GONE);
        comboScroll = new ScrollView(ctx);
        comboList = new LinearLayout(ctx);
        comboList.setOrientation(LinearLayout.VERTICAL);
        comboScroll.addView(comboList, new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // [修复-2026-12-22 11:55:00] 意图：手动滚动时同步页码指示
        comboScroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
            int page = y / (COMBO_PAGE_SIZE * dp(COMBO_ITEM_HEIGHT_DP));
            if (page != comboPage) {
                comboPage = page;
                updateComboPageInfo();
            }
        });
        comboColumn.addView(comboScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        comboPager = new LinearLayout(ctx);
        comboPager.setOrientation(LinearLayout.HORIZONTAL);
        TextView prevBtn = new TextView(ctx);
        prevBtn.setText("‹");
        prevBtn.setTextSize(18);
        prevBtn.setTextColor(COLOR_TEXT_BRIGHT);
        prevBtn.setGravity(Gravity.CENTER);
        prevBtn.setOnClickListener(v -> scrollComboPage(-1));
        comboPager.addView(prevBtn, new LinearLayout.LayoutParams(0, dp(28), 1));
        comboPageInfo = new TextView(ctx);
        comboPageInfo.setText("1/1");
        comboPageInfo.setTextSize(12);
        comboPageInfo.setTextColor(COLOR_TEXT_DIM);
        comboPageInfo.setGravity(Gravity.CENTER);
        comboPager.addView(comboPageInfo, new LinearLayout.LayoutParams(0, dp(28), 2));
        TextView nextBtn = new TextView(ctx);
        nextBtn.setText("›");
        nextBtn.setTextSize(18);
        nextBtn.setTextColor(COLOR_TEXT_BRIGHT);
        nextBtn.setGravity(Gravity.CENTER);
        nextBtn.setOnClickListener(v -> scrollComboPage(1));
        comboPager.addView(nextBtn, new LinearLayout.LayoutParams(0, dp(28), 1));
        comboColumn.addView(comboPager, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(28)));

        // [修复-2026-12-22 12:37:37] 意图：改回 FrameLayout 叠放参数，组合列与符号列互斥
        leftSlot.addView(comboColumn, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        kb.addView(leftSlot, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.MATCH_PARENT, 1));

        // ---- 右侧3列：保持原有5行 × 3键布局与全部按键逻辑 ----
        LinearLayout rightGrid = new LinearLayout(ctx);
        rightGrid.setOrientation(LinearLayout.VERTICAL);
        for (int r = 0; r < 5; r++) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            if (r < 3) {
                // T9 数字行: 3个字母键
                for (int c = 0; c < 3; c++) {
                    int idx = r * 3 + c;
                    KeyButton btn = makeKey(ctx, t9labels[idx], null, COLOR_KEY_BG);
                    if (idx == 0) {
                        // [九键@与空格交换-2026-11-18] 原 @ 位改为空格键，用空白表示
                        btn.setLabel("", null);
                        btn.setOnClickListener(v -> onSpace());
                    } else {
                        final String digit = t9digits[idx];
                        btn.setOnClickListener(v -> onT9Digit(digit));
                        // 2026-07-29: 统一字母键字号，避免 pqrs/wxyz 因长度>3 变小
                        btn.setTextSizes(16, 0);
                    }
                    row.addView(btn, keyLp(1));
                }
            } else if (r == 3) {
                // 2026-08-09: 第四行 清空 | 撤消 | 删除（交换撤消/清空位置）
                KeyButton clearBtn = makeKey(ctx, "清空", null, COLOR_KEY_BG);
                clearBtn.setOnClickListener(v -> onClear());
                row.addView(clearBtn, keyLp(1));
                KeyButton undoBtn = makeKey(ctx, "撤消", null, COLOR_KEY_BG);
                undoBtn.setOnClickListener(v -> onUndo());
                // [修复-2026-12-22 12:49:26] 意图：保存引用，供 updateCandidates 按有无输入切换文案
                pinyinUndoBtn = undoBtn;
                row.addView(undoBtn, keyLp(1));
                KeyButton delBtn = makeKey(ctx, "删除", null, COLOR_KEY_BG);
                delBtn.setOnClickListener(v -> onBackspace());
                row.addView(delBtn, keyLp(1));
            } else {
                // 第五行: [九键@与空格交换-2026-11-18] @ | 换行 | 查找
                KeyButton atBtn = makeKey(ctx, "@", null, COLOR_KEY_BG);
                atBtn.setOnClickListener(v -> commitText("@"));
                row.addView(atBtn, keyLp(1));
                KeyButton newlineBtn = makeKey(ctx, "\u21B5", null, COLOR_KEY_BG);
                // [换行触发发送-2026-09-16] 意图：中文换行键优先触发输入框动作（发送/搜索/完成），无动作则提交换行
                newlineBtn.setOnClickListener(v -> commitEnterOrAction());
                row.addView(newlineBtn, keyLp(1));
                KeyButton searchBtn = makeKey(ctx, "查找", null, COLOR_KEY_BG);
                searchBtn.setOnClickListener(v -> doWordSearch());
                row.addView(searchBtn, keyLp(1));
            }
            rightGrid.addView(row);
        }
        kb.addView(rightGrid, new LinearLayout.LayoutParams(0,
            ViewGroup.LayoutParams.MATCH_PARENT, 3));

        return kb;
    }

    private View buildQwertyKeyboard(Context ctx) {
        LinearLayout kb = new LinearLayout(ctx);
        kb.setOrientation(LinearLayout.VERTICAL);
        kb.setPadding(dp(2), dp(2), dp(2), dp(2));

        // Row 1
        String[] row1 = {"q","w","e","r","t","y","u","i","o","p"};
        kb.addView(makeKeyRow(ctx, row1));

        // Row 2
        String[] row2 = {"a","s","d","f","g","h","j","k","l"};
        kb.addView(makeKeyRow(ctx, row2));

        // Row 3
        LinearLayout row3 = new LinearLayout(ctx);
        row3.setOrientation(LinearLayout.HORIZONTAL);

        KeyButton shiftBtn = makeKey(ctx, "\u21E7", null, COLOR_KEY_BG);
        shiftBtn.setTag("shift_key");
        shiftBtn.setOnClickListener(v -> {
            capsLock = false;
            shiftOn = !shiftOn;
            updateShiftVisual();
        });
        shiftBtn.setOnLongClickListener(v -> {
            capsLock = true;
            shiftOn = true;
            updateShiftVisual();
            return true;
        });
        row3.addView(shiftBtn, keyLp(1));

        String[] row3b = {"z","x","c","v","b","n","m"};
        for (String s : row3b) {
            KeyButton btn = makeKey(ctx, s, null, COLOR_KEY_BG);
            btn.setOnClickListener(v -> onQwertyKey(s));
            row3.addView(btn, keyLp(1));
        }

        KeyButton commaBtn2 = makeKey(ctx, ",", null, COLOR_KEY_BG);
        commaBtn2.setOnClickListener(v -> onQwertyKey(","));
        row3.addView(commaBtn2, keyLp(1));
        kb.addView(row3);

        // Row 4 [英文键盘交换替换-2026-10-14 01:08] 意图：清空↔粘贴交换后粘贴改为对括号()，删除↔光标交换后光标改为半角问号?
        LinearLayout row4 = new LinearLayout(ctx);
        row4.setOrientation(LinearLayout.HORIZONTAL);

        KeyButton questionBtn = makeKey(ctx, "?", null, COLOR_KEY_BG);
        questionBtn.setOnClickListener(v -> onQwertyKey("?"));
        row4.addView(questionBtn, keyLp(1));

        KeyButton bracketBtn = makeKey(ctx, "()", null, COLOR_KEY_BG);
        bracketBtn.setOnClickListener(v -> commitSymbol("("));
        row4.addView(bracketBtn, keyLp(1));

        KeyButton spaceBtn2 = makeKey(ctx, "空格", null, COLOR_KEY_BG);
        spaceBtn2.setOnClickListener(v -> onSpace());
        row4.addView(spaceBtn2, keyLp(1));

        KeyButton dotBtn = makeKey(ctx, ".", null, COLOR_KEY_BG);
        dotBtn.setOnClickListener(v -> onQwertyKey("."));
        row4.addView(dotBtn, keyLp(1));

        KeyButton enterBtn = makeKey(ctx, "\u21B5", null, COLOR_KEY_BG);
        enterBtn.setOnClickListener(v -> onEnter());
        row4.addView(enterBtn, keyLp(1));
        kb.addView(row4);

        // Row 5: 撤消 剪切 复制 清空 删除
        LinearLayout row5 = new LinearLayout(ctx);
        row5.setOrientation(LinearLayout.HORIZONTAL);
        addCursorKey(row5, ctx, "\u64a4\u6d88", 16, 1);
        addCursorKey(row5, ctx, "\u526a\u5207", 12, 1);
        addCursorKey(row5, ctx, "\u590d\u5236", 13, 1);
        KeyButton clearBtn2 = makeKey(ctx, "\u6e05\u7a7a", null, COLOR_KEY_BG);
        clearBtn2.setOnClickListener(v -> onClear());
        row5.addView(clearBtn2, keyLp(1));
        KeyButton delBtn = makeKey(ctx, "\u5220\u9664", null, COLOR_KEY_BG);
        delBtn.setOnClickListener(v -> onBackspace());
        row5.addView(delBtn, keyLp(1));
        kb.addView(row5);

        return kb;
    }

    private LinearLayout makeKeyRow(Context ctx, String[] keys) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        for (String s : keys) {
            KeyButton btn = makeKey(ctx, s, null, COLOR_KEY_BG);
            btn.setOnClickListener(v -> onQwertyKey(s));
            row.addView(btn, keyLp(1));
        }
        return row;
    }

    private void updateShiftVisual() {
        View shiftBtn = rootView.findViewWithTag("shift_key");
        if (shiftBtn != null) {
            if (capsLock) {
                shiftBtn.setBackgroundColor(0xFFFF9500);
            } else {
                shiftBtn.setBackgroundColor(shiftOn ? COLOR_ACCENT : COLOR_KEY_BG);
            }
        }
        updateQwertyCase(kbQwerty);
    }

    private void updateQwertyCase(View parent) {
        if (parent instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) parent;
            for (int i = 0; i < vg.getChildCount(); i++) {
                View child = vg.getChildAt(i);
                if (child instanceof KeyButton) {
                    KeyButton kb = (KeyButton) child;
                    String label = kb.getMainLabel();
                    if (label != null && label.length() == 1 && Character.isLetter(label.charAt(0))) {
                        kb.setLabel(shiftOn ? label.toUpperCase() : label.toLowerCase(), null);
                    }
                } else if (child instanceof ViewGroup) {
                    updateQwertyCase(child);
                }
            }
        }
    }

    private KeyButton makeKey(Context ctx, String label, String subLabel, int bgColor) {
        KeyButton btn = new KeyButton(ctx);
        btn.setLabel(label, subLabel);
        btn.setBackgroundColor(bgColor);
        btn.setTextSizes(16, 0);
        return btn;
    }

    private View buildSymbolKeyboard(Context ctx) {
        LinearLayout kb = new LinearLayout(ctx);
        kb.setOrientation(LinearLayout.VERTICAL);
        kb.setPadding(dp(2), dp(2), dp(2), dp(2));
        kb.setTag("symbol_kb");

        // 2026-07-27: 删除分类tab，直接滚动浏览全部符号
        // 符号滚动区域 — 单页垂直滚动，包含全部分类
        ScrollView symScroll = new ScrollView(ctx);
        symScroll.setTag("symbol_scroll");
        LinearLayout symContainer = new LinearLayout(ctx);
        symContainer.setOrientation(LinearLayout.VERTICAL);
        symContainer.setTag("symbol_container");
        symScroll.addView(symContainer, new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        kb.addView(symScroll, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        refreshSymbolKeyboard();
        return kb;
    }

    private void refreshSymbolKeyboard() {
        if (kbSymbol == null) return;

        // 2026-07-27: 去除分类tab，直接渲染全部分类带标题滚动浏览
        // 渲染全部分类到单一滚动容器
        View container = kbSymbol.findViewWithTag("symbol_container");
        if (!(container instanceof LinearLayout)) return;
        LinearLayout symContainer = (LinearLayout) container;
        symContainer.removeAllViews();
        Context ctx = this;

        for (int cat = 0; cat < SYMBOL_CAT_NAMES.length; cat++) {
            // 分类标题
            TextView header = new TextView(ctx);
            header.setText(SYMBOL_CAT_NAMES[cat]);
            header.setTextSize(13);
            header.setTextColor(COLOR_TEXT_DIM);
            header.setPadding(dp(4), dp(6), dp(4), dp(4));
            header.setTag("sym_header_" + cat);
            symContainer.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // 符号网格
            String[] data = SYMBOL_CAT_DATA[cat];
            int totalRows = (data.length + 3) / 4;
            for (int row = 0; row < totalRows; row++) {
                LinearLayout rowLayout = new LinearLayout(ctx);
                rowLayout.setOrientation(LinearLayout.HORIZONTAL);
                for (int col = 0; col < 4; col++) {
                    int idx = row * 4 + col;
                    if (idx < data.length) {
                        final String sym = data[idx];
                        KeyButton btn = makeKey(ctx, sym, null, COLOR_KEY_BG);
                        btn.setOnClickListener(v -> commitSymbol(sym));
                        rowLayout.addView(btn, keyLp(1));
                    } else {
                        View empty = new View(ctx);
                        rowLayout.addView(empty, keyLp(1));
                    }
                }
                symContainer.addView(rowLayout);
            }
        }

        // 2026-07-27: 去除自动滚动定位，用户自行滚动浏览
    }

    // 2026-07-28 T015: 光标键盘文字替换
    private View buildCursorKeyboard(Context ctx) {
        LinearLayout kb = new LinearLayout(ctx);
        kb.setOrientation(LinearLayout.VERTICAL);
        kb.setPadding(dp(2), dp(2), dp(2), dp(2));

        // Row 1: [Home] [↑] [End] [全选]
        LinearLayout r1 = new LinearLayout(ctx); r1.setOrientation(LinearLayout.HORIZONTAL);
        addCursorKey(r1, ctx, "Home", 2, 1);
        addCursorKey(r1, ctx, "\u2191", 1, 1);
        addCursorKey(r1, ctx, "End", 6, 1);
        addCursorKey(r1, ctx, "\u5168\u9009", 9, 1);
        kb.addView(r1);

        // 2026-07-29: Row 2 [←] [选择] [→] [复制] - 删除↔复制交换
        LinearLayout r2 = new LinearLayout(ctx); r2.setOrientation(LinearLayout.HORIZONTAL);
        addCursorKey(r2, ctx, "\u2190", 3, 1);
        selToggleBtn = makeKey(ctx, "\u9009\u62e9", null, COLOR_KEY_BG);
        selToggleBtn.setOnClickListener(v -> { selMode = !selMode; updateSelButton(); });
        r2.addView(selToggleBtn, keyLp(1));
        addCursorKey(r2, ctx, "\u2192", 5, 1);
        addCursorKey(r2, ctx, "\u590d\u5236", 13, 1);
        kb.addView(r2);

        // 2026-08-05 02:20: Row 3 [PgUp] [↓] [PgDn] [剪切] - 撤消↔PgUp、删除↔PgDn 交换后
        LinearLayout r3 = new LinearLayout(ctx); r3.setOrientation(LinearLayout.HORIZONTAL);
        addCursorKey(r3, ctx, "PgUp", 7, 1);
        addCursorKey(r3, ctx, "\u2193", 4, 1);
        addCursorKey(r3, ctx, "PgDn", 8, 1);
        addCursorKey(r3, ctx, "\u526a\u5207", 12, 1);
        kb.addView(r3);

        // 2026-08-05 02:20: Row 4 [收藏列表] [剪切列表] [粘贴] [删除] - 空格移出，删除移入
        LinearLayout r4 = new LinearLayout(ctx); r4.setOrientation(LinearLayout.HORIZONTAL);
        KeyButton favListBtn = makeKey(ctx, "\u6536\u85cf\u5217\u8868", null, COLOR_KEY_BG);
        favListBtn.setOnClickListener(v -> switchToKeyboard(MODE_FAVORITES));
        r4.addView(favListBtn, keyLp(1));
        KeyButton clipListBtn = makeKey(ctx, "\u526a\u5207\u5217\u8868", null, COLOR_KEY_BG);
        clipListBtn.setOnClickListener(v -> switchToKeyboard(MODE_CLIPBOARD));
        r4.addView(clipListBtn, keyLp(1));
        addCursorKey(r4, ctx, "\u7c98\u8d34", 14, 1);
        addCursorKey(r4, ctx, "\u5220\u9664", 15, 1);
        kb.addView(r4);

        // 2026-08-05 02:20: Row 5 [撤消] [空格] [清空] [换行] - 撤消/空格移入，PgUp/PgDn 移出
        LinearLayout r5 = new LinearLayout(ctx); r5.setOrientation(LinearLayout.HORIZONTAL);
        addCursorKey(r5, ctx, "\u64a4\u6d88", 16, 1);
        KeyButton spaceBtn5 = makeKey(ctx, "\u7a7a\u683c", null, COLOR_KEY_BG);
        spaceBtn5.setOnClickListener(v -> onSpace());
        r5.addView(spaceBtn5, keyLp(1));
        KeyButton clearBtn5 = makeKey(ctx, "\u6e05\u7a7a", null, COLOR_KEY_BG);
        clearBtn5.setOnClickListener(v -> onClear());
        r5.addView(clearBtn5, keyLp(1));
        KeyButton newlineBtn = makeKey(ctx, "\u21B5", null, COLOR_KEY_BG);
        // [换行触发发送-2026-09-16] 意图：光标键盘换行键优先触发输入框动作，无动作则提交换行
        newlineBtn.setOnClickListener(v -> commitEnterOrAction());
        r5.addView(newlineBtn, keyLp(1));
        kb.addView(r5);

        return kb;
    }

    private void addCursorKey(LinearLayout row, Context ctx, String label, int action, float weight) {
        if (label.isEmpty()) {
            View empty = new View(ctx);
            row.addView(empty, keyLp(weight));
            return;
        }
        KeyButton btn = makeKey(ctx, label, null, COLOR_KEY_BG);
        btn.setOnClickListener(v -> onCursorAction(action));
        row.addView(btn, keyLp(weight));
    }

    // 2026-07-28 T013+T014: 重构为5×4面板，左侧运算符+底部功能键
    private View buildNumberKeyboard(Context ctx) {
        LinearLayout kb = new LinearLayout(ctx);
        kb.setOrientation(LinearLayout.VERTICAL);
        kb.setPadding(dp(2), dp(2), dp(2), dp(2));

        String[] ops = {"+", "-", "*", "/", "%"};
        int[] nums = {1,2,3,4,5,6,7,8,9};

        for (int r = 0; r < 5; r++) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);

            if (r == 4) {
                // 2026-07-31: 第五行: 撤消 | 清空 | 删除 | 换行（% 改为换行，换行与撤消交换位置）
                KeyButton undoBtn = makeKey(ctx, "\u64a4\u6d88", null, COLOR_KEY_BG);
                undoBtn.setOnClickListener(v -> onUndoCursor());
                row.addView(undoBtn, keyLp(1));
                KeyButton clearBtn = makeKey(ctx, "\u6e05\u7a7a", null, COLOR_KEY_BG);
                clearBtn.setOnClickListener(v -> onClear());
                row.addView(clearBtn, keyLp(1));
                KeyButton delBtn = makeKey(ctx, "\u5220\u9664", null, COLOR_KEY_BG);
                delBtn.setOnClickListener(v -> onBackspace());
                row.addView(delBtn, keyLp(1));
                KeyButton newlineBtn = makeKey(ctx, "\u21B5", null, COLOR_KEY_BG);
                // [换行触发发送-2026-09-16] 意图：数字键盘换行键优先触发输入框动作，无发送动作则提交换行
                newlineBtn.setOnClickListener(v -> commitEnterOrAction());
                row.addView(newlineBtn, keyLp(1));
                kb.addView(row);
                continue;
            }

            // 左侧运算符
            final String opSym = ops[r];
            KeyButton opBtn = makeKey(ctx, opSym, null, COLOR_KEY_BG);
            opBtn.setOnClickListener(v -> commitText(opSym));
            row.addView(opBtn, keyLp(1));

            if (r < 3) {
                // 数字行
                for (int c = 0; c < 3; c++) {
                    final String digit = String.valueOf(nums[r * 3 + c]);
                    KeyButton btn = makeKey(ctx, digit, null, COLOR_KEY_BG);
                    btn.setOnClickListener(v -> onNumberKey(digit));
                    row.addView(btn, keyLp(1));
                }
            } else {
                // 第四行: . 0 =
                KeyButton dotBtn = makeKey(ctx, ".", null, COLOR_KEY_BG);
                dotBtn.setOnClickListener(v -> onNumberKey("."));
                row.addView(dotBtn, keyLp(1));
                KeyButton zeroBtn = makeKey(ctx, "0", null, COLOR_KEY_BG);
                zeroBtn.setOnClickListener(v -> onNumberKey("0"));
                row.addView(zeroBtn, keyLp(1));
                KeyButton eqBtn = makeKey(ctx, "=", null, COLOR_KEY_BG);
                eqBtn.setOnClickListener(v -> onCalculate());
                row.addView(eqBtn, keyLp(1));
            }
            kb.addView(row);
        }

        return kb;
    }

    // 2026-07-28 T018: 移除底部操作栏，操作按钮移至每条目内
    private View buildClipboardPanel(Context ctx) {
        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);

        final ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        scroll.setTag("clip_scroll");
        // 2026-08-09: 滚动到底自动加载下一页
        scroll.getViewTreeObserver().addOnScrollChangedListener(() -> {
            if (scroll.getChildAt(0) == null) return;
            if (clipLoading) return;
            View inner = scroll.getChildAt(0);
            int sy = scroll.getScrollY();
            int h = scroll.getHeight();
            int ch = inner.getHeight();
            if (sy + h >= ch - dp(8)) {
                clipPage++;
                appendClipboardPage();
            }
        });
        LinearLayout listContainer = new LinearLayout(ctx);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setTag("clip_list");
        scroll.addView(listContainer, new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        panel.addView(scroll, llp);

        return panel;
    }

    private View buildFavoritesPanel(Context ctx) {
        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);

        final ScrollView scroll = new ScrollView(ctx);
        scroll.setFillViewport(true);
        scroll.setTag("fav_scroll");
        // 2026-08-09: 滚动到底自动加载下一页
        scroll.getViewTreeObserver().addOnScrollChangedListener(() -> {
            if (scroll.getChildAt(0) == null) return;
            if (favLoading) return;
            View inner = scroll.getChildAt(0);
            int sy = scroll.getScrollY();
            int h = scroll.getHeight();
            int ch = inner.getHeight();
            if (sy + h >= ch - dp(8)) {
                favPage++;
                appendFavoritesPage();
            }
        });
        LinearLayout listContainer = new LinearLayout(ctx);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setTag("fav_list");
        scroll.addView(listContainer, new ScrollView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1);
        panel.addView(scroll, llp);

        return panel;
    }

    // ====== 键盘输入处理 ======
    private void onT9Digit(String digit) {
        if (isComposing) return;
        // [移除热句功能-2026-08-05 05:27:52] 已删除 clearHotSentenceState 调用
        pinyinDigits.append(digit);
        candidates = PinyinEngine.getCandidates(pinyinDigits.toString());
        updateCandidates();
    }

    private void onQwertyKey(String key) {
        String text = key;
        if (text.length() == 1 && Character.isLetter(text.charAt(0))) {
            text = (capsLock || shiftOn) ? text.toUpperCase() : text.toLowerCase();
            if (shiftOn && !capsLock) { shiftOn = false; updateShiftVisual(); }
        }
        commitText(text);
    }

    private void onSymbolKey(String sym) {
        commitText(sym);
    }

    private void onNumberKey(String num) {
        commitText(num);
    }

    // 2026-07-29: =号公式计算
    private void onCalculate() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) { commitText("="); return; }
        CharSequence before = ic.getTextBeforeCursor(200, 0);
        if (before == null || before.length() == 0) { commitText("="); return; }
        String text = before.toString();
        // 从后往前提取数学表达式
        String expr = extractExpression(text);
        if (expr.isEmpty()) { commitText("="); return; }
        try {
            double result = evalExpression(expr);
            String resultStr;
            if (result == (long) result) {
                resultStr = String.valueOf((long) result);
            } else {
                resultStr = String.valueOf(result);
            }
            // 2026-08-01: 4 条候选：①完整算式 ②=结果 ③原式 ④纯结果
            pinyinDigits.setLength(0);
            candidates.clear();
            candidates.add(new PinyinEngine.Candidate(expr + "=" + resultStr, "", "calc", 1));
            candidates.add(new PinyinEngine.Candidate("=" + resultStr, "", "calc", 1));
            candidates.add(new PinyinEngine.Candidate(expr, "", "calc", 1));
            candidates.add(new PinyinEngine.Candidate(resultStr, "", "calc", 1));
            updateCandidates();
        } catch (Exception e) {
            pinyinDigits.setLength(0);
            candidates.clear();
            candidates.add(new PinyinEngine.Candidate("计算错误", "", "error", 0));
            updateCandidates();
        }
    }

    private String extractExpression(String text) {
        StringBuilder sb = new StringBuilder();
        boolean hasDigit = false;
        for (int i = text.length() - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (Character.isDigit(c) || c == '.' || c == '+' || c == '-' || c == '*' || c == '/' || c == '(' || c == ')') {
                sb.insert(0, c);
                if (Character.isDigit(c)) hasDigit = true;
            } else if (c == 'x' || c == 'X' || c == '\u00d7') {
                sb.insert(0, '*');
            } else if (c == '\u00f7') {
                sb.insert(0, '/');
            } else if (c == ' ') {
                continue;
            } else {
                break;
            }
        }
        return hasDigit ? sb.toString() : "";
    }

    private double evalExpression(String expr) {
        return new ExpressionEvaluator(expr).parse();
    }

    // 2026-07-29: 简单递归下降表达式求值器 (+, -, *, /, 括号, 小数)
    static class ExpressionEvaluator {
        private String expr;
        private int pos;

        ExpressionEvaluator(String expr) { this.expr = expr; this.pos = 0; }

        double parse() {
            double val = parseAddSub();
            if (pos < expr.length()) throw new RuntimeException("Unexpected char");
            return val;
        }

        double parseAddSub() {
            double left = parseMulDiv();
            while (pos < expr.length()) {
                char op = expr.charAt(pos);
                if (op == '+') { pos++; left += parseMulDiv(); }
                else if (op == '-') { pos++; left -= parseMulDiv(); }
                else break;
            }
            return left;
        }

        double parseMulDiv() {
            double left = parseAtom();
            while (pos < expr.length()) {
                char op = expr.charAt(pos);
                if (op == '*') { pos++; left *= parseAtom(); }
                else if (op == '/') { pos++; double d = parseAtom(); if (d == 0) throw new RuntimeException("Div by zero"); left /= d; }
                else break;
            }
            return left;
        }

        double parseAtom() {
            if (pos >= expr.length()) throw new RuntimeException("Unexpected end");
            char c = expr.charAt(pos);
            if (c == '(') {
                pos++;
                double val = parseAddSub();
                if (pos >= expr.length() || expr.charAt(pos) != ')') throw new RuntimeException("Missing )");
                pos++;
                return val;
            }
            if (c == '-') {
                pos++;
                return -parseAtom();
            }
            int start = pos;
            while (pos < expr.length() && (Character.isDigit(expr.charAt(pos)) || expr.charAt(pos) == '.')) pos++;
            if (start == pos) throw new RuntimeException("Expected number");
            return Double.parseDouble(expr.substring(start, pos));
        }
    }

    private void onSpace() {
        if (currentMode == MODE_PINYIN && pinyinDigits.length() > 0 && !candidates.isEmpty()) {
            commitText(candidates.get(0).text);
            onCandidateSelected();
        } else {
            commitText(" ");
        }
    }

    private void onEnter() {
        if (currentMode == MODE_PINYIN && pinyinDigits.length() > 0 && !candidates.isEmpty()) {
            commitText(candidates.get(0).text);
            pinyinDigits.setLength(0);
            candidates.clear();
            updateCandidates();
        }
        // [换行触发发送-2026-09-16] 意图：英文换行键优先触发输入框动作，无动作则提交换行
        commitEnterOrAction();
    }

    // [换行触发发送-2026-09-16] 意图：中文/数字/英文换行键统一入口
    // 输入框存在发送/搜索/完成等 IME 动作时触发该动作，否则回退为提交换行
    private void commitEnterOrAction() {
        EditorInfo info = getCurrentInputEditorInfo();
        boolean hasAction = false;
        if (info != null && (info.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0) {
            int action = info.imeOptions & EditorInfo.IME_MASK_ACTION;
            hasAction = action != EditorInfo.IME_ACTION_NONE
                && action != EditorInfo.IME_ACTION_UNSPECIFIED;
        }
        if (hasAction) {
            splitAndLearn();
            sendDefaultEditorAction(true);
        } else {
            commitText("\n");
        }
    }

    private void onBackspace() {
        if (isComposing) {
            if (inPinyinSelectionPhase()) {
                if (!composingPinyins.isEmpty()) {
                    composingPinyins.remove(composingPinyins.size() - 1);
                    composingIndex = composingPinyins.size();
                    composingExpandPage = 0;
                    showComposingPhase();
                } else {
                    isComposing = false;
                    pinyinDigits.append(composingDigitStr);
                    candidates = PinyinEngine.getCandidates(pinyinDigits.toString());
                    updateCandidates();
                }
                return;
            }
            if (composingPinyins != null && !composingPinyins.isEmpty() && composingIndex > 0) {
                composingIndex--;
                composingCharPage = 0;
                if (composingChars.length() > 0) composingChars.deleteCharAt(composingChars.length() - 1);
                showComposingPhase();
            } else {
                isComposing = false;
                pinyinDigits.append(composingDigitStr);
                candidates = PinyinEngine.getCandidates(pinyinDigits.toString());
                updateCandidates();
            }
            return;
        }
        if (currentMode == MODE_PINYIN && pinyinDigits.length() > 0) {
            pinyinDigits.setLength(pinyinDigits.length() - 1);
            candidates = PinyinEngine.getCandidates(pinyinDigits.toString());
            updateCandidates();
        } else {
            // [删除恢复累积-2026-08-09] 每次删除都前插累积到撤销缓冲，支持本次会话全部恢复
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) {
                CharSequence deleted = ic.getTextBeforeCursor(1, 0);
                if (deleted != null && deleted.length() > 0) {
                    lastDeleted = deleted.toString() + (lastDeleted != null ? lastDeleted : "");
                }
                ic.deleteSurroundingText(1, 0);
            }
        }
    }

    private void onCursorAction(int action) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        switch (action) {
            case 1:  sendCursorKey(ic, KeyEvent.KEYCODE_DPAD_UP); break;
            case 2:  goToLineStart(ic); break;
            case 3:  sendCursorKey(ic, KeyEvent.KEYCODE_DPAD_LEFT); break;
            case 4:  sendCursorKey(ic, KeyEvent.KEYCODE_DPAD_DOWN); break;
            case 5:  sendCursorKey(ic, KeyEvent.KEYCODE_DPAD_RIGHT); break;
            case 6:  goToLineEnd(ic); break;
            case 7:  moveCursorByLines(ic, -10); break;
            case 8:  moveCursorByLines(ic, 10); break;
            case 9:  ic.performContextMenuAction(android.R.id.selectAll); break;
            case 11: commitText("\t"); break;
            case 12: ic.performContextMenuAction(android.R.id.cut); break;
            case 13: ic.performContextMenuAction(android.R.id.copy); break;
            case 14: switchToKeyboard(MODE_CLIPBOARD); break;
            case 15: onCursorDelete(); break;
            case 16: onUndoCursor(); break;
        }
    }

    private void goToLineStart(InputConnection ic) {
        // Home = 正文开头
        if (selMode) {
            // Shift连选：从0选到当前光标末尾位置
            int cursorEnd = getCursorEndPos(ic);
            ic.setSelection(0, cursorEnd);
        } else {
            ic.setSelection(0, 0);
        }
    }

    private void goToLineEnd(InputConnection ic) {
        // End = 正文结尾
        int totalLen = getFullTextLength(ic);
        if (selMode) {
            // Shift连选：从当前光标起始位置选到全文末尾
            int cursorStart = getCursorStartPos(ic);
            ic.setSelection(cursorStart, totalLen);
        } else {
            ic.setSelection(totalLen, totalLen);
        }
    }

    // 获取选区起始绝对位置（无选区时=光标位置）
    // getTextBeforeCursor 在有选区时返回选区前的文本，无选区时返回光标前的文本
    private int getCursorStartPos(InputConnection ic) {
        CharSequence before = ic.getTextBeforeCursor(100000, 0);
        return before != null ? before.length() : 0;
    }

    // 获取选区结束绝对位置（无选区时=光标位置）
    // getTextBeforeCursor + getSelectedText = 选区末尾
    private int getCursorEndPos(InputConnection ic) {
        CharSequence before = ic.getTextBeforeCursor(100000, 0);
        int beforeLen = before != null ? before.length() : 0;
        CharSequence selected = ic.getSelectedText(0);
        int selLen = selected != null ? selected.length() : 0;
        return beforeLen + selLen;
    }

    // 获取全文总长度 = 选区前 + 选区内 + 选区后
    private int getFullTextLength(InputConnection ic) {
        CharSequence before = ic.getTextBeforeCursor(100000, 0);
        int beforeLen = before != null ? before.length() : 0;
        CharSequence selected = ic.getSelectedText(0);
        int selLen = selected != null ? selected.length() : 0;
        CharSequence after = ic.getTextAfterCursor(100000, 0);
        int afterLen = after != null ? after.length() : 0;
        return beforeLen + selLen + afterLen;
    }

    // 2026-07-31: PgUp/PgDn = 上/下 10 行，基于全文计算目标行并 setSelection
    private void moveCursorByLines(InputConnection ic, int lineOffset) {
        if (selMode) {
            int n = Math.abs(lineOffset);
            for (int i = 0; i < n; i++) {
                sendCursorKey(ic, lineOffset > 0 ? KeyEvent.KEYCODE_DPAD_DOWN : KeyEvent.KEYCODE_DPAD_UP);
            }
            return;
        }
        android.view.inputmethod.ExtractedTextRequest req = new android.view.inputmethod.ExtractedTextRequest();
        android.view.inputmethod.ExtractedText et = ic.getExtractedText(req, 0);
        if (et == null || et.text == null) {
            sendCursorKey(ic, lineOffset > 0 ? KeyEvent.KEYCODE_PAGE_DOWN : KeyEvent.KEYCODE_PAGE_UP);
            return;
        }
        String full = et.text.toString();
        int base = et.startOffset;
        int rel = et.selectionStart;
        if (rel < 0) rel = 0;
        if (rel > full.length()) rel = full.length();
        int line = 0;
        for (int i = 0; i < rel; i++) {
            if (full.charAt(i) == '\n') line++;
        }
        int targetLine = line + lineOffset;
        if (targetLine < 0) targetLine = 0;
        int targetIdx = 0;
        int cur = 0;
        boolean found = false;
        for (int i = 0; i <= full.length(); i++) {
            if (cur == targetLine) { targetIdx = i; found = true; break; }
            if (i < full.length() && full.charAt(i) == '\n') cur++;
        }
        if (!found) targetIdx = full.length();
        ic.setSelection(base + targetIdx, base + targetIdx);
    }

    private void sendCursorKey(InputConnection ic, int keyCode) {
        long now = android.os.SystemClock.uptimeMillis();
        if (selMode) {
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0));
        }
        int meta = selMode ? KeyEvent.META_SHIFT_ON : 0;
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta));
        ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta));
        if (selMode) {
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP,
                KeyEvent.KEYCODE_SHIFT_LEFT, 0, KeyEvent.META_SHIFT_ON));
        }
    }

    private void onCursorDelete() {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        // [删除恢复累积-2026-08-09] 每次删除都前插累积到撤销缓冲
        CharSequence sel = ic.getSelectedText(0);
        if (sel != null && sel.length() > 0) {
            lastDeleted = sel.toString() + (lastDeleted != null ? lastDeleted : "");
            ic.commitText("", 1);
        } else {
            CharSequence before = ic.getTextBeforeCursor(1, 0);
            if (before != null && before.length() > 0) {
                lastDeleted = before.toString() + (lastDeleted != null ? lastDeleted : "");
            }
            ic.sendKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL));
        }
    }

    private void updateSelButton() {
        if (selToggleBtn == null) return;
        selToggleBtn.setBackgroundColor(selMode ? COLOR_ACCENT : COLOR_KEY_BG);
        selToggleBtn.setTextColor(selMode ? 0xFFFFFFFF : COLOR_TEXT);
    }

    // ====== 文本操作 ======
    private void commitText(String text) {
        // [热词编码修正-2026-11-02] 捕获本次上屏对应的「用户实际拼音序列」：
        // 组词(三步上栏)路径下 composingPinyins 即用户逐字选定的音节，可直接用于编码；
        // 普通候选路径只有整串数字、无法逐字对应，交由 splitAndLearn 兜底。
        List<String> pys = (isComposing && composingPinyins != null && !composingPinyins.isEmpty())
                ? new ArrayList<>(composingPinyins) : null;
        commitText(text, pys);
    }

    /** [热词编码修正-2026-11-02] 带「用户实际拼音」的上屏入口，供自动学习精确编码 */
    private void commitText(String text, List<String> pinyins) {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.commitText(text, 1);
        }
        // [删除恢复累积-2026-08-09] 用户上屏新文本时清空撤销缓冲（撤销操作已在调用前清空，不会误触）
        lastDeleted = null;
        // [移除热句功能-2026-08-05 05:27:52] 已删除 lastCommitted 赋值（仅供热句匹配）
        // 2026-08-02: 统一热词学习逻辑 — 非标点文本追加到缓冲区，标点触发分词
        if (!isPunctuationOnly(text)) {
            // [全模式自动学习-2026-09-16] 意图：用户所有输入都进入热词/邻接学习缓冲，不再区分键盘模式
            // 说明：中文/数字经 splitAndLearn 入库为热词；英文因 isAllChinese 过滤，仅参与邻接学习
            if (manualInputBufferTotalLen() + text.length() > MAX_BUFFER_LEN) {
                splitAndLearn();
            }
            manualInputBuffer.add(new InputUnit(text, pinyins));
            // [性能优化-2026-11-18] 邻接学习：先在 UI 线程更新内存状态并捕获快照，
            // 所有 SQLite 写入提交到后台串行线程，消除打字时的同步写库阻塞。
            // 内存状态（lastContext/segmentFirstWord/segmentAfterFirst）仍在主线程维护，
            // 保证连续上屏的语义与异步前完全一致。
            final String prevContext = lastContext;   // 上一次上屏文本（快照）
            final String committed = text;            // 本次上屏文本
            final boolean multiChinese = text.length() >= 2 && isAllChinese(text);

            // 记录本段第一个词（用于标点触发时的短语学习）— 内存状态留主线程
            final String segFirst;
            final String segAfter;
            if (segmentFirstWord.isEmpty()) {
                segmentFirstWord = text;
                segmentAfterFirst = "";
                segFirst = null;
                segAfter = null;
            } else if (!text.equals(segmentFirstWord)) {
                // [增强邻接学习-2026-08-05] 累计段首词之后的文本，学习 段首词→后续完整短语
                segmentAfterFirst += text;
                segFirst = segmentFirstWord;
                segAfter = segmentAfterFirst.length() >= 2 ? segmentAfterFirst : null;
            } else {
                segFirst = null;
                segAfter = null;
            }

            runOnLearnThread(() -> {
                DictDBHelper db = DictDBHelper.getInstance();
                if (db == null) return;
                // 上一个词 → 本次词
                if (!prevContext.isEmpty()) db.learnAdjacency(prevContext, committed);
                // [逐字拆分学习-2026-08-05] 多字词内部逐字建立邻接关系
                if (multiChinese) {
                    if (!prevContext.isEmpty()) {
                        db.learnAdjacency(prevContext.substring(prevContext.length() - 1),
                                committed.substring(0, 1));
                    }
                    for (int i = 0; i < committed.length() - 1; i++) {
                        db.learnAdjacency(committed.substring(i, i + 1), committed.substring(i + 1, i + 2));
                    }
                }
                // 段首词 → 后续完整短语
                if (segFirst != null && segAfter != null) db.learnAdjacency(segFirst, segAfter);
            });
            // 更新上下文为本次文本（只保留末尾4字，防止过长）
            if (text.length() > 4) {
                lastContext = text.substring(text.length() - 4);
            } else {
                lastContext = text;
            }
        } else {
            // 2026-08-02: 任何模式下提交标点都触发缓冲区分词学习
            splitAndLearn();
            // 2026-08-02: N-Gram 短语学习 — 把上一段的第一个词→整段后续短语
            // 例如: "请问服务地址是哪里" → 记录 "请问→服务地址是哪里"
            if (!segmentFirstWord.isEmpty()) {
                learnAdjacencyFromScreen(ic, segmentFirstWord);
            }
            // 标点后重置：下一段重新记录第一个词
            segmentFirstWord = "";
            segmentAfterFirst = "";
            lastContext = "";
        }
        // [移除热句功能-2026-08-05 05:27:52] 已删除热句自动学习注释
    }

    /**
     * 2026-08-02: 从屏幕文本学习 N-Gram 短语邻接
     * 取标点前的完整短语，用段首词作为 context，剩余部分作为 next_phrase
     * 例如屏幕: "好的，请问服务地址是哪里？"
     *   → 取"请问服务地址是哪里"
     *   → context="请问", next_phrase="服务地址是哪里"
     */
    private void learnAdjacencyFromScreen(InputConnection ic, String firstWord) {
        if (ic == null || firstWord == null || firstWord.isEmpty()) return;
        CharSequence before = ic.getTextBeforeCursor(100, 0);
        if (before == null || before.length() < 4) return;
        String text = before.toString();

        // 跳过末尾标点
        int end = text.length();
        while (end > 0) {
            char c = text.charAt(end - 1);
            if (c == '，' || c == '。' || c == '？' || c == '！' || c == '；' || c == '：' ||
                c == ',' || c == '.' || c == '?' || c == '!' || c == ';' || c == ':' ||
                c == '\n' || c == ' ') {
                end--;
            } else {
                break;
            }
        }
        if (end < 2) return;

        // 往前找到上一个标点（分句）
        int start = end;
        for (int i = end - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '，' || c == '。' || c == '？' || c == '！' || c == '；' || c == '：' ||
                c == ',' || c == '.' || c == '?' || c == '!' || c == ';' || c == ':' ||
                c == '\n') {
                start = i + 1;
                break;
            }
        }
        String phrase = text.substring(start, end).trim();
        if (phrase.length() < 3) return; // 太短不值得学习

        // 找到 firstWord 在 phrase 中的位置
        int ctxPos = phrase.indexOf(firstWord);
        if (ctxPos >= 0 && ctxPos + firstWord.length() < phrase.length()) {
            String nextPhrase = phrase.substring(ctxPos + firstWord.length());
            if (nextPhrase.length() >= 2) {
                // [性能优化-2026-11-18] 屏幕文本已读取完毕，写库移到后台线程
                final String fw = firstWord;
                final String np = nextPhrase;
                runOnLearnThread(() -> {
                    DictDBHelper db = DictDBHelper.getInstance();
                    if (db != null) db.learnAdjacency(fw, np);
                });
            }
        }
    }

    // 2026-07-29: 判断是否纯标点/空白
    private boolean isPunctuationOnly(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4e00 && c <= 0x9fff) return false;
            if (c >= 'a' && c <= 'z') return false;
            if (c >= 'A' && c <= 'Z') return false;
            if (c >= '0' && c <= '9') return false;
        }
        return true;
    }

    private void commitSymbol(String sym) {
        String right = BRACKET_PAIRS.get(sym);
        if (right != null) {
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) {
                // 2026-07-29: 提交成对标点后用光标左移代替 getExtractedText，更可靠
                ic.commitText(sym + right, 1);
                long now = android.os.SystemClock.uptimeMillis();
                ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN,
                    KeyEvent.KEYCODE_DPAD_LEFT, 0, 0));
                ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP,
                    KeyEvent.KEYCODE_DPAD_LEFT, 0, 0));
            }
        } else {
            commitText(sym);
        }
    }

    private void onUndo() {
        // [修复-2026-12-22 12:56:05] 意图：按钮文案「重置」时（有未上屏输入）一律清空输入栏恢复待机，
        // 不执行撤消恢复；「撤消」时（待机无输入）才恢复最近删除内容。文案与行为用同一条件，语义一致。
        boolean hasInput = isComposing || pinyinDigits.length() > 0;
        if (!hasInput && lastDeleted != null) {
            onUndoCursor();
            return;
        }
        // 清空候选栏、拼音、组词状态，恢复待输入
        if (isComposing) {
            isComposing = false;
            composingPinyins = null;
            composingChars = null;
        }
        pinyinDigits.setLength(0);
        candidates.clear();
        candidatePage = 0;
        if (expandMode) {
            expandMode = false;
            if (expandPanel != null) expandPanel.setVisibility(View.GONE);
            if (currentKeyboard != null) currentKeyboard.setVisibility(View.VISIBLE);
        }
        // [修复-2026-12-22 12:56:05] 意图：重置时一并清空撤销缓冲，避免下次误恢复本次之前的删除
        lastDeleted = null;
        updateCandidates();
    }

    private void onClear() {
        if (isComposing) {
            // 在组词模式下，清空相当于退出
            isComposing = false;
            composingPinyins = null;
            composingChars = null;
            pinyinDigits.setLength(0);
            candidates.clear();
            candidatePage = 0;
            updateCandidates();
            return;
        }
        if (currentMode == MODE_PINYIN && pinyinDigits.length() > 0) {
            // 有候选时，删除一个拼音段(3个数字)
            int delCount = Math.min(3, pinyinDigits.length());
            String removed = pinyinDigits.substring(pinyinDigits.length() - delCount);
            pinyinDigits.setLength(pinyinDigits.length() - delCount);
            candidates = PinyinEngine.getCandidates(pinyinDigits.toString());
            candidatePage = 0;
            updateCandidates();
        } else {
            // 没有候选时，3倍速度删除屏幕上的字
            InputConnection ic = getCurrentInputConnection();
            if (ic != null) {
                CharSequence deleted = ic.getTextBeforeCursor(3, 0);
                if (deleted != null && deleted.length() > 0) {
                    // [删除恢复累积-2026-08-09] 前插累积到撤销缓冲
                    lastDeleted = deleted.toString() + (lastDeleted != null ? lastDeleted : "");
                    ic.deleteSurroundingText(deleted.length(), 0);
                }
            }
        }
    }

    private void onUndoCursor() {
        // 2026-08-09: 单级一次性撤消 — 恢复最近一次删除内容后清空缓冲
        if (lastDeleted == null) return;
        String text = lastDeleted;
        lastDeleted = null;
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.commitText(text, 1);
        }
    }

    // [热词拆分-2026-08-24] 缓冲区累计字符数
    private int manualInputBufferTotalLen() {
        int len = 0;
        for (InputUnit u : manualInputBuffer) {
            if (u != null && u.text != null) len += u.text.length();
        }
        return len;
    }

    // [自动热词标准-2026-09-25] 意图：无论是否查找构词，用户输入都按 FMM 切词后生成热词
    // 例：多一些人生机缘才好 → 多一些 / 人生 / 机缘 / 才好 + 相邻拼接 人生机缘
    private void splitAndLearn() {
        // [性能优化-2026-11-18] UI 线程只做缓冲快照与清理（纯内存，极快）；
        // 耗时的 FMM 分词 + 拼音编码 + 批量 upsert 全部移到后台串行线程。
        final List<InputUnit> units = new ArrayList<>(manualInputBuffer);
        manualInputBuffer.clear();
        if (units.isEmpty()) return;

        StringBuilder sentence = new StringBuilder();
        for (InputUnit u : units) {
            if (u != null && u.text != null && isAllChinese(u.text)) sentence.append(u.text);
        }
        if (sentence.length() < 2) return;
        final String sentenceStr = sentence.toString();

        runOnLearnThread(() -> splitAndLearnOnBackground(units, sentenceStr));
    }

    /** 后台串行执行：FMM 分词 + 热词入库。所有参数均为不可变快照，无共享状态竞态。 */
    private void splitAndLearnOnBackground(List<InputUnit> units, String sentenceStr) {
        DictDBHelper db = DictDBHelper.getInstance();
        if (db == null) return;

        List<String> words = new ArrayList<>();
        for (String s : db.segmentForHotWords(sentenceStr)) {
            if (s.length() >= 2 && s.length() <= MAX_COMBO_LEN && isAllChinese(s)) {
                words.add(s);
            }
        }
        if (words.isEmpty()) return;

        // [热词编码修正-2026-11-02] 关键修复：热词入库改用「用户实际输入的拼音」编码。
        // 旧代码走 PinyinEngine.toDigitSeq(w)，逐字取最高频读音，多音字(全库534个)会写错位，
        // 导致"写一次就能组词"对含多音字的词系统性失效（如 银行→yin xing、行业→xing ye）。
        List<String> charDigits = perCharDigits(units);
        int[] starts = wordStarts(sentenceStr, words);
        boolean perCharOk = charDigits != null && starts != null
                && charDigits.size() == sentenceStr.length();

        // 1) 最小词：按其在整句中覆盖的字符区间取数字串
        for (int i = 0; i < words.size(); i++) {
            String w = words.get(i);
            String d = perCharOk ? joinRange(charDigits, starts[i], w.length()) : null;
            if (d == null || d.isEmpty()) d = PinyinEngine.toDigitSeq(w); // 兜底
            if (!d.isEmpty()) db.upsertPhrase(d, w);
        }

        // 2) 相邻词组合：直接拼接各词的数字串
        for (int i = 0; i < words.size(); i++) {
            StringBuilder combo = new StringBuilder(words.get(i));
            String comboDigits = perCharOk
                    ? joinRange(charDigits, starts[i], words.get(i).length()) : null;
            for (int j = i + 1; j < words.size(); j++) {
                combo.append(words.get(j));
                if (combo.length() > MAX_COMBO_LEN) break;
                if (comboDigits != null) {
                    // 仅拼接句中连续相邻的词，避免跨段乱拼
                    if (starts[j] != starts[j - 1] + words.get(j - 1).length()) break;
                    comboDigits = comboDigits + joinRange(charDigits, starts[j], words.get(j).length());
                }
                String comboTxt = combo.toString();
                if (comboTxt.length() >= 2 && isAllChinese(comboTxt)) {
                    String d = (comboDigits != null && !comboDigits.isEmpty())
                            ? comboDigits : PinyinEngine.toDigitSeq(comboTxt); // 兜底
                    if (!d.isEmpty()) db.upsertPhrase(d, comboTxt);
                }
            }
        }
    }

    /**
     * [热词编码修正-2026-11-02] 把各上屏单位展开成「逐字数字串」列表。
     * 组词(三步上栏)路径下 composingPinyins 与 text 逐字对应，可精确编码多音字；
     * 任一单位拿不到实际拼音时返回 null，由调用方回退到最高频读音兜底。
     */
    private List<String> perCharDigits(List<InputUnit> units) {
        List<String> out = new ArrayList<>();
        for (InputUnit u : units) {
            if (u == null || u.text == null || u.text.isEmpty()) continue;
            if (!isAllChinese(u.text)) return null;
            if (u.pinyins == null || u.pinyins.size() != u.text.length()) return null;
            for (String py : u.pinyins) {
                if (py == null || py.isEmpty()) return null;
                StringBuilder sb = new StringBuilder();
                for (char c : py.toCharArray()) {
                    int d = PinyinEngine.letterToDigit(c);
                    if (d == 0) return null; // 非字母，放弃逐字映射
                    sb.append(d);
                }
                out.add(sb.toString());
            }
        }
        return out;
    }

    /** [热词编码修正-2026-11-02] 定位每个词在整句中的起始字符下标；失败返回 null */
    private int[] wordStarts(String sentence, List<String> words) {
        int[] starts = new int[words.size()];
        int cursor = 0;
        for (int i = 0; i < words.size(); i++) {
            int p = sentence.indexOf(words.get(i), cursor);
            if (p < 0) return null;
            starts[i] = p;
            cursor = p + words.get(i).length();
        }
        return starts;
    }

    /** [热词编码修正-2026-11-02] 取 [start, start+len) 区间的数字串并拼接 */
    private String joinRange(List<String> charDigits, int start, int len) {
        if (start < 0 || len <= 0 || start + len > charDigits.size()) return null;
        StringBuilder sb = new StringBuilder();
        for (int k = 0; k < len; k++) sb.append(charDigits.get(start + k));
        return sb.toString();
    }

    // 2026-07-29: 判断是否全中文
    private boolean isAllChinese(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x4e00 || c > 0x9fff) return false;
        }
        return true;
    }

    // 2026-08-05 02:20: 已移除 isChineseOrDigit / isSentenceEnding / learnSentenceAsHot — 热句不再从用户输入自动学习，改为从剪切记录手动转化

    private void doWordSearch() {
        if (pinyinDigits.length() < 2) return;
        startComposing();
    }

    // ====== 展开模式 ======
    private void toggleExpand() {
        if (pinyinDigits.length() == 0 && candidates.isEmpty() && !isComposing) {
            requestHideSelf(0);
            return;
        }
        if (isComposing && composingExpandMode) {
            composingExpandMode = false;
            if (expandPanel != null) expandPanel.setVisibility(View.GONE);
            if (currentKeyboard != null) currentKeyboard.setVisibility(View.VISIBLE);
            updateCandidates();
            return;
        }
        if (isComposing) {
            composingExpandMode = true;
            composingExpandPage = 0;
            if (expandPanel == null) {
                expandPanel = buildExpandPanel();
                FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                keyboardContainer.addView(expandPanel, flp);
            }
            currentKeyboard.setVisibility(View.GONE);
            expandPanel.setVisibility(View.VISIBLE);
            refreshComposingExpandPanel();
            return;
        }
        expandMode = !expandMode;
        if (expandMode) {
            expandPage = 0;
            if (expandPanel == null) {
                expandPanel = buildExpandPanel();
                FrameLayout.LayoutParams flp = new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
                keyboardContainer.addView(expandPanel, flp);
            }
            currentKeyboard.setVisibility(View.GONE);
            expandPanel.setVisibility(View.VISIBLE);
            refreshExpandPanel();
        } else {
            expandPanel.setVisibility(View.GONE);
            currentKeyboard.setVisibility(View.VISIBLE);
        }
    }

    private View buildExpandPanel() {
        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(COLOR_BG);
        panel.setPadding(dp(4), dp(4), dp(4), dp(4));

        // [追加模式-2026-08-09] 展开面板只保留底部▼按钮，内容向下追加，滚动回看
        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.setTag("expand_scroll");
        LinearLayout listContainer = new LinearLayout(this);
        listContainer.setOrientation(LinearLayout.VERTICAL);
        listContainer.setTag("expand_list");
        sv.addView(listContainer);

        panel.addView(sv, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        // 底部：状态 + ▼按钮 水平排列
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setPadding(0, dp(4), 0, dp(4));
        footer.setGravity(Gravity.CENTER_VERTICAL);

        // 状态指示器
        TextView statusTv = new TextView(this);
        statusTv.setTag("expand_status");
        statusTv.setTextSize(12);
        statusTv.setTextColor(COLOR_TEXT_DIM);
        statusTv.setGravity(Gravity.CENTER);
        statusTv.setPadding(dp(4), dp(2), dp(4), dp(2));
        footer.addView(statusTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView nextBtn = new TextView(this);
        nextBtn.setText("\u25BC");
        nextBtn.setTag("expand_next");
        nextBtn.setTextSize(20);
        nextBtn.setTextColor(COLOR_ACCENT);
        nextBtn.setGravity(Gravity.CENTER);
        nextBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        nextBtn.setOnClickListener(v -> onExpandPageChange(1));
        footer.addView(nextBtn, new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        panel.addView(footer);

        panel.setVisibility(View.GONE);
        return panel;
    }

    // [追加模式-2026-08-09] 展开面板只保留"下一页"追加，上一页通过滚动回看
    private void onExpandPageChange(int delta) {
        if (delta < 0) return; // 上一页不做操作，已有内容在上方滚动即可
        if (isComposing) {
            int total;
            if (inPinyinSelectionPhase()) {
                total = PinyinEngine.getNextPinyinOptions(composingDigitStr, composingCoveredLen()).size();
            } else if (composingPinyins != null && !composingPinyins.isEmpty() && composingIndex < composingPinyins.size()) {
                total = PinyinEngine.getCharCountByPinyinFuzzy(composingPinyins.get(composingIndex));
            } else {
                return;
            }
            int perPage = COMPOSING_EXPAND_LOAD;
            int maxPage = total == 0 ? 0 : (total - 1) / perPage;
            int target = composingExpandPage + 1;
            if (target > maxPage) return;
            composingExpandPage = target;
            refreshComposingExpandPanel(true);
        } else {
            // 普通候选展开模式：追加下一页
            int total = candidates.size();
            int perPage = EXPAND_LOAD;
            int maxPage = total == 0 ? 0 : (total - 1) / perPage;
            int target = expandPage + 1;
            if (target > maxPage) return;
            expandPage = target;
            refreshExpandPanel(true);
        }
    }

    private void resetExpandScroll() {
        ScrollView sv = expandPanel != null ? (ScrollView) expandPanel.findViewWithTag("expand_scroll") : null;
        if (sv != null) sv.scrollTo(0, 0);
    }

    // 2026-07-31: 更新展开面板页码/总数状态；currentPage 为 1-based
    private void updateExpandStatus(int end, int total, int perPage, int currentPage) {
        if (expandPanel == null) return;
        View status = expandPanel.findViewWithTag("expand_status");
        if (!(status instanceof TextView)) return;
        TextView tv = (TextView) status;
        int totalPages = total == 0 ? 0 : (total - 1) / perPage + 1;
        int shown = Math.min(Math.max(currentPage, 0), totalPages);
        tv.setText("第 " + shown + "/" + totalPages + " 页 (共" + total + "个)");
    }

    private void refreshExpandPanel() {
        refreshExpandPanel(false);
    }

    /**
     * [候选完整显示-2026-08-09] 按文字长度自适应字号
     * 短词保持原字号，长词逐级缩小，确保完整显示而不被省略号截断
     */
    private float fitTextSize(String text, float base) {
        int len = text == null ? 0 : text.length();
        if (len <= 2) return base;       // 单字/双字保持原字号
        if (len <= 4) return base - 3;   // 三四字略缩
        if (len <= 6) return base - 6;  // 五六字再缩
        return base - 8;                // 超长词最小字号，配合两行折行可完整显示
    }

    private void refreshExpandPanel(boolean append) {
        if (expandPanel == null) return;
        View listView = expandPanel.findViewWithTag("expand_list");
        if (!(listView instanceof LinearLayout)) return;
        LinearLayout list = (LinearLayout) listView;
        if (!append) list.removeAllViews();

        int total = candidates.size();
        int perPage = EXPAND_LOAD;
        int maxPage = total == 0 ? 0 : (total - 1) / perPage;
        if (expandPage < 0) expandPage = 0;
        if (expandPage > maxPage) expandPage = maxPage;

        int start = expandPage * perPage;
        int end = Math.min(start + perPage, total);
        // [候选完整显示-2026-08-09] 展开网格 4列→3列 + 两行折行 + 字号自适应，长词不再被省略号截断
        int cols = 3;

        for (int i = start; i < end; i += cols) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int j = 0; j < cols && i + j < end; j++) {
                int idx = i + j;
                PinyinEngine.Candidate c = candidates.get(idx);
                TextView tv = new TextView(this);
                tv.setText(c.text);
                tv.setTextSize(fitTextSize(c.text, 23));
                tv.setTextColor(COLOR_TEXT_BRIGHT);
                tv.setBackgroundColor(COLOR_CANDIDATE_BG);
                tv.setPadding(dp(4), dp(8), dp(4), dp(8));
                tv.setGravity(Gravity.CENTER);
                // [候选完整显示-2026-08-09] 允许两行折行，仅当超长时才省略号兜底
                tv.setMaxLines(2);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);

                final String text = c.text;
                tv.setOnClickListener(v -> {
                    commitText(text);
                    onCandidateSelected();
                });

                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                lp.setMargins(dp(2), 0, dp(2), dp(4));
                row.addView(tv, lp);
            }
            list.addView(row);
        }

        updateExpandStatus(end, total, EXPAND_LOAD, expandPage + 1);

        // [追加模式-2026-08-09] 追加时滚动到底部，让用户看到新内容；首次打开回到顶部
        ScrollView sv = (ScrollView) expandPanel.findViewWithTag("expand_scroll");
        if (sv != null) {
            if (append) {
                sv.post(() -> sv.fullScroll(ScrollView.FOCUS_DOWN));
            } else {
                sv.scrollTo(0, 0);
            }
        }
    }

    private void refreshComposingExpandPanel() {
        refreshComposingExpandPanel(false);
    }

    private void refreshComposingExpandPanel(boolean append) {
        if (expandPanel == null) return;
        View listView = expandPanel.findViewWithTag("expand_list");
        if (!(listView instanceof LinearLayout)) return;
        LinearLayout list = (LinearLayout) listView;
        if (!append) list.removeAllViews();

        int cols = 4;

        if (inPinyinSelectionPhase()) {
            List<String> options = PinyinEngine.getNextPinyinOptions(composingDigitStr, composingCoveredLen());
            int total = options.size();
            int perPage = COMPOSING_EXPAND_LOAD;
            int totalPages = total == 0 ? 0 : (total - 1) / perPage;
            if (composingExpandPage > totalPages) composingExpandPage = totalPages;
            int start = composingExpandPage * perPage;
            int end = Math.min(start + perPage, total);

            for (int i = start; i < end; i += cols) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int j = 0; j < cols && i + j < end; j++) {
                    int idx = i + j;
                    final String syl = options.get(idx);
                    TextView tv = new TextView(this);
                    tv.setText(syl);
                    // [字号统一23-2026-08-09] 组词翻页拼音字号统一23
                    tv.setTextSize(23);
                    tv.setTextColor(COLOR_TEXT_BRIGHT);
                    tv.setBackgroundColor(COLOR_CANDIDATE_BG);
                    tv.setPadding(dp(4), dp(8), dp(4), dp(8));
                    tv.setGravity(Gravity.CENTER);
                    tv.setSingleLine(true);
                    tv.setOnClickListener(v -> {
                        composingPinyins.add(syl);
                        composingIndex = 0;
                        if (inPinyinSelectionPhase()) {
                            composingExpandPage = 0;
                            refreshComposingExpandPanel();
                        } else {
                            composingExpandMode = false;
                            expandPanel.setVisibility(View.GONE);
                            currentKeyboard.setVisibility(View.VISIBLE);
                            showComposingPhase();
                        }
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                    lp.setMargins(dp(2), 0, dp(2), dp(4));
                    row.addView(tv, lp);
                }
                list.addView(row);
            }

            updateExpandStatus(end, total, COMPOSING_EXPAND_LOAD, composingExpandPage + 1);
            scrollExpandAfterAppend(append);
            return;
        }

        if (composingPinyins != null && !composingPinyins.isEmpty() && composingIndex < composingPinyins.size()) {
            String curPinyin = composingPinyins.get(composingIndex);
            int total = PinyinEngine.getCharCountByPinyinFuzzy(curPinyin);
            int perPage = COMPOSING_EXPAND_LOAD;
            int totalPages = total == 0 ? 0 : (total - 1) / perPage;
            if (composingExpandPage > totalPages) composingExpandPage = totalPages;
            int startIdx = composingExpandPage * perPage;
            List<DictDBHelper.CharEntry> chars = PinyinEngine.getCharsByPinyinFuzzy(curPinyin, composingExpandPage, perPage);
            int endIdx = Math.min(startIdx + perPage, total);

            for (int i = 0; i < chars.size(); i += cols) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int j = 0; j < cols && i + j < chars.size(); j++) {
                    final char ch = chars.get(i + j).character;
                    TextView tv = new TextView(this);
                    tv.setText(String.valueOf(ch));
                    // [字号统一23-2026-08-09] 组词翻页选字字号统一23
                    tv.setTextSize(23);
                    tv.setTextColor(COLOR_TEXT_BRIGHT);
                    tv.setBackgroundColor(COLOR_CANDIDATE_BG);
                    tv.setPadding(dp(4), dp(8), dp(4), dp(8));
                    tv.setGravity(Gravity.CENTER);
                    tv.setSingleLine(true);
                    tv.setOnClickListener(v -> {
                        composingChars.append(ch);
                        composingIndex++;
                        composingCharPage = 0;
                        if (composingIndex >= composingPinyins.size()) {
                            String finalText = composingChars.toString();
                            commitText(finalText);
                            PinyinEngine.addLearnedPhrase(composingDigitStr, finalText);
                            isComposing = false;
                            composingExpandMode = false;
                            expandPanel.setVisibility(View.GONE);
                            currentKeyboard.setVisibility(View.VISIBLE);
                            pinyinDigits.setLength(0);
                            candidates.clear();
                            candidatePage = 0;
                            updateCandidates();
                        } else {
                            composingExpandPage = 0;
                            refreshComposingExpandPanel();
                        }
                    });
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
                    lp.setMargins(dp(2), 0, dp(2), dp(4));
                    row.addView(tv, lp);
                }
                list.addView(row);
            }

            updateExpandStatus(endIdx, total, COMPOSING_EXPAND_LOAD, composingExpandPage + 1);
            scrollExpandAfterAppend(append);
        }
    }

    // [追加模式-2026-08-09] 追加时滚动到底部，首次打开回到顶部
    private void scrollExpandAfterAppend(boolean append) {
        ScrollView sv = expandPanel != null ? (ScrollView) expandPanel.findViewWithTag("expand_scroll") : null;
        if (sv != null) {
            if (append) {
                sv.post(() -> sv.fullScroll(ScrollView.FOCUS_DOWN));
            } else {
                sv.scrollTo(0, 0);
            }
        }
    }

    // ====== [修复-2026-12-22 11:55:00] 九宫左列双态：拼音组合滚动翻页 ======

    /** 意图：符号列 / 组合列互斥切换；有拼音且组合非空显示组合，其余显示符号 */
    private void updateLeftColumnCombos() {
        if (punctColumn == null || comboColumn == null) return;
        // [修复-2026-12-22 12:37:37] 意图：按用户确认恢复互斥切换——
        // 有输入且组合非空 → 显示组合列、隐藏符号列；无输入/组词中/非九宫/组合为空 → 显示符号列。
        boolean showCombo = currentMode == MODE_PINYIN && !isComposing && pinyinDigits.length() > 0;
        if (showCombo) {
            currentCombos = PinyinEngine.getRankedPinyinCombos(pinyinDigits.toString(), COMBO_MAX);
            if (currentCombos.isEmpty()) showCombo = false;
        }
        punctColumn.setVisibility(showCombo ? View.GONE : View.VISIBLE);
        comboColumn.setVisibility(showCombo ? View.VISIBLE : View.GONE);
        if (!showCombo) return;
        renderComboList();
    }

    /** 意图：全量渲染组合条目（不限制5条），点击后按该组合重排候选 */
    private void renderComboList() {
        if (comboList == null) return;
        comboList.removeAllViews();
        for (int i = 0; i < currentCombos.size(); i++) {
            final List<String> combo = currentCombos.get(i);
            TextView tv = new TextView(this);
            tv.setText(String.join("'", combo));
            tv.setTextSize(13);
            tv.setTextColor(COLOR_TEXT_BRIGHT);
            tv.setBackgroundColor(COLOR_KEY_BG);
            tv.setGravity(Gravity.CENTER);
            tv.setPadding(dp(2), dp(2), dp(2), dp(2));
            tv.setOnClickListener(v -> onComboSelected(combo));
            comboList.addView(tv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(COMBO_ITEM_HEIGHT_DP)));
        }
        comboPage = 0;
        comboScroll.scrollTo(0, 0);
        updateComboPageInfo();
    }

    /** 意图：显示当前页/总页数，页码从1开始 */
    private void updateComboPageInfo() {
        if (comboPageInfo == null) return;
        int pages = Math.max(1, (currentCombos.size() + COMBO_PAGE_SIZE - 1) / COMBO_PAGE_SIZE);
        if (comboPage >= pages) comboPage = pages - 1;
        if (comboPage < 0) comboPage = 0;
        comboPageInfo.setText((comboPage + 1) + "/" + pages);
    }

    /** 意图：按页滚动，前后双向翻页，不重新查询数据 */
    private void scrollComboPage(int delta) {
        if (comboScroll == null) return;
        int pages = Math.max(1, (currentCombos.size() + COMBO_PAGE_SIZE - 1) / COMBO_PAGE_SIZE);
        comboPage = Math.max(0, Math.min(comboPage + delta, pages - 1));
        comboScroll.smoothScrollTo(0, comboPage * COMBO_PAGE_SIZE * dp(COMBO_ITEM_HEIGHT_DP));
        updateComboPageInfo();
    }

    /** 意图：点组合后回显该拼音，并把读音匹配的词提到候选最前 */
    private void onComboSelected(List<String> combo) {
        if (combo == null || combo.isEmpty()) return;
        pinyinText.setText(String.join("'", combo));
        candidates = PinyinEngine.getCandidatesForCombo(pinyinDigits.toString(), combo);
        candidatePage = 0;
        showCandidatePage();
    }

    // ====== 候选区更新 ======
    private void updateCandidates() {
        // [修复-2026-12-22 11:55:00] 意图：候选/编码变化时统一驱动左列双态显隐
        updateLeftColumnCombos();
        // [修复-2026-12-22 12:49:26] 意图：拼音九宫撤消键文案——有未上屏编码时显示「重置」，无输入时显示「撤消」
        if (pinyinUndoBtn != null) {
            pinyinUndoBtn.setLabel(currentMode == MODE_PINYIN && pinyinDigits.length() > 0 ? "重置" : "撤消", null);
        }
        if (isComposing) {
            showComposingPhase();
            return;
        }
        StringBuilder pyDisplay = new StringBuilder();
        if (pinyinDigits.length() > 0) {
            List<String> display = PinyinEngine.getPinyinDisplay(pinyinDigits.toString());
            if (!display.isEmpty()) {
                pyDisplay.append(String.join("'", display));
            } else {
                List<String> prefixes = PinyinEngine.getPrefixPinyin(pinyinDigits.toString());
                if (!prefixes.isEmpty()) {
                    pyDisplay.append(prefixes.get(0));
                } else {
                    pyDisplay.append(pinyinDigits.toString());
                }
            }
        }
        pinyinText.setText(pyDisplay.toString());

        candidatePage = 0;
        if (expandMode) {
            expandMode = false;
            if (expandPanel != null) expandPanel.setVisibility(View.GONE);
            if (currentKeyboard != null) currentKeyboard.setVisibility(View.VISIBLE);
        }
        showCandidatePage();
    }

    /** [性能优化-2026-11-18] 回收候选栏所有 TextView 到复用池（不清监听/文本，取用时统一重置） */
    private void recycleCandidateViews() {
        for (int i = 0; i < candidateList.getChildCount(); i++) {
            View child = candidateList.getChildAt(i);
            if (child instanceof TextView) candidateViewPool.add((TextView) child);
        }
        candidateList.removeAllViews();
    }

    /** [性能优化-2026-11-18] 从池取一个 TextView，池空才新建 */
    private TextView obtainCandidateView() {
        if (candidateViewPool.isEmpty()) return new TextView(this);
        TextView tv = candidateViewPool.remove(candidateViewPool.size() - 1);
        // 重置上一次的状态，避免串味
        tv.setOnClickListener(null);
        tv.setEllipsize(null);
        tv.setMaxLines(Integer.MAX_VALUE);
        return tv;
    }

    private void showCandidatePage() {
        recycleCandidateViews();
        int total = candidates.size();
        int totalPages = total == 0 ? 0 : (total - 1) / PAGE_SIZE;
        if (candidatePage > totalPages) candidatePage = totalPages;
        if (candidatePage < 0) candidatePage = 0;

        int start = candidatePage * PAGE_SIZE;
        int end = Math.min(start + PAGE_SIZE, total);

        if (totalPages > 0) {
            TextView pageInfo = obtainCandidateView();
            pageInfo.setText((candidatePage + 1) + "/" + (totalPages + 1));
            pageInfo.setTextSize(11);
            pageInfo.setTextColor(COLOR_TEXT_DIM);
            pageInfo.setBackgroundColor(0);
            pageInfo.setPadding(dp(4), dp(6), dp(6), dp(6));
            pageInfo.setGravity(Gravity.CENTER);
            candidateList.addView(pageInfo);
        }

        for (int i = start; i < end; i++) {
            PinyinEngine.Candidate c = candidates.get(i);
            TextView tv = obtainCandidateView();
            String label = c.text;
            tv.setText(label);
            // [候选完整显示-2026-08-09] 字号按词长自适应，长词缩小以完整显示
            tv.setTextSize(fitTextSize(label, 23));
            tv.setTextColor(COLOR_TEXT_BRIGHT);
            tv.setBackgroundColor(COLOR_CANDIDATE_BG);
            tv.setPadding(dp(8), dp(6), dp(8), dp(6));
            tv.setGravity(Gravity.CENTER);
            // [候选显示不全-2026-08-09] 长词折行显示，避免横向溢出截断
            tv.setMaxLines(2);
            tv.setEllipsize(android.text.TextUtils.TruncateAt.END);

            final String text = c.text;
            tv.setOnClickListener(v -> {
                commitText(text);
                onCandidateSelected();
            });

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(8), 0);
            candidateList.addView(tv, lp);
        }

        // 组词入口
        if (pinyinDigits.length() > 2 && !hasKnownPhrase()) {
            TextView composeBtn = obtainCandidateView();
            composeBtn.setText("+组词");
            composeBtn.setTextSize(14);
            composeBtn.setTextColor(COLOR_ACCENT);
            composeBtn.setBackgroundColor(COLOR_CANDIDATE_BG);
            composeBtn.setPadding(dp(8), dp(6), dp(8), dp(6));
            composeBtn.setGravity(Gravity.CENTER);
            composeBtn.setOnClickListener(v -> startComposing());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(4), 0);
            candidateList.addView(composeBtn, lp);
        }
    }

    // ====== 三步上栏 ======

    private boolean hasKnownPhrase() {
        for (PinyinEngine.Candidate c : candidates) {
            if ("known".equals(c.type)) return true;
        }
        return false;
    }

    private void onCandidateSelected() {
        // [移除热句功能-2026-08-05 05:27:52] 已删除热句渐进式补全匹配逻辑，仅保留候选清空 + 邻接联想

        pinyinDigits.setLength(0);
        candidates.clear();
        candidatePage = 0;
        isComposing = false;
        composingDigitStr = null;
        composingPinyins = null;
        composingChars = null;
        composingIndex = 0;
        composingCharPage = 0;
        lastComposingIndex = 0;

        // 2026-08-02: 没有热句联想时，显示邻接高频词组联想
        if (candidates.isEmpty()) {
            tryShowAssociated();
        }

        updateCandidates();
    }

    // [移除热句功能-2026-08-05 05:27:52] 已删除 tryTriggerHotSentence 方法

    // [移除热句功能-2026-08-05 05:27:52] 已删除 clearHotSentenceState 方法

    /**
     * 2026-08-02: N-Gram 邻接联想 — 读取上文，查询高频跟随词组，追加到候选栏
     * 用 InputConnection 取光标前文本作为上下文，支持多级回溯
     */
    private void tryShowAssociated() {
        // 用 lastContext 作为查询key（commitText 时已维护）
        if (lastContext == null || lastContext.isEmpty()) return;
        if (isPunctuationOnly(lastContext)) return;

        DictDBHelper db = DictDBHelper.getInstance();
        if (db == null) return;

        List<DictDBHelper.PhraseEntry> associated = db.queryAdjacency(lastContext, 6);
        for (DictDBHelper.PhraseEntry pe : associated) {
            candidates.add(new PinyinEngine.Candidate(pe.text, "", "assoc", pe.frequency));
        }
    }

    // 2026-08-09: 已选音节覆盖的数字长度总和
    private int composingCoveredLen() {
        int len = 0;
        if (composingPinyins != null) {
            for (String syl : composingPinyins) {
                len += PinyinEngine.pinyinDigitLength(syl);
            }
        }
        return len;
    }

    // 2026-08-09: 是否仍处于拼音选择阶段（已选音节尚未覆盖全部数字）
    private boolean inPinyinSelectionPhase() {
        return isComposing
            && composingDigitStr != null
            && !composingDigitStr.isEmpty()
            && composingPinyins != null
            && composingCoveredLen() < composingDigitStr.length();
    }

    private void startComposing() {
        composingDigitStr = pinyinDigits.toString();
        if (composingDigitStr.isEmpty()) return;
        isComposing = true;
        composingPinyins = new ArrayList<>();
        composingChars = new StringBuilder();
        composingIndex = 0;
        composingCharPage = 0;
        lastComposingIndex = 0;
        showComposingPhase();
    }

    private void showComposingPhase() {
        if (inPinyinSelectionPhase()) {
            showPinyinSelectionPhase();
            return;
        }
        if (composingPinyins != null && !composingPinyins.isEmpty()) {
            if (composingIndex != lastComposingIndex) {
                composingCharPage = 0;
                lastComposingIndex = composingIndex;
            }
            showCharSelectionPhase();
        }
    }

    private void showPinyinSelectionPhase() {
        int covered = composingCoveredLen();
        List<String> options = PinyinEngine.getNextPinyinOptions(composingDigitStr, covered);
        if (options.isEmpty()) {
            candidateList.removeAllViews();
            pinyinText.setText("");
            return;
        }

        StringBuilder progress = new StringBuilder("拼音");
        for (int i = 0; i < composingPinyins.size(); i++) {
            progress.append(" ").append(composingPinyins.get(i));
        }
        progress.append(" ▸ 待选").append(composingDigitStr.length() - covered).append("位");
        pinyinText.setText(progress.toString());

        candidateList.removeAllViews();
        // [拼音组合候选60-2026-08-24] 拼音选择候选栏每页直接展示60条
        int showCount = Math.min(options.size(), PINYIN_SELECT_PAGE_SIZE);
        for (int i = 0; i < showCount; i++) {
            final String syl = options.get(i);
            TextView tv = new TextView(this);
            tv.setText(syl);
            // [字号统一23-2026-08-09] 查找拼音选择字号统一23
            tv.setTextSize(23);
            tv.setTextColor(COLOR_TEXT_BRIGHT);
            tv.setBackgroundColor(COLOR_CANDIDATE_BG);
            tv.setPadding(dp(8), dp(6), dp(8), dp(6));
            tv.setGravity(Gravity.CENTER);
            // [候选显示不全-2026-08-09] 长文本折行显示
            tv.setMaxLines(2);
            tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tv.setOnClickListener(v -> selectPinyinSyllable(syl));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(4), 0);
            candidateList.addView(tv, lp);
        }
        // [下箭头去重-2026-08-17] 候选栏右侧已有固定翻页按钮，此处不再追加第二个下箭头
    }

    private void selectPinyinSyllable(String syllable) {
        composingPinyins.add(syllable);
        composingIndex = 0;
        showComposingPhase();
    }

    private void showCharSelectionPhase() {
        String curPinyin = composingPinyins.get(composingIndex);

        // 进度显示
        StringBuilder progress = new StringBuilder();
        if (composingChars.length() > 0) progress.append(composingChars);
        for (int i = composingIndex; i < composingPinyins.size(); i++) {
            progress.append("_");
        }
        pinyinText.setText(curPinyin + "  " + progress);

        candidateList.removeAllViews();
        int pageSize = COMPOSING_PAGE_SIZE;
        List<DictDBHelper.CharEntry> chars = PinyinEngine.getCharsByPinyinFuzzy(curPinyin, composingCharPage, pageSize);
        int total = PinyinEngine.getCharCountByPinyinFuzzy(curPinyin);
        int totalPages = total == 0 ? 0 : (total - 1) / pageSize;

        if (totalPages > 0) {
            candidateList.addView(makeInfoText("字:" + (composingCharPage + 1) + "/" + (totalPages + 1)));
        }

        for (int i = 0; i < chars.size(); i++) {
            final char ch = chars.get(i).character;
            TextView tv = new TextView(this);
            tv.setText(String.valueOf(ch));
            // [字号统一23-2026-08-09] 查找选字字号统一23
            tv.setTextSize(23);
            tv.setTextColor(COLOR_TEXT_BRIGHT);
            tv.setBackgroundColor(COLOR_CANDIDATE_BG);
            tv.setPadding(dp(8), dp(6), dp(8), dp(6));
            tv.setGravity(Gravity.CENTER);
            tv.setOnClickListener(v -> selectComposingChar(String.valueOf(ch)));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(4), 0);
            candidateList.addView(tv, lp);
        }

        // 超过一页时展开按钮已由候选栏右侧固定翻页按钮承担，不再动态追加
    }

    private void selectComposingChar(String ch) {
        composingChars.append(ch);
        composingIndex++;
        composingCharPage = 0;

        if (composingIndex >= composingPinyins.size()) {
            String finalText = composingChars.toString();
            commitText(finalText);
            // [性能优化-2026-11-18] 组词入库写库移到后台线程
            final String cd = composingDigitStr;
            runOnLearnThread(() -> PinyinEngine.addLearnedPhrase(cd, finalText));
            isComposing = false;
            pinyinDigits.setLength(0);
            candidates.clear();
            candidatePage = 0;
            updateCandidates();
        } else {
            showComposingPhase();
        }
    }

    private TextView makeInfoText(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(11);
        tv.setTextColor(COLOR_TEXT_DIM);
        tv.setPadding(dp(4), dp(6), dp(6), dp(6));
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private void nextCandidatePage() {
        if (isComposing) {
            if (inPinyinSelectionPhase()) {
                return;
            }
            if (composingPinyins != null && !composingPinyins.isEmpty()) {
                String curPinyin = composingPinyins.get(composingIndex);
                int total = PinyinEngine.getCharCountByPinyinFuzzy(curPinyin);
                int totalPages = total == 0 ? 0 : (total - 1) / COMPOSING_PAGE_SIZE;
                if (composingCharPage < totalPages) {
                    composingCharPage++;
                    showComposingPhase();
                }
            }
            return;
        }
        int totalPages = candidates.isEmpty() ? 0 : (candidates.size() - 1) / PAGE_SIZE;
        if (candidatePage < totalPages) {
            candidatePage++;
            showCandidatePage();
        }
    }

    private void prevCandidatePage() {
        if (isComposing) {
            if (inPinyinSelectionPhase()) {
                return;
            }
            if (composingPinyins != null && !composingPinyins.isEmpty()) {
                if (composingCharPage > 0) {
                    composingCharPage--;
                    showComposingPhase();
                }
            }
            return;
        }
        if (candidatePage > 0) {
            candidatePage--;
            showCandidatePage();
        }
    }

    // ====== 剪切板和收藏夹 ======
    private void addToClipboard() {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            CharSequence sel = ic.getSelectedText(0);
            String text = sel != null ? sel.toString() : "";
            if (TextUtils.isEmpty(text)) {
                text = ic.getTextBeforeCursor(100, 0).toString();
            }
            if (!TextUtils.isEmpty(text)) {
                clipDb.addClip(text);
                refreshClipboardList();
            }
        }
    }

    private void addToFavorites() {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            String text = ic.getTextBeforeCursor(1000, 0).toString().trim();
            if (!TextUtils.isEmpty(text)) {
                clipDb.addFavorite(text);
                refreshFavoritesList();
            }
        }
    }

    // 2026-07-28 T016+T018: 确认弹窗+每条目独立操作按钮
    // 2026-08-09: 首屏加载（清空后渲染第1页5条）
    // [性能优化-2026-08-09] DB 查询移至后台线程，避免滚动卡顿
    private void refreshClipboardList() {
        clipPage = 0;
        final View listView = keyboardContainer.findViewWithTag("clip_list");
        if (!(listView instanceof LinearLayout)) return;
        final LinearLayout list = (LinearLayout) listView;
        list.removeAllViews();

        final int screenW = getResources().getDisplayMetrics().widthPixels;
        final float density = getResources().getDisplayMetrics().density;

        new Thread(() -> {
            final List<ClipDBHelper.ClipEntry> items = clipDb.getClipsPaged(0, LIST_PAGE_SIZE);
            mainHandler.post(() -> {
                if (items.isEmpty()) {
                    TextView empty = new TextView(this);
                    empty.setText("剪切板为空");
                    empty.setTextColor(COLOR_TEXT_DIM);
                    empty.setPadding(dp(16), dp(16), dp(16), dp(16));
                    list.addView(empty);
                } else {
                    for (ClipDBHelper.ClipEntry item : items) {
                        addClipRow(list, item, screenW, density);
                    }
                }
            });
        }).start();
    }

    // 2026-08-09: 滚动到底追加下一页
    // [性能优化-2026-08-09] DB 查询移至后台线程，避免滚动卡顿
    private void appendClipboardPage() {
        if (clipLoading) return;
        clipLoading = true;
        final int page = clipPage;
        final int screenW = getResources().getDisplayMetrics().widthPixels;
        final float density = getResources().getDisplayMetrics().density;

        new Thread(() -> {
            final List<ClipDBHelper.ClipEntry> items = clipDb.getClipsPaged(page, LIST_PAGE_SIZE);
            mainHandler.post(() -> {
                try {
                    if (items.isEmpty()) {
                        clipPage--;
                        return;
                    }
                    View listView = keyboardContainer.findViewWithTag("clip_list");
                    if (listView instanceof LinearLayout) {
                        LinearLayout list = (LinearLayout) listView;
                        for (ClipDBHelper.ClipEntry item : items) {
                            addClipRow(list, item, screenW, density);
                        }
                    }
                } finally {
                    clipLoading = false;
                }
            });
        }).start();
    }

    private void addClipRow(LinearLayout list, final ClipDBHelper.ClipEntry item, int screenW, float density) {
        HorizontalScrollView rowWrapper = new HorizontalScrollView(this);
        rowWrapper.setHorizontalScrollBarEnabled(false);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, 0, 0, dp(2));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setMinimumWidth(screenW);

        TextView tv = new TextView(this);
        tv.setText(item.text);
        tv.setTextSize(14);
        tv.setTextColor(COLOR_TEXT);
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        tv.setMaxLines(5);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setBackground(new DashedBorderDrawable(COLOR_DIVIDER, density));
        tv.setOnClickListener(v -> commitText(item.text));
        row.addView(tv, new LinearLayout.LayoutParams(
            screenW - dp(8), ViewGroup.LayoutParams.WRAP_CONTENT));

        View spacer1 = new View(this);
        spacer1.setLayoutParams(new LinearLayout.LayoutParams(dp(16), ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(spacer1);

        TextView favBtn = makeActionBtn(this, "收藏", COLOR_ACCENT);
        favBtn.setOnClickListener(v -> {
            clipDb.addFavorite(item.text);
            clipDb.deleteClip(item.id);
            refreshClipboardList();
        });
        row.addView(favBtn);

        View spacer2 = new View(this);
        spacer2.setLayoutParams(new LinearLayout.LayoutParams(dp(12), ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(spacer2);

        TextView delBtn = makeActionBtn(this, "删除", 0xFFE53E3E);
        delBtn.setOnClickListener(v -> {
            // 2026-08-05 02:40: 删除确认改用候选栏提示+确认，避免 IME 中 Dialog 无 token 闪退
            showCandidateConfirm("确认删除此剪切记录？", () -> {
                clipDb.deleteClip(item.id);
                refreshClipboardList();
            });
        });
        row.addView(delBtn);

        View tailSpacer = new View(this);
        tailSpacer.setLayoutParams(new LinearLayout.LayoutParams(dp(100), ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(tailSpacer);

        rowWrapper.addView(row, new HorizontalScrollView.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        list.addView(rowWrapper, rowLp);
    }

    // 2026-08-09: 首屏加载（清空后渲染第1页5条）
    // [性能优化-2026-08-09] DB 查询移至后台线程，避免滚动卡顿
    private void refreshFavoritesList() {
        favPage = 0;
        final View listView = keyboardContainer.findViewWithTag("fav_list");
        if (!(listView instanceof LinearLayout)) return;
        final LinearLayout list = (LinearLayout) listView;
        list.removeAllViews();

        final int screenW = getResources().getDisplayMetrics().widthPixels;
        final float density = getResources().getDisplayMetrics().density;

        new Thread(() -> {
            final List<ClipDBHelper.FavEntry> items = clipDb.getFavoritesPaged(0, LIST_PAGE_SIZE);
            mainHandler.post(() -> {
                if (items.isEmpty()) {
                    TextView empty = new TextView(this);
                    empty.setText("收藏夹为空");
                    empty.setTextColor(COLOR_TEXT_DIM);
                    empty.setPadding(dp(16), dp(16), dp(16), dp(16));
                    list.addView(empty);
                } else {
                    for (ClipDBHelper.FavEntry item : items) {
                        addFavRow(list, item, screenW, density);
                    }
                }
            });
        }).start();
    }

    // 2026-08-09: 滚动到底追加下一页
    // [性能优化-2026-08-09] DB 查询移至后台线程，避免滚动卡顿
    private void appendFavoritesPage() {
        if (favLoading) return;
        favLoading = true;
        final int page = favPage;
        final int screenW = getResources().getDisplayMetrics().widthPixels;
        final float density = getResources().getDisplayMetrics().density;

        new Thread(() -> {
            final List<ClipDBHelper.FavEntry> items = clipDb.getFavoritesPaged(page, LIST_PAGE_SIZE);
            mainHandler.post(() -> {
                try {
                    if (items.isEmpty()) {
                        favPage--;
                        return;
                    }
                    View listView = keyboardContainer.findViewWithTag("fav_list");
                    if (listView instanceof LinearLayout) {
                        LinearLayout list = (LinearLayout) listView;
                        for (ClipDBHelper.FavEntry item : items) {
                            addFavRow(list, item, screenW, density);
                        }
                    }
                } finally {
                    favLoading = false;
                }
            });
        }).start();
    }

    private void addFavRow(LinearLayout list, final ClipDBHelper.FavEntry item, int screenW, float density) {
        HorizontalScrollView rowWrapper = new HorizontalScrollView(this);
        rowWrapper.setHorizontalScrollBarEnabled(false);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, 0, 0, dp(2));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setMinimumWidth(screenW);

        TextView tv = new TextView(this);
        tv.setText(item.text);
        tv.setTextSize(14);
        tv.setTextColor(COLOR_TEXT);
        tv.setPadding(dp(12), dp(10), dp(12), dp(10));
        tv.setMaxLines(5);
        tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        tv.setBackground(new DashedBorderDrawable(COLOR_DIVIDER, density));
        tv.setOnClickListener(v -> commitText(item.text));
        row.addView(tv, new LinearLayout.LayoutParams(
            screenW - dp(8), ViewGroup.LayoutParams.WRAP_CONTENT));

        View spacer1 = new View(this);
        spacer1.setLayoutParams(new LinearLayout.LayoutParams(dp(16), ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(spacer1);

        TextView pinBtn = makeActionBtn(this, item.pinned ? "取消置顶" : "置顶", COLOR_ACCENT);
        pinBtn.setOnClickListener(v -> {
            clipDb.togglePinFavorite(item.id);
            refreshFavoritesList();
        });
        row.addView(pinBtn);

        View spacer2 = new View(this);
        spacer2.setLayoutParams(new LinearLayout.LayoutParams(dp(12), ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(spacer2);

        TextView delBtn = makeActionBtn(this, "删除", 0xFFE53E3E);
        delBtn.setOnClickListener(v -> {
            // 2026-08-05 02:40: 删除确认改用候选栏提示+确认，避免 IME 中 Dialog 无 token 闪退
            showCandidateConfirm("确认删除此收藏？", () -> {
                clipDb.deleteFavorite(item.id);
                refreshFavoritesList();
            });
        });
        row.addView(delBtn);

        View tailSpacer = new View(this);
        tailSpacer.setLayoutParams(new LinearLayout.LayoutParams(dp(100), ViewGroup.LayoutParams.MATCH_PARENT));
        row.addView(tailSpacer);

        rowWrapper.addView(row, new HorizontalScrollView.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        list.addView(rowWrapper, rowLp);
    }
        
    

    // 2026-07-28 T018: 构建条目内操作按钮
    private TextView makeActionBtn(Context ctx, String text, int color) {
        TextView btn = new TextView(ctx);
        btn.setText(text);
        btn.setTextSize(12);
        btn.setTextColor(color);
        btn.setPadding(dp(6), dp(10), dp(6), dp(10));
        btn.setGravity(Gravity.CENTER);
        return btn;
    }

    // ====== 2026-08-05 02:40: IME 内确认改用候选栏 ======
    // InputMethodService 是 Service 上下文，Dialog.show() 无 Activity token 会抛 BadTokenException 闪退；
    // 独立 WindowManager 面板又依赖窗口 token、遮挡键盘，改用候选栏提示+确认最可靠
    private boolean confirmMode = false;
    private Runnable pendingConfirm;

    private void showCandidateConfirm(String message, Runnable onConfirm) {
        cancelCandidateConfirm();
        confirmMode = true;
        pendingConfirm = onConfirm;
        pinyinText.setText(message);
        pinyinText.setTextColor(COLOR_TEXT);
        candidateList.removeAllViews();

        TextView okBtn = makeCandidateConfirmBtn("确认", 0xFFFF3B30);
        okBtn.setOnClickListener(v -> {
            Runnable action = pendingConfirm;
            cancelCandidateConfirm();
            if (action != null) action.run();
        });
        candidateList.addView(okBtn, candidateConfirmBtnLp());

        TextView cancelBtn = makeCandidateConfirmBtn("取消", COLOR_TEXT_DIM);
        cancelBtn.setOnClickListener(v -> cancelCandidateConfirm());
        candidateList.addView(cancelBtn, candidateConfirmBtnLp());
    }

    private TextView makeCandidateConfirmBtn(String text, int color) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTextColor(color);
        tv.setBackgroundColor(COLOR_CANDIDATE_BG);
        tv.setPadding(dp(16), dp(6), dp(16), dp(6));
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private LinearLayout.LayoutParams candidateConfirmBtnLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(8), 0);
        return lp;
    }

    private void cancelCandidateConfirm() {
        if (!confirmMode && pendingConfirm == null) return;
        confirmMode = false;
        pendingConfirm = null;
        updateCandidates();
    }

    // ====== 辅助方法 ======
    private LinearLayout.LayoutParams keyLp(float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(56), weight);
        lp.setMargins(dp(1), dp(1), dp(1), dp(1));
        return lp;
    }

    private int dp(int dp) {
        return (int) (dp * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ====== 自定义按键 View ======
    // 2026-07-28 T019: 列表条目虚线边框
    static class DashedBorderDrawable extends android.graphics.drawable.Drawable {
        private Paint paint;
        private float density;

        DashedBorderDrawable(int color, float density) {
            this.density = density;
            paint = new Paint(Paint.ANTI_ALIAS_FLAG);
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(density * 1.5f);
            paint.setPathEffect(new android.graphics.DashPathEffect(
                new float[]{density * 4, density * 3}, 0));
        }

        @Override
        public void draw(Canvas canvas) {
            paint.setStrokeWidth(density * 1.5f);
            canvas.drawRect(
                density * 1, density * 1,
                getBounds().width() - density * 1,
                getBounds().height() - density * 1,
                paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { paint.setColorFilter(cf); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    // 2026-07-28 T010: 支持自定义字号
    static class KeyButton extends android.view.View {
        private Paint bgPaint;
        private Paint textPaint;
        private Paint subPaint;
        private String mainLabel;
        private String subLabel;
        private int bgColor;
        private RectF rect;
        private boolean swapColors = false;
        private float mainTextSizeSp = 0;
        private float subTextSizeSp = 0;

        KeyButton(Context ctx) {
            super(ctx);
            bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            textPaint.setColor(COLOR_TEXT_BRIGHT);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setFakeBoldText(true);
            subPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            subPaint.setColor(COLOR_TEXT_DIM);
            subPaint.setTextAlign(Paint.Align.CENTER);
            rect = new RectF();
            setClickable(true);
        }

        public void setLabel(String main, String sub) {
            mainLabel = main;
            subLabel = sub;
            invalidate();
        }

        String getMainLabel() { return mainLabel; }

        // 2026-07-28 T010: 自定义主/副文字字号 (0 表示使用默认值)
        public void setTextSizes(float mainSp, float subSp) {
            mainTextSizeSp = mainSp;
            subTextSizeSp = subSp;
            invalidate();
        }

        public void setSwapColors(boolean swap) {
            swapColors = swap;
            invalidate();
        }

        public void setBackgroundColor(int color) {
            bgColor = color;
            invalidate();
        }

        public void setTextColor(int color) {
            textPaint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth();
            float h = getHeight();
            rect.set(0, 0, w, h);

            // 背景
            if (isPressed()) {
                bgPaint.setColor(COLOR_ACCENT);
                bgPaint.setAlpha(200);
            } else {
                bgPaint.setColor(bgColor);
            }
            canvas.drawRoundRect(rect, dp2(8), dp2(8), bgPaint);

            // 主文字
            if (mainLabel != null) {
                // 2026-07-28 T010: 支持自定义字号，0=使用默认
                float mainSize = mainTextSizeSp > 0
                    ? dp2(mainTextSizeSp)
                    : (mainLabel.length() > 3 ? dp2(14) : dp2(16));

                textPaint.setTextSize(mainSize);
                if (swapColors) {
                    textPaint.setColor(COLOR_TEXT_DIM);
                } else {
                    textPaint.setColor(COLOR_TEXT_BRIGHT);
                }
                float y = h / 2 + (subLabel != null ? -dp2(6) : dp2(6));
                canvas.drawText(mainLabel, w / 2, y, textPaint);
            }

            // 副文字
            if (subLabel != null && subLabel.length() > 0) {
                // 2026-07-28 T010: 支持自定义副字号
                subPaint.setTextSize(subTextSizeSp > 0 ? dp2(subTextSizeSp) : dp2(9));
                if (swapColors) {
                    subPaint.setColor(COLOR_TEXT_BRIGHT);
                } else {
                    subPaint.setColor(COLOR_TEXT_DIM);
                }
                canvas.drawText(subLabel, w / 2, h / 2 + dp2(16), subPaint);
            }
        }

        private float dp2(float dp) {
            return dp * getResources().getDisplayMetrics().density;
        }
    }
    
    // ====== 设置 Activity (占位) ======
    public static class SettingsActivity extends android.app.Activity {}
}
