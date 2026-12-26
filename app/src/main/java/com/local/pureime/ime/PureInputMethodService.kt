package com.local.pureime.ime

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.util.TypedValue
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import com.local.pureime.R
import com.local.pureime.asr.CscOnnxEngine
import com.local.pureime.asr.SherpaSenseVoiceEngine
import com.local.pureime.asr.VoiceRecorder
import com.local.pureime.emoji.EmojiEngine
import com.local.pureime.emoji.EmojiEntry
import com.local.pureime.pinyin.PinyinCandidate
import com.local.pureime.pinyin.PinyinEngine
import com.local.pureime.predict.PredictEngine
import com.local.pureime.security.ClipboardShredder
import com.local.pureime.security.CryptoStore
import com.local.pureime.security.EncryptedClipboardManager
import com.local.pureime.security.SensitiveDetector
import com.local.pureime.security.VaultClipItem
import com.local.pureime.translate.OfflineTranslator
import com.local.pureime.translate.TransLang
import com.local.pureime.ui.KeyboardTheme
import com.local.pureime.ui.MainActivity
import com.local.pureime.ui.ToolbarCatalog
import java.text.BreakIterator
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong

class PureInputMethodService : InputMethodService() {

    private enum class ShiftState {
        LOWER,      // 小写固定
        SHIFT_ONCE, // 单次大写
        CAPS_LOCK   // 大写固定 (Caps Lock)
    }

    private enum class BodyPanel {
        QWERTY,
        PINYIN_EXPANDED,
        NUMPAD,
        SYMBOL,
        MORE_TOOLS,
        TOOLBAR_CUSTOMIZE,
        EMOJI,
        CURSOR_EDIT,
        CLIPBOARD,
        TRANSLATE,
        SKIN,
        PRIVATE_PHRASES,
        VOICE_PANEL
    }

    private enum class CursorAction {
        NONE, LEFT, RIGHT, UP, DOWN, WORD_LEFT, WORD_RIGHT
    }

    private data class GridTileView(
        val id: String,
        val container: LinearLayout,
        val icon: ImageView,
        val label: TextView
    )

    private data class MenuSpec(
        val id: String,
        val label: String,
        val iconRes: Int,
        val onClick: () -> Unit
    )

    private sealed class EmojiListRow {
        data class Header(val title: String) : EmojiListRow()
        data class Cells(val emojis: List<String>) : EmojiListRow()
    }

    companion object {
        private const val CANDIDATE_POOL_SIZE = 60
        private const val PREDICTION_POOL_SIZE = 48
        private const val EXPANDED_COLS = 4
        private const val EXPANDED_ROWS = 5
        private const val EXPANDED_QUERY_LIMIT = 240
        private const val DOUBLE_TAP_MS = 450L
        private const val STANDARD_BODY_HEIGHT_DP = 212
        private const val COMPACT_LIST_BODY_HEIGHT_DP = 224
        private const val EXPANDED_BODY_HEIGHT_DP = 256
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val pinyinExecutor = Executors.newSingleThreadExecutor()
    private val predictExecutor = Executors.newSingleThreadExecutor()
    private val auxExecutor = Executors.newSingleThreadExecutor()
    private val voiceExecutor = Executors.newSingleThreadExecutor()
    private val pinyinQueryGen = AtomicLong(0L)
    private val predictQueryGen = AtomicLong(0L)
    private val asrCorrectionGen = AtomicLong(0L)
    @Volatile
    private var isServiceDestroyed: Boolean = false

    private fun safeExecute(executor: ExecutorService, block: () -> Unit) {
        if (isServiceDestroyed || executor.isShutdown) return
        try {
            executor.execute {
                if (isServiceDestroyed) return@execute
                try {
                    block()
                } catch (_: Throwable) {
                }
            }
        } catch (_: RejectedExecutionException) {
        } catch (_: Throwable) {
        }
    }

    private lateinit var pinyinEngine: PinyinEngine
    private lateinit var predictEngine: PredictEngine
    private lateinit var emojiEngine: EmojiEngine
    private lateinit var translator: OfflineTranslator
    private lateinit var asrEngine: SherpaSenseVoiceEngine
    private lateinit var cscEngine: CscOnnxEngine
    private val voiceRecorder = VoiceRecorder()

    private var currentTheme: KeyboardTheme = KeyboardTheme.ALL[0]
    private var activePanel: BodyPanel = BodyPanel.QWERTY
    private var enabledToolbarIds: List<String> = ToolbarCatalog.DEFAULT_IDS
    private var isTraditionalInput: Boolean = false

    // 系统剪贴板虚假读取保护监听器
    private var clipboardManager: ClipboardManager? = null
    private val systemClipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (isServiceDestroyed || !decoyClipboardGuard || isPasswordLocked || isVoiceLocked) return@OnPrimaryClipChangedListener
        safeExecute(auxExecutor) {
            if (isPasswordLocked || isVoiceLocked) return@safeExecute
            val intercepted = EncryptedClipboardManager.interceptSystemClipboardIfNeeded(
                applicationContext,
                skipCapture = isPasswordLocked || isVoiceLocked
            )
            if (intercepted) {
                uiHandler.post {
                    if (!isServiceDestroyed && activePanel == BodyPanel.CLIPBOARD) {
                        renderClipboardVaultList()
                    }
                }
            }
        }
    }

    // 1. 透明顶槽 + 不透明键盘主体壳（无候选词时顶槽全透明且穿透触摸，彻底消除工具栏上方空白灰带且零闪烁）
    private lateinit var rootContainer: LinearLayout
    private lateinit var topCandidateSlot: FrameLayout
    private lateinit var keyboardShell: LinearLayout
    private lateinit var topBarFrame: FrameLayout
    private val tmpInsetsLoc = IntArray(2)
    private lateinit var iconToolbar: LinearLayout
    private lateinit var tbMenuBtn: ImageButton
    private lateinit var tbCustomScroll: HorizontalScrollView
    private lateinit var tbCustomStrip: LinearLayout
    private val dynamicToolbarBtns = LinkedHashMap<String, ImageButton>()
    private lateinit var tbHideBtn: ImageButton

    // 打字时的拼音候选栏（放在 topBarFrame 内，与工具栏列在同一行）
    private lateinit var candidateRowWrapper: LinearLayout
    private lateinit var candidateScroll: HorizontalScrollView
    private lateinit var candidateContainer: LinearLayout
    private lateinit var candidateExpandBtn: Button
    private val candidatePool = ArrayList<TextView>(CANDIDATE_POOL_SIZE)

    // 打完字后的下文联想栏（移入 topBarFrame 与工具栏同排切换，彻底消除选词后带动输入框上跳）
    private lateinit var predictionRowWrapper: LinearLayout
    private lateinit var predictionScroll: HorizontalScrollView
    private lateinit var predictionContainer: LinearLayout
    private lateinit var candDismissBtn: Button
    private val predictionPool = ArrayList<TextView>(PREDICTION_POOL_SIZE)

    private var activePinyinCandidates: List<PinyinCandidate> = emptyList()
    private var activePredictionWords: List<String> = emptyList()
    private var activeEmojiSearchResults: List<EmojiEntry> = emptyList()
    private var showingPinyinMode = false

    private var isEmojiSearchMode = false
    private val emojiSearchQuery = StringBuilder()
    private var emojiSearchTopZh: String = ""

    // 仅在语音录音或短暂反馈时瞬时浮显的提示层，平时隐藏（彻底消除常驻状态栏）
    private lateinit var transientStatusRow: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var statusStopVoiceBtn: Button

    // 谷歌风格表情搜索顶栏 + 独立匹配表情结果条（仅在搜索表情时显示）
    private lateinit var emojiSearchHeaderRow: LinearLayout
    private lateinit var emojiSearchBackBtn: Button
    private lateinit var emojiSearchPillBox: LinearLayout
    private lateinit var emojiSearchQueryText: TextView
    private lateinit var emojiSearchClearBtn: Button
    private lateinit var emojiSearchResultBar: HorizontalScrollView
    private lateinit var emojiSearchResultContainer: LinearLayout
    private val emojiSearchResultPool = ArrayList<TextView>(CANDIDATE_POOL_SIZE)

    // 3. 固定高度主体区 FrameLayout
    private lateinit var bodyStack: FrameLayout
    private lateinit var keyboardRowsContainer: LinearLayout

    // 百度风格全高分栏拼音候选面板（顶部拼音条 + 256dp全高三栏：左拆分提示 | 中5行自适应分栏 | 右5独立编辑键）
    private lateinit var pinyinExpandedOverlay: LinearLayout
    private lateinit var pyExpTopBar: LinearLayout
    private lateinit var pyExpComposingView: TextView
    private lateinit var pyExpCursorLeftBtn: Button
    private lateinit var pyExpCursorRightBtn: Button
    private lateinit var pyExpLeftHintScroll: ScrollView
    private lateinit var pyExpLeftHintContainer: LinearLayout
    private lateinit var pyExpGridCard: LinearLayout
    private lateinit var pyExpGridContainer: LinearLayout
    private lateinit var pyExpReturnBtn: Button
    private lateinit var pyExpDelBtn: Button
    private lateinit var pyExpPrevPageBtn: Button
    private lateinit var pyExpNextPageBtn: Button
    private lateinit var pyExpResetBtn: Button

    private var expandedCandidates: List<PinyinCandidate> = emptyList()
    private var expandedPageStarts: List<Int> = listOf(0)
    private var expandedPageIndex: Int = 0
    private var expandedSelectedSyllable: String? = null
    private var expandedSyllableHints: List<String> = emptyList()
    private var sessionCommittedPrefix: String = ""
    private var sessionAutoPhraseRaw: String = ""
    private var sessionAutoPhraseSegCount: Int = 0

    // 九宫格数字键盘
    private lateinit var numpadOverlay: LinearLayout
    private val numpadLeftRailBtns = ArrayList<Button>()
    private val numpadDigitBtns = ArrayList<Button>()
    private val numpadFuncBtns = ArrayList<Button>()
    private lateinit var numpadDelBtn: Button
    private lateinit var numpadEnterBtn: Button

    // 小企鹅风格符号面板（8大分类标签 + 1?#默认3行 + 底部 ABC/,/1234/空格/./圆形回车）
    private lateinit var symbolPanelOverlay: LinearLayout
    private lateinit var symbolTabBar: LinearLayout
    private val symbolTabBtns = ArrayList<Pair<Int, TextView>>()
    private val symbolTabUnderlines = ArrayList<View>()
    private lateinit var symbolPrimaryGrid: LinearLayout
    private val symbolPrimaryKeyBtns = ArrayList<Button>()
    private lateinit var symbolPrimaryDelBtn: Button
    private lateinit var symbolCategoryScroll: ScrollView
    private lateinit var symbolCategoryGrid: LinearLayout
    private lateinit var symbolBottomAbcBtn: Button
    private lateinit var symbolBottomCommaBtn: Button
    private lateinit var symbolBottomNumBtn: Button
    private lateinit var symbolBottomSpaceBtn: Button
    private lateinit var symbolBottomPeriodBtn: Button
    private lateinit var symbolBottomEnterBtn: Button
    private var selectedSymbolTab: Int = 1 // 默认选中 1?#

    // 4x3 图标+文字标签宫格功能中心（点击第一个四格图标直接弹出，含“定制工具栏”）
    private lateinit var moreToolsOverlay: LinearLayout
    private val moreToolsTiles = ArrayList<GridTileView>()

    // 定制工具栏编辑面板
    private lateinit var toolbarCustomizeOverlay: LinearLayout
    private lateinit var tbCustTitle: TextView
    private lateinit var tbCustResetBtn: Button
    private lateinit var tbCustDoneBtn: Button
    private lateinit var tbCustListContainer: LinearLayout

    // 全量表情符号 + 搜索 + 分类面板（采用 ListView 复用行，打开即流畅呈现最近表情+全部表情）
    private lateinit var emojiPanelOverlay: LinearLayout
    private lateinit var emojiTopBackBtn: Button
    private lateinit var emojiSearchTriggerBtn: Button
    private val emojiTabButtons = ArrayList<Pair<Int, Button>>()
    private lateinit var emojiListView: ListView
    private var emojiListRows: List<EmojiListRow> = emptyList()
    private lateinit var emojiListAdapter: BaseAdapter
    private lateinit var emojiBottomBackBtn: Button
    private lateinit var emojiModeEmojiBtn: Button
    private lateinit var emojiModeKaomojiBtn: Button
    private lateinit var emojiDelBtn: Button
    private var selectedEmojiCategory = EmojiEngine.CAT_RECENT
    private var isKaomojiSubMode = false

    // 离线双固定翻译面板（简中=繁中 | 中文=英语，点 = 即互译）
    private lateinit var translateOverlay: LinearLayout
    private lateinit var transG1Box: LinearLayout
    private lateinit var transG1LeftBtn: TextView
    private lateinit var transG1EqBtn: TextView
    private lateinit var transG1RightBtn: TextView
    private lateinit var transG2Box: LinearLayout
    private lateinit var transG2LeftBtn: TextView
    private lateinit var transG2EqBtn: TextView
    private lateinit var transG2RightBtn: TextView
    private lateinit var transReadBoxBtn: Button
    private lateinit var transCloseBtn: Button
    private lateinit var transSourcePreview: TextView
    private lateinit var transResultPreview: TextView
    private lateinit var transVoiceBtn: Button
    private lateinit var transReplaceBtn: Button
    private lateinit var transInsertBtn: Button
    private lateinit var transSaveVaultBtn: Button
    private var transActiveGroup: Int = 1 // 1 = 简中=繁中, 2 = 中文=英语
    private var transG1Reversed: Boolean = false // false: 简中->繁中, true: 繁中->简中
    private var transG2Reversed: Boolean = false // false: 中文->英语, true: 英语->中文
    private var transSrcLang: TransLang = TransLang.ZH_CN
    private var transDstLang: TransLang = TransLang.ZH_TW
    private var transSourceText: String = ""
    private var transResultText: String = ""
    private var transSourceCharLen: Int = 0
    private var pendingVoiceForTranslate: Boolean = false

    // 小企鹅/谷歌风格双列卡片剪贴板（保留全部加密与假占位保护功能）
    private lateinit var clipboardOverlay: LinearLayout
    private lateinit var clipHeaderBar: LinearLayout
    private lateinit var clipHeaderTitle: TextView
    private lateinit var clipGuardToggleBtn: Button
    private lateinit var clipBackBtn: Button
    private lateinit var clipSafeCopyBtn: Button
    private lateinit var clipSafeCutBtn: Button
    private lateinit var clipDecoyNowBtn: Button
    private lateinit var clipClearUnpinnedBtn: Button
    private lateinit var clipListContainer: LinearLayout
    private var cachedVaultClips: List<VaultClipItem> = emptyList()

    // 精准光标编辑面板（右列4格：全选/剪切、复制、粘贴、⌫；选择直选不搞开关）
    private lateinit var cursorEditOverlay: LinearLayout
    private lateinit var cursorSelectToggleBtn: Button
    private lateinit var cursorSelectAllCutBtn: Button
    private val cursorPrimaryBtns = ArrayList<Button>()
    private val cursorFuncBtns = ArrayList<Button>()
    private lateinit var cursorBackBtn: Button
    private lateinit var cursorDelBtn: Button
    private lateinit var cursorGestureTileBtn: Button
    private lateinit var cursorGestureHorizTileBtn: Button
    private lateinit var cursorGesturePadView: CursorGesturePadView
    private var isCursorSelectMode = false
    private var isSelectAllCutReady = false
    private var hasActiveTextSelection = false
    private var isGestureSlideActive = false
    private var gestureVerticalFirst = true
    private var slideSecondaryUnlocked = false
    private var gestureDownRawX = 0f
    private var gestureDownRawY = 0f
    private var gestureLastRawX = 0f
    private var gestureLastRawY = 0f
    private var gestureCarryX = 0f
    private var gestureCarryY = 0f
    private val gestureLongPressRunnable = Runnable {
        activateCursorGesturePad(gestureDownRawX, gestureDownRawY)
    }

    // 7 色皮肤面板
    private lateinit var skinPanelOverlay: LinearLayout
    private lateinit var skinPanelTitle: TextView
    private lateinit var skinPanelCloseBtn: Button
    private val skinOptionButtons = ArrayList<Pair<KeyboardTheme, Button>>()

    // 私密直输面板
    private lateinit var privatePanelOverlay: LinearLayout
    private lateinit var privatePanelTitle: TextView
    private lateinit var privatePanelCloseBtn: Button
    private lateinit var privatePanelList: LinearLayout

    // 大屏离线语音面板
    private lateinit var voicePanelOverlay: LinearLayout
    private lateinit var voicePanelStatusText: TextView
    private lateinit var voiceMeterTrack: FrameLayout
    private lateinit var voiceVolumeBarFill: View
    private lateinit var voiceMainActionBtn: Button
    private lateinit var voiceCancelBtn: Button
    private lateinit var voiceDelBtn: Button
    private lateinit var voiceAutoStopToggleBtn: Button
    private lateinit var voiceBackBtn: Button

    // QWERTY 主键盘固定按键引用
    private val gridKeyButtons = ArrayList<ArrayList<Button>>()
    private lateinit var numpadToggleBtn: Button
    private lateinit var langToggleBtn: Button
    private lateinit var commaBtn: Button
    private lateinit var spaceBtn: Button
    private lateinit var periodBtn: Button
    private lateinit var enterBtn: Button

    // 运行状态
    private var isChineseMode = true
    private var wasForcedAsciiByPassword = false
    private var shiftState = ShiftState.LOWER
    private var lastShiftTapTime = 0L
    @Volatile
    private var isSensitiveLocked = false
    @Volatile
    private var isPasswordLocked = false
    @Volatile
    private var isVoiceLocked = false
    private var sensitiveReason = ""
    private var isTranscribing = false
    private var voiceAutoStopOnSilence = false
    private var enableVoiceCscCorrection = true
    private var voiceCscLiveUnderline = true
    private var decoyClipboardGuard = true
    private var pendingAsrDraft: String? = null
    private var lastAsrComposingSetMs = 0L

    private val composingPinyin = StringBuilder()
    private var composingCursorPos = 0
    private var lastComposingSetMs = 0L
    private var lastCommittedWord: String? = null
    private var cachedPhrases: List<String> = emptyList()
    private var cachedBlacklist: Set<String> = SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES

    // 退格键三段加速连删
    private var isDeleteHeld = false
    private var deleteRepeatCount = 0
    private val deleteRepeatRunnable = object : Runnable {
        override fun run() {
            if (!isDeleteHeld) return
            deleteRepeatCount++
            performDeleteTick(repeatCount = deleteRepeatCount, refreshPredictAfter = false)
            if (activePanel == BodyPanel.CURSOR_EDIT) refreshCursorPreview()
            val nextDelay = when {
                deleteRepeatCount < 10 -> 68L
                deleteRepeatCount < 30 -> 38L
                else -> 30L
            }
            uiHandler.postDelayed(this, nextDelay)
        }
    }

    // 光标四向/按词长按连续移动
    private var repeatCursorAction: CursorAction = CursorAction.NONE
    private val cursorPreviewFallbackRunnable = Runnable {
        refreshCursorPreview(forceSnapshot = true)
    }
    private val cursorRepeatRunnable = object : Runnable {
        override fun run() {
            if (repeatCursorAction == CursorAction.NONE) return
            executeCursorAction(repeatCursorAction)
            val delay = when (repeatCursorAction) {
                CursorAction.WORD_LEFT, CursorAction.WORD_RIGHT -> 115L
                CursorAction.UP, CursorAction.DOWN -> 80L
                else -> 60L
            }
            uiHandler.postDelayed(this, delay)
        }
    }

    private val idleReleaseRunnable = Runnable {
        safeExecute(voiceExecutor) {
            if (!voiceRecorder.isActive() && !isTranscribing && pendingAsrDraft == null) {
                asrEngine.release()
                cscEngine.release()
            }
        }
    }

    private val statusRestoreRunnable = Runnable {
        if (!voiceRecorder.isActive() && !isTranscribing) {
            hideTransientStatus()
        }
    }



    private val letterRows = listOf(
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
        listOf("SHIFT", "z", "x", "c", "v", "b", "n", "m", "DEL")
    )

    private val fcitxSymbolTabs: List<Pair<Int, String>> = listOf(
        0 to "🕒",
        1 to "1?#",
        2 to "( )",
        3 to "→",
        4 to "±×÷",
        5 to "①",
        6 to "◇",
        7 to "[全]"
    )

    private val fcitxSymbolCategories: Map<Int, List<String>> = mapOf(
        2 to listOf(
            "(", ")", "[", "]", "{", "}", "<", ">", "（", "）",
            "【", "】", "《", "》", "「", "」", "『", "』", "“", "”",
            "‘", "’", "〔", "〕", "〈", "〉", "〖", "〗", "«", "»"
        ),
        3 to listOf(
            "←", "↑", "→", "↓", "↔", "↕", "↖", "↗", "↘", "↙",
            "⇐", "⇑", "⇒", "⇓", "⇔", "➔", "➜", "➝", "➞", "➡",
            "⬅", "⬆", "⬇", "↩", "↪", "↻", "↺", "⇄", "⇅", "⇪"
        ),
        4 to listOf(
            "+", "-", "×", "÷", "±", "=", "≠", "≈", "≡", "%",
            "‰", "<", ">", "≤", "≥", "∞", "√", "∑", "∏", "∫",
            "∂", "∠", "°", "′", "″", "∵", "∴", "⊥", "∥", "∈"
        ),
        5 to listOf(
            "①", "②", "③", "④", "⑤", "⑥", "⑦", "⑧", "⑨", "⑩",
            "⑪", "⑫", "⑬", "⑭", "⑮", "⑯", "⑰", "⑱", "⑲", "⑳",
            "Ⅰ", "Ⅱ", "Ⅲ", "Ⅳ", "Ⅴ", "Ⅵ", "Ⅶ", "Ⅷ", "Ⅸ", "Ⅹ",
            "一", "二", "三", "四", "五", "六", "七", "八", "九", "十"
        ),
        6 to listOf(
            "★", "☆", "●", "○", "◆", "◇", "■", "□", "▲", "△",
            "▼", "▽", "◎", "※", "☀", "☁", "☂", "☃", "♠", "♥",
            "♣", "♦", "♪", "♫", "✓", "✔", "✕", "✖", "§", "¶",
            "©", "®", "™", "℃", "℉", "￥", "€", "£", "¥", "¢"
        ),
        7 to listOf(
            "，", "。", "、", "；", "：", "？", "！", "“", "”", "‘",
            "’", "（", "）", "【", "】", "《", "》", "——", "……", "·",
            "～", "￥", "＠", "＃", "％", "＆", "＊", "－", "＋", "＝"
        )
    )

    private val offlineKaomojiList = listOf(
        ":-)", "^_^", "(◕‿◕)", "(｡･ω･｡)", "(≧▽≦)", "(*^▽^*)",
        "(•‿•)", "(｡•̀ᴗ-)✧", "(づ｡◕‿‿◕｡)づ", "(っ´▽`)っ", "(´･ω･`)", "(╥_╥)",
        "(T_T)", "(；´д｀)", "(⊙_⊙)", "(¬_¬)", "(￣▽￣)", "(‾◡◝)",
        "¯\\_(ツ)_/¯", "(╯°□°）╯︵ ┻━┻", "┬─┬ノ( º _ ºノ)", "(ง •̀_•́)ง", "(｡ì _ í｡)", "٩(ˊᗜˋ*)و"
    )

    override fun onCreate() {
        super.onCreate()
        pinyinEngine = PinyinEngine(applicationContext)
        predictEngine = PredictEngine(applicationContext)
        emojiEngine = EmojiEngine(applicationContext)
        translator = OfflineTranslator(applicationContext)
        asrEngine = SherpaSenseVoiceEngine(applicationContext)
        cscEngine = CscOnnxEngine(applicationContext)

        val settings = CryptoStore.loadSettings(applicationContext)
        voiceAutoStopOnSilence = settings.voiceAutoStopOnSilence
        enableVoiceCscCorrection = settings.enableVoiceCscCorrection
        voiceCscLiveUnderline = settings.voiceCscLiveUnderline
        decoyClipboardGuard = settings.decoyClipboardGuard
        currentTheme = KeyboardTheme.byId(settings.themeId)
        restoreTranslatePairState(settings.transSrcLang, settings.transDstLang)
        enabledToolbarIds = ToolbarCatalog.sanitize(settings.toolbarIds)
        isTraditionalInput = settings.traditionalInput

        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        try {
            clipboardManager?.addPrimaryClipChangedListener(systemClipListener)
        } catch (_: Exception) {
        }

        safeExecute(pinyinExecutor) { pinyinEngine.ensureOpen() }
        safeExecute(predictExecutor) { predictEngine.ensureOpen() }
        safeExecute(auxExecutor) {
            EncryptedClipboardManager.loadHistory(applicationContext)
            emojiEngine.ensureLoaded()
            translator.ensureOpen()
            if (isTraditionalInput) {
                translator.preloadOpenCc(toTraditional = true)
            }
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        if (!::keyboardShell.isInitialized || !::topCandidateSlot.isInitialized) return
        if (keyboardShell.height <= 0) return
        val hasTopStrip = ::emojiSearchHeaderRow.isInitialized && emojiSearchHeaderRow.visibility == View.VISIBLE
        val anchorView: View = if (hasTopStrip) topCandidateSlot else keyboardShell
        anchorView.getLocationInWindow(tmpInsetsLoc)
        val topInWindow = tmpInsetsLoc[1]
        if (topInWindow >= 0) {
            outInsets.contentTopInsets = topInWindow
            outInsets.visibleTopInsets = topInWindow
            outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
        }
    }

    override fun onCreateInputView(): View {
        val settings = CryptoStore.loadSettings(this)
        currentTheme = KeyboardTheme.byId(settings.themeId)
        voiceAutoStopOnSilence = settings.voiceAutoStopOnSilence
        decoyClipboardGuard = settings.decoyClipboardGuard
        restoreTranslatePairState(settings.transSrcLang, settings.transDstLang)
        enabledToolbarIds = ToolbarCatalog.sanitize(settings.toolbarIds)
        isTraditionalInput = settings.traditionalInput

        // 确保系统输入法窗口底色全透明，避免空闲透明顶槽透出系统灰底
        try {
            window?.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        } catch (_: Exception) {
        }

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.TRANSPARENT)
            setPadding(0, 0, 0, 0)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        keyboardShell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            setPadding(dp(4), dp(3), dp(4), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // 1. 透明顶槽（仅用于表情搜索框 / 展开面板顶部拼音条；日常打字与选词联想全在工具栏同行，零上跳）
        buildIconToolbar()
        buildCandidateAndStatusBar()
        buildEmojiSearchResultBar()
        topCandidateSlot.addView(emojiSearchHeaderRow)
        topBarFrame.addView(candidateRowWrapper)
        topBarFrame.addView(predictionRowWrapper)
        topBarFrame.addView(emojiSearchResultBar)
        rootContainer.addView(topCandidateSlot)

        // 2. 工具栏 + 键盘主体统一装入不透明 keyboardShell
        keyboardShell.addView(topBarFrame)

        // 3. 固定高度主体区 FrameLayout（严格锁死高度，杜绝滚动面板撑满全屏）
        bodyStack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(STANDARD_BODY_HEIGHT_DP)
            )
        }

        keyboardRowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        }
        initKeyboardGridOnce()
        bodyStack.addView(keyboardRowsContainer)

        buildPinyinExpandedOverlay()
        topBarFrame.addView(pyExpTopBar)
        bodyStack.addView(pinyinExpandedOverlay)

        buildNumpadOverlay()
        bodyStack.addView(numpadOverlay)

        buildSymbolPanelOverlay()
        bodyStack.addView(symbolPanelOverlay)

        buildMoreToolsOverlay()
        bodyStack.addView(moreToolsOverlay)

        buildToolbarCustomizeOverlay()
        bodyStack.addView(toolbarCustomizeOverlay)

        buildEmojiPanelOverlay()
        bodyStack.addView(emojiPanelOverlay)

        buildTranslateOverlay()
        bodyStack.addView(translateOverlay)

        buildClipboardOverlay()
        bodyStack.addView(clipboardOverlay)

        buildCursorEditOverlay()
        bodyStack.addView(cursorEditOverlay)

        buildPrivatePanelOverlay()
        bodyStack.addView(privatePanelOverlay)

        buildSkinPanelOverlay()
        bodyStack.addView(skinPanelOverlay)

        buildVoicePanelOverlay()
        bodyStack.addView(voicePanelOverlay)

        // 全键盘手写式 2D 光标滑控画布（置顶覆盖整个主体区，长按滑控小图块时激活）
        cursorGesturePadView = CursorGesturePadView(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        bodyStack.addView(cursorGesturePadView)

        keyboardShell.addView(bodyStack)
        rootContainer.addView(keyboardShell)

        applyThemeInPlace(currentTheme)
        showBodyPanel(BodyPanel.QWERTY)
        showIdleStatusView()
        return rootContainer
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        stopDeleteRepeat()
        stopCursorRepeat()

        val settings = CryptoStore.loadSettings(this)
        voiceAutoStopOnSilence = settings.voiceAutoStopOnSilence
        enableVoiceCscCorrection = settings.enableVoiceCscCorrection
        voiceCscLiveUnderline = settings.voiceCscLiveUnderline
        decoyClipboardGuard = settings.decoyClipboardGuard
        isTraditionalInput = settings.traditionalInput
        if (isTraditionalInput) {
            safeExecute(auxExecutor) { translator.preloadOpenCc(toTraditional = true) }
        }
        val desiredTheme = KeyboardTheme.byId(settings.themeId)
        val desiredToolbar = ToolbarCatalog.sanitize(settings.toolbarIds)
        if (::tbCustomStrip.isInitialized && desiredToolbar != enabledToolbarIds) {
            enabledToolbarIds = desiredToolbar
            rebuildDynamicToolbarIcons()
        }
        if (::rootContainer.isInitialized && desiredTheme.id != currentTheme.id) {
            applyThemeInPlace(desiredTheme)
        }

        val preEval = SensitiveDetector.evaluate(info, CryptoStore.loadBlacklist(this))
        val skipPreClip = preEval.isPassword || preEval.isVoiceLocked
        if (decoyClipboardGuard && !skipPreClip) {
            safeExecute(auxExecutor) {
                val caught = EncryptedClipboardManager.interceptSystemClipboardIfNeeded(
                    applicationContext,
                    skipCapture = skipPreClip
                )
                if (caught) {
                    uiHandler.post {
                        if (!isServiceDestroyed && activePanel == BodyPanel.CLIPBOARD) renderClipboardVaultList()
                    }
                }
            }
        }

        if (restarting && ::keyboardRowsContainer.isInitialized) {
            if (::enterBtn.isInitialized) enterBtn.text = resolveEnterKeyLabel()
            if (activePanel == BodyPanel.CURSOR_EDIT) refreshCursorPreview()
            return
        }

        finalizePendingAsrDraft(finishHostComposing = false)
        exitEmojiSearchMode(showIdle = false)
        pendingVoiceForTranslate = false
        isCursorSelectMode = false
        isSelectAllCutReady = false
        hasActiveTextSelection = false
        CursorController.resetAnchor()
        sessionCommittedPrefix = ""
        expandedSelectedSyllable = null
        expandedPageIndex = 0

        cachedBlacklist = CryptoStore.loadBlacklist(this)
        val result = SensitiveDetector.evaluate(info, cachedBlacklist)
        isSensitiveLocked = result.isSensitive
        isPasswordLocked = result.isPassword
        isVoiceLocked = result.isVoiceLocked
        sensitiveReason = result.reason

        resetComposing(commitRaw = false)
        lastCommittedWord = null

        val inputClass = (info?.inputType ?: 0) and InputType.TYPE_MASK_CLASS
        val isNumberField = inputClass == InputType.TYPE_CLASS_NUMBER ||
            inputClass == InputType.TYPE_CLASS_PHONE ||
            inputClass == InputType.TYPE_CLASS_DATETIME

        if (isVoiceLocked) {
            voiceRecorder.cancelAndWipe()
        }

        if (isPasswordLocked) {
            if (isChineseMode) wasForcedAsciiByPassword = true
            isChineseMode = false
            showBodyPanel(if (isNumberField) BodyPanel.NUMPAD else BodyPanel.QWERTY)
            showIdleStatusView()
            flashStatus("安全熔断(密码框) 零记录", currentTheme.statusDangerText)
        } else {
            if (wasForcedAsciiByPassword) {
                isChineseMode = true
                wasForcedAsciiByPassword = false
            }
            showBodyPanel(if (isNumberField) BodyPanel.NUMPAD else BodyPanel.QWERTY)
            showIdleStatusView()
            if (!isSensitiveLocked && !isNumberField) {
                safeExecute(pinyinExecutor) { pinyinEngine.reloadUserFreq() }
                safeExecute(predictExecutor) { predictEngine.reloadUserData() }
            }
        }
        updateKeyboardVisuals()
        updateVoicePanelControls()
        refreshStatusBar()
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val selectionAccepted = CursorController.onHostSelectionUpdated(
            currentInputConnection,
            newSelStart,
            newSelEnd,
            isCursorSelectMode
        )
        // 若语音二遍纠错下划线草稿期间用户手动点移光标或清空输入框，立即撤销待回填任务防止写错位置
        if (pendingAsrDraft != null &&
            candidatesStart == -1 &&
            candidatesEnd == -1 &&
            SystemClock.uptimeMillis() - lastAsrComposingSetMs > 120L
        ) {
            asrCorrectionGen.incrementAndGet()
            pendingAsrDraft = null
            lastAsrComposingSetMs = 0L
            if (!voiceRecorder.isActive() && !isTranscribing) {
                hideTransientStatus()
            }
        }
        // 若宿主输入框被外部清空或手动点移光标导致 composing 已被撤销，自动同步清空本地残留拼音防止卡死打不出字
        if (composingPinyin.isNotEmpty() &&
            candidatesStart == -1 &&
            candidatesEnd == -1 &&
            SystemClock.uptimeMillis() - lastComposingSetMs > 180L
        ) {
            composingPinyin.clear()
            composingCursorPos = 0
            sessionCommittedPrefix = ""
            sessionAutoPhraseRaw = ""
            sessionAutoPhraseSegCount = 0
            activePinyinCandidates = emptyList()
            expandedCandidates = emptyList()
            expandedSelectedSyllable = null
            if (activePanel == BodyPanel.PINYIN_EXPANDED) {
                showBodyPanel(BodyPanel.QWERTY)
            }
            showIdleStatusView()
        }
        if (activePanel == BodyPanel.CURSOR_EDIT) {
            if (selectionAccepted && !isSelectAllCutReady) {
                val hostHasSel = newSelStart >= 0 && newSelEnd >= 0 && newSelStart != newSelEnd
                hasActiveTextSelection = hostHasSel || CursorController.hasPendingSelection()
                updateSelectAllCutBtnStyle()
            }
            refreshCursorPreview()
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        stopDeleteRepeat()
        stopCursorRepeat()
        finalizePendingAsrDraft(finishHostComposing = true)
        voiceRecorder.cancelAndWipe()
        exitEmojiSearchMode(showIdle = false)
        resetComposing(commitRaw = false)
        sessionCommittedPrefix = ""
        expandedSelectedSyllable = null
        isCursorSelectMode = false
        isSelectAllCutReady = false
        hasActiveTextSelection = false
        CursorController.resetAnchor()
        showBodyPanel(BodyPanel.QWERTY)
        showIdleStatusView()
        safeExecute(pinyinExecutor) { CryptoStore.flushPendingLearning(applicationContext) }
        uiHandler.removeCallbacks(idleReleaseRunnable)
        uiHandler.postDelayed(idleReleaseRunnable, 180_000L)
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        try {
            clipboardManager?.removePrimaryClipChangedListener(systemClipListener)
        } catch (_: Exception) {
        }
        stopDeleteRepeat()
        stopCursorRepeat()
        voiceRecorder.cancelAndWipe()
        uiHandler.removeCallbacksAndMessages(null)

        fun enqueueCloseAndShutdown(exec: ExecutorService, closeBlock: () -> Unit) {
            try {
                if (!exec.isShutdown) {
                    exec.execute {
                        try {
                            closeBlock()
                        } catch (_: Throwable) {
                        }
                    }
                }
            } catch (_: Throwable) {
                try {
                    closeBlock()
                } catch (_: Throwable) {
                }
            } finally {
                try {
                    exec.shutdown()
                } catch (_: Throwable) {
                }
            }
        }

        enqueueCloseAndShutdown(pinyinExecutor) {
            CryptoStore.flushPendingLearning(applicationContext)
            pinyinEngine.close()
        }
        enqueueCloseAndShutdown(predictExecutor) { predictEngine.close() }
        enqueueCloseAndShutdown(auxExecutor) { translator.close() }
        enqueueCloseAndShutdown(voiceExecutor) {
            asrEngine.release()
            cscEngine.release()
        }

        cachedPhrases = emptyList()
        cachedVaultClips = emptyList()
        super.onDestroy()
    }

    // ==================== 1. 顶部清爽可自定义图标工具栏 ====================

    private fun buildIconToolbar() {
        iconToolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(1), dp(2), dp(1))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 固定左侧：四格功能中心（点击直接弹出 4x3 图标+文字宫格，内置“定制工具栏”）
        tbMenuBtn = makeFixedToolbarIconBtn(R.drawable.ic_tb_menu, "功能中心与定制工具栏", dp(40)) {
            exitEmojiSearchMode(showIdle = false)
            if (activePanel == BodyPanel.MORE_TOOLS || activePanel == BodyPanel.TOOLBAR_CUSTOMIZE) {
                showBodyPanel(BodyPanel.QWERTY)
            } else {
                showBodyPanel(BodyPanel.MORE_TOOLS)
            }
        }

        // 中部可自定义工具条
        tbCustomStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(36)
            )
        }
        tbCustomScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
            addView(tbCustomStrip)
        }

        // 固定右侧：收起键盘
        tbHideBtn = makeFixedToolbarIconBtn(R.drawable.ic_tb_hide, "收起键盘", dp(40)) {
            requestHideSelf(0)
        }

        iconToolbar.addView(tbMenuBtn)
        iconToolbar.addView(tbCustomScroll)
        iconToolbar.addView(tbHideBtn)

        rebuildDynamicToolbarIcons()
    }

    private fun makeFixedToolbarIconBtn(drawableRes: Int, desc: String, widthPx: Int, onClick: () -> Unit): ImageButton {
        return ImageButton(this).apply {
            setImageResource(drawableRes)
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = keyBg(currentTheme.rootBg, currentTheme.funcKeyBg, 8)
            layoutParams = LinearLayout.LayoutParams(widthPx, dp(36)).apply {
                setMargins(dp(1), 0, dp(1), 0)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun rebuildDynamicToolbarIcons() {
        if (!::tbCustomStrip.isInitialized) return
        tbCustomStrip.removeAllViews()
        dynamicToolbarBtns.clear()

        val items = enabledToolbarIds.mapNotNull { ToolbarCatalog.byId(it) }
        val useWeight = items.size <= 6

        for (tool in items) {
            val btn = ImageButton(this).apply {
                setImageResource(tool.iconRes)
                contentDescription = tool.label
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(7), dp(6), dp(7), dp(6))
                background = keyBg(currentTheme.rootBg, currentTheme.funcKeyBg, 8)
                layoutParams = if (useWeight) {
                    LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                        setMargins(dp(1), 0, dp(1), 0)
                    }
                } else {
                    LinearLayout.LayoutParams(dp(44), dp(36)).apply {
                        setMargins(dp(2), 0, dp(2), 0)
                    }
                }
                setOnClickListener { handleToolbarToolClick(tool.id) }
                if (tool.id == ToolbarCatalog.ID_MIC) {
                    setOnLongClickListener {
                        exitEmojiSearchMode(showIdle = false)
                        pendingVoiceForTranslate = false
                        openVoicePanelAndListen(autoStart = true)
                        true
                    }
                }
            }
            dynamicToolbarBtns[tool.id] = btn
            tbCustomStrip.addView(btn)
        }
        updateToolbarIconTints()
    }

    private fun handleToolbarToolClick(toolId: String) {
        when (toolId) {
            ToolbarCatalog.ID_NUMPAD -> {
                if (!isEmojiSearchMode) resetComposing(commitRaw = true)
                if (activePanel == BodyPanel.NUMPAD) showBodyPanel(BodyPanel.QWERTY) else showBodyPanel(BodyPanel.NUMPAD)
            }
            ToolbarCatalog.ID_EMOJI -> {
                exitEmojiSearchMode(showIdle = false)
                if (activePanel == BodyPanel.EMOJI) {
                    showBodyPanel(BodyPanel.QWERTY)
                } else {
                    resetComposing(commitRaw = true)
                    showBodyPanel(BodyPanel.EMOJI)
                }
            }
            ToolbarCatalog.ID_CURSOR -> {
                exitEmojiSearchMode(showIdle = false)
                if (activePanel == BodyPanel.CURSOR_EDIT) {
                    showBodyPanel(BodyPanel.QWERTY)
                } else {
                    resetComposing(commitRaw = true)
                    showBodyPanel(BodyPanel.CURSOR_EDIT)
                }
            }
            ToolbarCatalog.ID_TRANSLATE -> {
                if (activePanel == BodyPanel.TRANSLATE) showBodyPanel(BodyPanel.QWERTY) else openTranslatePanelWithAutoRead()
            }
            ToolbarCatalog.ID_CLIPBOARD -> {
                exitEmojiSearchMode(showIdle = false)
                if (activePanel == BodyPanel.CLIPBOARD) {
                    showBodyPanel(BodyPanel.QWERTY)
                } else {
                    resetComposing(commitRaw = true)
                    showBodyPanel(BodyPanel.CLIPBOARD)
                }
            }
            ToolbarCatalog.ID_MIC -> {
                exitEmojiSearchMode(showIdle = false)
                pendingVoiceForTranslate = false
                handleQuickVoiceTap()
            }
            ToolbarCatalog.ID_VOICE_PANEL -> {
                exitEmojiSearchMode(showIdle = false)
                if (activePanel == BodyPanel.VOICE_PANEL) {
                    showBodyPanel(BodyPanel.QWERTY)
                } else {
                    pendingVoiceForTranslate = false
                    openVoicePanelAndListen(autoStart = true)
                }
            }
            ToolbarCatalog.ID_SKIN -> {
                exitEmojiSearchMode(showIdle = false)
                if (activePanel == BodyPanel.SKIN) showBodyPanel(BodyPanel.QWERTY) else showBodyPanel(BodyPanel.SKIN)
            }
            ToolbarCatalog.ID_PRIVATE -> {
                exitEmojiSearchMode(showIdle = false)
                if (activePanel == BodyPanel.PRIVATE_PHRASES) showBodyPanel(BodyPanel.QWERTY) else showBodyPanel(BodyPanel.PRIVATE_PHRASES)
            }
            ToolbarCatalog.ID_TRADITIONAL -> {
                toggleTraditionalInputMode()
            }
            ToolbarCatalog.ID_SHRED -> {
                val ok = ClipboardShredder.shred(this)
                flashStatus(
                    if (ok) "系统剪贴板已覆写粉碎" else "清空失败",
                    if (ok) currentTheme.statusWarnText else currentTheme.statusDangerText
                )
            }
            ToolbarCatalog.ID_SETTINGS -> {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
        }
    }

    private fun toggleTraditionalInputMode() {
        isTraditionalInput = !isTraditionalInput
        val cur = CryptoStore.loadSettings(this)
        CryptoStore.saveSettings(this, cur.copy(traditionalInput = isTraditionalInput))
        if (isTraditionalInput) {
            safeExecute(auxExecutor) { translator.preloadOpenCc(toTraditional = true) }
        }
        refreshMoreToolsGridVisuals()
        updateToolbarIconTints()
        refreshStatusBar()
        flashStatus(
            if (isTraditionalInput) "已开启繁体中文输入" else "已切换回简体中文输入",
            currentTheme.statusNormalText
        )
    }

    private fun maybeConvertOutputText(text: String): String {
        if (!isTraditionalInput || text.isEmpty()) return text
        return translator.convertSimplifiedTraditional(text, toTraditional = true)
    }

    private fun updateToolbarIconTints() {
        if (!::tbMenuBtn.isInitialized) return
        val t = currentTheme
        val normalTint = Color.parseColor(t.funcKeyText)
        val activeTint = Color.parseColor(if (t.isLight) t.accentBg else t.statusPinyinText)
        val recordingTint = Color.parseColor("#EF4444")

        fun styleIcon(btn: ImageButton, isActive: Boolean, customColor: Int? = null, alphaVal: Float = 1f) {
            val tint = customColor ?: if (isActive) activeTint else normalTint
            val desiredTag = "${t.id}:$isActive:$tint:$alphaVal"
            if (btn.tag == desiredTag) return
            btn.tag = desiredTag
            btn.setColorFilter(tint, PorterDuff.Mode.SRC_IN)
            btn.alpha = alphaVal
            btn.background = keyBg(
                if (isActive) t.candidateBarBg else t.rootBg,
                t.funcKeyBg,
                8
            )
        }

        styleIcon(tbMenuBtn, activePanel == BodyPanel.MORE_TOOLS || activePanel == BodyPanel.TOOLBAR_CUSTOMIZE)
        styleIcon(tbHideBtn, false)

        for ((id, btn) in dynamicToolbarBtns) {
            when (id) {
                ToolbarCatalog.ID_NUMPAD -> styleIcon(btn, activePanel == BodyPanel.NUMPAD || activePanel == BodyPanel.SYMBOL)
                ToolbarCatalog.ID_EMOJI -> styleIcon(btn, activePanel == BodyPanel.EMOJI || isEmojiSearchMode)
                ToolbarCatalog.ID_CURSOR -> styleIcon(btn, activePanel == BodyPanel.CURSOR_EDIT)
                ToolbarCatalog.ID_TRANSLATE -> styleIcon(btn, activePanel == BodyPanel.TRANSLATE)
                ToolbarCatalog.ID_CLIPBOARD -> styleIcon(btn, activePanel == BodyPanel.CLIPBOARD)
                ToolbarCatalog.ID_SKIN -> styleIcon(btn, activePanel == BodyPanel.SKIN)
                ToolbarCatalog.ID_PRIVATE -> styleIcon(btn, activePanel == BodyPanel.PRIVATE_PHRASES)
                ToolbarCatalog.ID_TRADITIONAL -> styleIcon(btn, isTraditionalInput)
                ToolbarCatalog.ID_MIC -> {
                    when {
                        isVoiceLocked -> styleIcon(btn, false, normalTint, 0.35f)
                        voiceRecorder.isActive() -> styleIcon(btn, true, recordingTint, 1f)
                        activePanel == BodyPanel.VOICE_PANEL -> styleIcon(btn, true, activeTint, 1f)
                        else -> styleIcon(btn, false, normalTint, 1f)
                    }
                }
                ToolbarCatalog.ID_VOICE_PANEL -> {
                    when {
                        isVoiceLocked -> styleIcon(btn, false, normalTint, 0.35f)
                        activePanel == BodyPanel.VOICE_PANEL -> styleIcon(btn, true, activeTint, 1f)
                        else -> styleIcon(btn, false, normalTint, 1f)
                    }
                }
                else -> styleIcon(btn, false)
            }
        }
    }

    // ==================== 2. 需求1：4x3 图标+文字标签宫格功能中心（直接纳入定制工具栏） ====================

    private fun buildMoreToolsOverlay() {
        moreToolsOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        moreToolsTiles.clear()

        // 严格 4 列 × 3 行 = 12 个独立格子，图标在上 + 文字标签在下，直接纳入“定制工具栏”

        val specs = listOf(
            MenuSpec("customize_toolbar", "定制工具栏", R.drawable.ic_tb_customize) {
                showBodyPanel(BodyPanel.TOOLBAR_CUSTOMIZE)
            },
            MenuSpec(ToolbarCatalog.ID_TRANSLATE, "离线翻译", R.drawable.ic_tb_translate) {
                openTranslatePanelWithAutoRead()
            },
            MenuSpec(ToolbarCatalog.ID_CLIPBOARD, "加密剪贴板", R.drawable.ic_tb_clipboard) {
                showBodyPanel(BodyPanel.CLIPBOARD)
            },
            MenuSpec(ToolbarCatalog.ID_CURSOR, "精准光标", R.drawable.ic_tb_cursor) {
                showBodyPanel(BodyPanel.CURSOR_EDIT)
            },
            MenuSpec(ToolbarCatalog.ID_SKIN, "7色皮肤", R.drawable.ic_tb_skin) {
                showBodyPanel(BodyPanel.SKIN)
            },
            MenuSpec(ToolbarCatalog.ID_PRIVATE, "私密直输", R.drawable.ic_tb_private) {
                showBodyPanel(BodyPanel.PRIVATE_PHRASES)
            },
            MenuSpec(ToolbarCatalog.ID_VOICE_PANEL, "大屏语音", R.drawable.ic_tb_voice_panel) {
                pendingVoiceForTranslate = false
                openVoicePanelAndListen(autoStart = true)
            },
            MenuSpec(ToolbarCatalog.ID_TRADITIONAL, "繁体输入", R.drawable.ic_tb_traditional) {
                toggleTraditionalInputMode()
            },
            MenuSpec(ToolbarCatalog.ID_NUMPAD, "数字键盘", R.drawable.ic_tb_keyboard) {
                resetComposing(commitRaw = true)
                showBodyPanel(BodyPanel.NUMPAD)
            },
            MenuSpec(ToolbarCatalog.ID_EMOJI, "全量表情", R.drawable.ic_tb_emoji) {
                resetComposing(commitRaw = true)
                showBodyPanel(BodyPanel.EMOJI)
            },
            MenuSpec(ToolbarCatalog.ID_SHRED, "粉碎系统板", R.drawable.ic_tb_shred) {
                val ok = ClipboardShredder.shred(this)
                flashStatus(
                    if (ok) "系统剪贴板已覆写粉碎" else "清空失败",
                    if (ok) currentTheme.statusWarnText else currentTheme.statusDangerText
                )
                showBodyPanel(BodyPanel.QWERTY)
            },
            MenuSpec(ToolbarCatalog.ID_SETTINGS, "更多设置", R.drawable.ic_tb_settings) {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
        )

        val cols = 4
        for (r in 0 until 3) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            }
            for (c in 0 until cols) {
                val spec = specs[r * cols + c]
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    background = keyBg(currentTheme.overlayBg, currentTheme.keyPressedBg, 10)
                    isClickable = true
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        1f
                    ).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
                    setOnClickListener { spec.onClick() }
                }

                val iconView = ImageView(this).apply {
                    setImageResource(spec.iconRes)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                        bottomMargin = dp(4)
                    }
                }
                val labelView = TextView(this).apply {
                    text = spec.label
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }

                cell.addView(iconView)
                cell.addView(labelView)
                moreToolsTiles.add(GridTileView(spec.id, cell, iconView, labelView))
                rowLayout.addView(cell)
            }
            moreToolsOverlay.addView(rowLayout)
        }
        refreshMoreToolsGridVisuals()
    }

    private fun refreshMoreToolsGridVisuals() {
        if (!::moreToolsOverlay.isInitialized) return
        val t = currentTheme
        moreToolsOverlay.setBackgroundColor(Color.parseColor(t.overlayBg))
        val normalColor = Color.parseColor(t.keyText)
        val activeColor = Color.parseColor(if (t.isLight) t.accentBg else t.statusPinyinText)

        for (tile in moreToolsTiles) {
            val isHighlighted = (tile.id == ToolbarCatalog.ID_TRADITIONAL && isTraditionalInput) ||
                tile.id == "customize_toolbar"
            val tint = if (isHighlighted) activeColor else normalColor
            tile.icon.setColorFilter(tint, PorterDuff.Mode.SRC_IN)
            tile.label.setTextColor(tint)
            tile.label.text = if (tile.id == ToolbarCatalog.ID_TRADITIONAL && isTraditionalInput) {
                "繁体输入(开)"
            } else if (tile.id == ToolbarCatalog.ID_TRADITIONAL) {
                "繁体输入"
            } else {
                tile.label.text
            }
            tile.container.background = keyBg(
                if (tile.id == ToolbarCatalog.ID_TRADITIONAL && isTraditionalInput) t.candidateBarBg else t.overlayBg,
                t.keyPressedBg,
                10
            )
        }
    }

    // ==================== 3. 定制工具栏编辑面板 ====================

    private fun buildToolbarCustomizeOverlay() {
        toolbarCustomizeOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(28)
            ).apply { bottomMargin = dp(3) }
        }
        tbCustTitle = TextView(this).apply {
            text = "定制工具栏（自由放入/移出与调序）"
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(currentTheme.statusPinyinText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        tbCustResetBtn = makeMiniPill("默认", currentTheme.funcKeyBg) {
            saveAndApplyToolbarIds(ToolbarCatalog.DEFAULT_IDS)
            renderToolbarCustomizeList()
            flashStatus("工具栏已恢复默认配置", currentTheme.statusNormalText)
        }
        tbCustDoneBtn = makeMiniPill("完成", currentTheme.secondaryAccentBg) {
            showBodyPanel(BodyPanel.MORE_TOOLS)
        }
        headerRow.addView(tbCustTitle)
        headerRow.addView(tbCustResetBtn)
        headerRow.addView(tbCustDoneBtn)
        toolbarCustomizeOverlay.addView(headerRow)

        tbCustListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(tbCustListContainer)
        }
        toolbarCustomizeOverlay.addView(scroll)
    }

    private fun saveAndApplyToolbarIds(newIds: List<String>) {
        val sanitized = ToolbarCatalog.sanitize(newIds)
        enabledToolbarIds = sanitized
        val cur = CryptoStore.loadSettings(this)
        CryptoStore.saveSettings(this, cur.copy(toolbarIds = sanitized))
        rebuildDynamicToolbarIcons()
    }

    private fun renderToolbarCustomizeList() {
        if (!::tbCustListContainer.isInitialized) return
        val t = currentTheme
        tbCustListContainer.removeAllViews()

        val orderedEnabled = enabledToolbarIds.mapNotNull { ToolbarCatalog.byId(it) }
        val disabled = ToolbarCatalog.ALL.filter { it.id !in enabledToolbarIds }
        val displayList = orderedEnabled + disabled

        for (tool in displayList) {
            val posInToolbar = enabledToolbarIds.indexOf(tool.id)
            val isEnabled = posInToolbar >= 0

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(if (isEnabled) t.keyNormalBg else t.candidateBarBg, 7)
                setPadding(dp(8), dp(4), dp(6), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
            }

            val iconView = ImageView(this).apply {
                setImageResource(tool.iconRes)
                setColorFilter(
                    Color.parseColor(if (isEnabled) t.statusPinyinText else t.idleHintText),
                    PorterDuff.Mode.SRC_IN
                )
                layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginEnd = dp(8) }
            }

            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = if (isEnabled) "${posInToolbar + 1}. ${tool.label}" else tool.label
                textSize = 13f
                typeface = if (isEnabled) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(Color.parseColor(if (isEnabled) t.keyText else t.idleHintText))
                maxLines = 1
            })
            textCol.addView(TextView(this).apply {
                text = tool.desc
                textSize = 10.5f
                setTextColor(Color.parseColor(t.idleHintText))
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })

            row.addView(iconView)
            row.addView(textCol)

            if (isEnabled) {
                if (posInToolbar > 0) {
                    row.addView(makeMiniPill("←", t.funcKeyBg) {
                        val mutable = enabledToolbarIds.toMutableList()
                        val item = mutable.removeAt(posInToolbar)
                        mutable.add(posInToolbar - 1, item)
                        saveAndApplyToolbarIds(mutable)
                        renderToolbarCustomizeList()
                    })
                }
                if (posInToolbar < enabledToolbarIds.lastIndex) {
                    row.addView(makeMiniPill("→", t.funcKeyBg) {
                        val mutable = enabledToolbarIds.toMutableList()
                        val item = mutable.removeAt(posInToolbar)
                        mutable.add(posInToolbar + 1, item)
                        saveAndApplyToolbarIds(mutable)
                        renderToolbarCustomizeList()
                    })
                }
                row.addView(makeMiniPill("移出", t.toolbarShredBg) {
                    if (enabledToolbarIds.size <= 1) {
                        flashStatus("工具栏至少保留 1 个图标", t.statusWarnText)
                        return@makeMiniPill
                    }
                    val mutable = enabledToolbarIds.toMutableList()
                    mutable.remove(tool.id)
                    saveAndApplyToolbarIds(mutable)
                    renderToolbarCustomizeList()
                })
            } else {
                row.addView(makeMiniPill("＋ 放入", t.accentBg) {
                    val mutable = enabledToolbarIds.toMutableList()
                    mutable.add(tool.id)
                    saveAndApplyToolbarIds(mutable)
                    renderToolbarCustomizeList()
                })
            }

            tbCustListContainer.addView(row)
        }
    }

    // ==================== 4. 需求3：分栏式拼音候选词面板 ====================

    private fun buildPinyinExpandedOverlay() {
        // 顶部拼音条（置于 topBarFrame 内与候选栏同排原位切换，展开大候选框时零高度跳变、零闪动）
        pyExpTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            setPadding(dp(8), dp(2), dp(6), dp(2))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        pyExpComposingView = TextView(this).apply {
            text = "▎"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(Color.parseColor(currentTheme.keyText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        attachComposingCursorTap(pyExpComposingView)

        pyExpCursorLeftBtn = makeCompactPill("◀", currentTheme.funcKeyBg, currentTheme.funcKeyText, 24) {
            moveComposingCursor(-1)
        }
        pyExpCursorRightBtn = makeCompactPill("▶", currentTheme.funcKeyBg, currentTheme.funcKeyText, 24) {
            moveComposingCursor(1)
        }

        pyExpTopBar.addView(pyExpComposingView)
        pyExpTopBar.addView(pyExpCursorLeftBtn)
        pyExpTopBar.addView(pyExpCursorRightBtn)

        // 全高百度风格展开候选主框（占满原工具栏 + 键盘全部 256dp 高度）
        pinyinExpandedOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            setPadding(dp(2), dp(2), dp(2), dp(2))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 左侧栏：窄而清晰的拼音拆分提示（如 zhu、zh、z、shi、shu）
        pyExpLeftHintContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(1), dp(2), dp(1), dp(2))
        }
        pyExpLeftHintScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            background = roundedBg(currentTheme.candidateBarBg, 8)
            layoutParams = LinearLayout.LayoutParams(
                dp(48),
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply { marginEnd = dp(4) }
            addView(pyExpLeftHintContainer)
        }
        pinyinExpandedOverlay.addView(pyExpLeftHintScroll)

        // 中间栏：百度风格一体大白板容器，5行宽敞排版，长词自动跨列绝不出现省略号“...”
        pyExpGridCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(currentTheme.keyNormalBg, 8)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                1f
            ).apply { marginEnd = dp(4) }
        }
        pyExpGridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        pyExpGridCard.addView(pyExpGridContainer)
        pinyinExpandedOverlay.addView(pyExpGridCard)

        // 右侧栏：5 个高大舒展的独立快捷编辑按钮（返回 / 删除 / 上翻页 / 下翻页 / 重输）
        val rightCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                dp(52),
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        pyExpReturnBtn = makeExpandedRightBtn("返回", 13.5f) {
            expandedSelectedSyllable = null
            showBodyPanel(BodyPanel.QWERTY)
        }
        pyExpDelBtn = makeExpandedRightBtn("⌫", 16f, onClick = null)
        attachRepeatDeleteTouch(pyExpDelBtn)

        pyExpPrevPageBtn = makeExpandedRightBtn("∧", 16.5f) {
            if (expandedPageIndex > 0) {
                expandedPageIndex--
                renderExpandedGridPage()
            }
        }
        pyExpNextPageBtn = makeExpandedRightBtn("∨", 16.5f) {
            if (expandedPageIndex + 1 < expandedPageStarts.size) {
                expandedPageIndex++
                renderExpandedGridPage()
            }
        }
        pyExpResetBtn = makeExpandedRightBtn("重输", 13.5f) {
            clearComposingAndReset()
        }

        rightCol.addView(pyExpReturnBtn)
        rightCol.addView(pyExpDelBtn)
        rightCol.addView(pyExpPrevPageBtn)
        rightCol.addView(pyExpNextPageBtn)
        rightCol.addView(pyExpResetBtn)
        pinyinExpandedOverlay.addView(rightCol)
    }

    private fun makeExpandedRightBtn(label: String, textDp: Float, onClick: (() -> Unit)? = null): Button {
        val t = currentTheme
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, textDp)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(t.funcKeyText))
            background = keyBg(t.funcKeyBg, t.funcKeyPressedBg, 7)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { setMargins(0, dp(2), 0, dp(2)) }
            if (onClick != null) {
                setOnClickListener { onClick() }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachComposingCursorTap(tv: TextView) {
        tv.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                val pyLen = composingPinyin.length
                if (pyLen > 0 && view.width > 0) {
                    val layout = tv.layout
                    val tappedOffset = if (layout != null) {
                        val line = layout.getLineForVertical(event.y.toInt().coerceAtLeast(0))
                        layout.getOffsetForHorizontal(line, (event.x - tv.paddingLeft).coerceAtLeast(0f))
                    } else {
                        ((event.x / view.width) * tv.text.length).toInt()
                    }
                    // 把点击字符位置映射回纯净 composingPinyin 索引（跳过前词前缀与撇号）
                    val prefixLen = if (sessionCommittedPrefix.isNotEmpty()) sessionCommittedPrefix.length + 1 else 0
                    val formatted = pinyinEngine.formatComposingWithCursor(composingPinyin.toString(), composingCursorPos)
                    val relOffset = (tappedOffset - prefixLen).coerceIn(0, formatted.length)
                    var rawPos = 0
                    for (i in 0 until relOffset) {
                        val ch = formatted[i]
                        if (ch in 'a'..'z') rawPos++
                    }
                    composingCursorPos = rawPos.coerceIn(0, pyLen)
                    refreshExpandedTopBar()
                }
            }
            true
        }
    }

    private fun moveComposingCursor(delta: Int) {
        if (composingPinyin.isNotEmpty()) {
            composingCursorPos = (composingCursorPos + delta).coerceIn(0, composingPinyin.length)
            refreshExpandedTopBar()
        } else {
            CursorController.moveHorizontal(currentInputConnection, delta, selectMode = false)
        }
    }

    private fun openPinyinExpandedPanel() {
        if (composingPinyin.isEmpty()) return
        expandedSelectedSyllable = null
        expandedPageIndex = 0
        // 展开前用当前内存中的候选词立即同帧预渲染，彻底消除异步查库期间的白屏/闪动
        val rawPy = composingPinyin.toString()
        expandedSyllableHints = pinyinEngine.generateSyllableHints(rawPy, 10)
        if (activePinyinCandidates.isNotEmpty()) {
            expandedCandidates = activePinyinCandidates
            expandedPageStarts = computeExpandedPageStarts(activePinyinCandidates)
        }
        refreshExpandedTopBar()
        renderExpandedLeftHints()
        renderExpandedGridPage()
        showBodyPanel(BodyPanel.PINYIN_EXPANDED)
        refreshExpandedPinyinDataAsync()
    }

    private fun refreshExpandedTopBar() {
        if (!::pyExpComposingView.isInitialized) return
        val t = currentTheme
        val formattedPy = pinyinEngine.formatComposingWithCursor(composingPinyin.toString(), composingCursorPos)
        val ssb = SpannableStringBuilder()
        if (sessionCommittedPrefix.isNotEmpty()) {
            val start = ssb.length
            ssb.append(sessionCommittedPrefix)
            ssb.setSpan(
                ForegroundColorSpan(Color.parseColor(if (t.isLight) t.accentBg else t.statusPinyinText)),
                start,
                ssb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            ssb.append('\'')
        }
        ssb.append(formattedPy)
        pyExpComposingView.text = ssb
    }

    private fun refreshExpandedPinyinDataAsync() {
        val rawPy = composingPinyin.toString()
        if (rawPy.isEmpty()) {
            expandedCandidates = emptyList()
            expandedSyllableHints = emptyList()
            if (activePanel == BodyPanel.PINYIN_EXPANDED) {
                showBodyPanel(BodyPanel.QWERTY)
            }
            return
        }
        val filterSyl = expandedSelectedSyllable
        val queryInput = if (!filterSyl.isNullOrEmpty()) filterSyl else rawPy
        refreshExpandedTopBar()

        val formattedHost = pinyinEngine.segmentSyllables(rawPy).joinToString("'")
        val ctxBefore = if (!isSensitiveLocked) {
            val hostBefore = currentInputConnection?.getTextBeforeCursor(12, 0)?.toString().orEmpty()
            val stripped = if (formattedHost.isNotEmpty() && hostBefore.endsWith(formattedHost)) {
                hostBefore.dropLast(formattedHost.length)
            } else {
                hostBefore
            }
            if (stripped.isNotEmpty()) stripped else lastCommittedWord.orEmpty()
        } else {
            ""
        }

        safeExecute(pinyinExecutor) {
            val hints = pinyinEngine.generateSyllableHints(rawPy, 10)
            val scorer: ((String, String) -> Int)? = if (!isSensitiveLocked) {
                { prev, cand -> predictEngine.scoreTransition(prev, cand) }
            } else {
                null
            }
            val list = pinyinEngine.query(queryInput, EXPANDED_QUERY_LIMIT, ctxBefore, scorer)
            val pageStarts = computeExpandedPageStarts(list)
            uiHandler.post {
                if (composingPinyin.toString() != rawPy) return@post
                expandedSyllableHints = hints
                expandedCandidates = list
                expandedPageStarts = pageStarts
                if (expandedPageIndex >= pageStarts.size) expandedPageIndex = 0
                renderExpandedLeftHints()
                renderExpandedGridPage()
            }
        }
    }

    /**
     * 按词长自适应分配每格占用的列宽单元（4 列/行 × 5 行/页）：
     * - 1~3 字词占 1 格（每行 4 词，宽敞清晰无省略号）
     * - 4~6 字词占 2 格（每行 2 词，完整展示四字/六字词绝不截断）
     * - 7 字及以上长短语占 4 格（整行展示）
     */
    private fun expandedSpanForWord(word: String): Int {
        return when {
            word.length <= 3 -> 1
            word.length <= 6 -> 2
            else -> EXPANDED_COLS
        }
    }

    private fun computeExpandedPageStarts(list: List<PinyinCandidate>): List<Int> {
        if (list.isEmpty()) return listOf(0)
        val starts = ArrayList<Int>()
        var idx = 0
        while (idx < list.size) {
            starts.add(idx)
            var rowCount = 0
            while (rowCount < EXPANDED_ROWS && idx < list.size) {
                var usedCols = 0
                while (idx < list.size) {
                    val span = expandedSpanForWord(list[idx].text)
                    if (usedCols > 0 && usedCols + span > EXPANDED_COLS) break
                    usedCols += span
                    idx++
                    if (usedCols >= EXPANDED_COLS) break
                }
                rowCount++
            }
        }
        return starts
    }

    private fun renderExpandedLeftHints() {
        if (!::pyExpLeftHintContainer.isInitialized) return
        val t = currentTheme
        pyExpLeftHintContainer.removeAllViews()
        for (syl in expandedSyllableHints) {
            val selected = syl == expandedSelectedSyllable
            val tv = TextView(this).apply {
                text = syl
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13.5f)
                includeFontPadding = false
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(if (selected) t.accentText else t.funcKeyText))
                background = keyBg(
                    if (selected) t.accentBg else t.candidateBarBg,
                    t.keyPressedBg,
                    6
                )
                setPadding(dp(2), dp(4), dp(2), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(46)
                ).apply { setMargins(dp(1), dp(1), dp(1), dp(1)) }
                setOnClickListener {
                    expandedSelectedSyllable = if (expandedSelectedSyllable == syl) null else syl
                    expandedPageIndex = 0
                    refreshExpandedPinyinDataAsync()
                }
            }
            pyExpLeftHintContainer.addView(tv)
        }
    }

    private fun renderExpandedGridPage() {
        if (!::pyExpGridContainer.isInitialized) return
        val t = currentTheme
        val total = expandedCandidates.size
        val totalPages = maxOf(1, expandedPageStarts.size)
        val safePage = expandedPageIndex.coerceIn(0, totalPages - 1)
        expandedPageIndex = safePage

        pyExpGridContainer.removeAllViews()
        var idx = if (safePage < expandedPageStarts.size) expandedPageStarts[safePage] else 0
        val dividerColor = Color.parseColor(if (t.isLight) "#E2E8F0" else "#2A3140")

        for (r in 0 until EXPANDED_ROWS) {
            if (r > 0) {
                pyExpGridContainer.addView(View(this).apply {
                    setBackgroundColor(dividerColor)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1).apply {
                        setMargins(dp(6), 0, dp(6), 0)
                    }
                })
            }
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            var usedCols = 0
            while (idx < total && usedCols < EXPANDED_COLS) {
                val candIdx = idx
                val word = maybeConvertOutputText(expandedCandidates[candIdx].text)
                val span = expandedSpanForWord(word)
                if (usedCols > 0 && usedCols + span > EXPANDED_COLS) break

                val cell = TextView(this).apply {
                    text = word
                    val sizeDp = when {
                        word.length <= 2 -> 16f
                        word.length == 3 -> 14.5f
                        word.length <= 5 -> 14f
                        else -> 13f
                    }
                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp)
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(Color.parseColor(t.keyText))
                    background = keyBg(t.keyNormalBg, t.keyPressedBg, 6)
                    setPadding(dp(3), 0, dp(3), 0)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, span.toFloat())
                    setOnClickListener {
                        onExpandedCandidateCellClick(candIdx)
                    }
                }
                rowLayout.addView(cell)
                usedCols += span
                idx++
            }
            if (usedCols < EXPANDED_COLS) {
                rowLayout.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (EXPANDED_COLS - usedCols).toFloat()
                    )
                })
            }
            pyExpGridContainer.addView(rowLayout)
        }

        val canPrev = safePage > 0
        val canNext = safePage + 1 < totalPages
        pyExpPrevPageBtn.isEnabled = canPrev
        pyExpPrevPageBtn.alpha = if (canPrev) 1.0f else 0.35f
        pyExpNextPageBtn.isEnabled = canNext
        pyExpNextPageBtn.alpha = if (canNext) 1.0f else 0.35f
    }

    private fun onExpandedCandidateCellClick(dataIdx: Int) {
        if (dataIdx !in expandedCandidates.indices) return
        val cand = expandedCandidates[dataIdx]

        // 如果当前是通过左侧某个音节筛选出的单字/词，优先精准消费首音节长度（兼容平翘舌/前后鼻音模糊筛选，绝不遗留残字）
        val adjustedCand = if (!expandedSelectedSyllable.isNullOrEmpty()) {
            val syl = expandedSelectedSyllable!!
            val raw = composingPinyin.toString()
            val segs = pinyinEngine.segmentSyllables(raw)
            val firstSeg = segs.firstOrNull().orEmpty()
            val consume = when {
                raw.startsWith(syl) -> syl.length
                firstSeg.isNotEmpty() && (
                    firstSeg.startsWith(syl) || syl.startsWith(firstSeg) ||
                        firstSeg.take(1) == syl.take(1) ||
                        (firstSeg.startsWith("zh") && syl.startsWith("sh")) ||
                        (firstSeg.startsWith("sh") && syl.startsWith("zh")) ||
                        (firstSeg.startsWith("zh") && syl.startsWith("ch")) ||
                        (firstSeg.startsWith("ch") && syl.startsWith("zh")) ||
                        (firstSeg.startsWith("n") && syl.startsWith("l")) ||
                        (firstSeg.startsWith("l") && syl.startsWith("n"))
                    ) -> firstSeg.length
                else -> minOf(cand.consumedLen, raw.length)
            }
            cand.copy(consumedLen = consume)
        } else {
            cand
        }

        expandedSelectedSyllable = null
        expandedPageIndex = 0
        commitPinyinCandidate(adjustedCand, fromExpandedPanel = true)
    }

    private fun clearComposingAndReset() {
        currentInputConnection?.setComposingText("", 1)
        currentInputConnection?.finishComposingText()
        composingPinyin.clear()
        composingCursorPos = 0
        activePinyinCandidates = emptyList()
        expandedCandidates = emptyList()
        expandedSelectedSyllable = null
        expandedPageIndex = 0
        sessionCommittedPrefix = ""
        showBodyPanel(BodyPanel.QWERTY)
        showIdleStatusView()
        flashStatus("已清空，可重新输入", currentTheme.statusNormalText)
    }

    // ==================== 5. 候选词条 / 展开触发按钮 / 状态速览条 ====================

    private fun buildCandidateAndStatusBar() {
        topCandidateSlot = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(36)
            )
        }

        topBarFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { bottomMargin = dp(3) }
        }

        // 层 1：工具栏（默认显示）
        topBarFrame.addView(iconToolbar)

        // 层 2A：打字时的拼音候选栏（放在 topBarFrame 内，与工具栏列在同一行，零多余双层条）
        candidateRowWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            setPadding(dp(2), 0, dp(2), 0)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        candidateContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        initCandidatePool()

        candidateScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            addView(candidateContainer)
        }

        candidateExpandBtn = Button(this).apply {
            text = "∨"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            isAllCaps = false
            setTextColor(Color.parseColor(currentTheme.funcKeyText))
            background = keyBg(currentTheme.funcKeyBg, currentTheme.funcKeyPressedBg, 6)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(30)).apply {
                setMargins(dp(3), 0, dp(2), 0)
            }
            setOnClickListener {
                if (activePanel == BodyPanel.PINYIN_EXPANDED) {
                    showBodyPanel(BodyPanel.QWERTY)
                } else {
                    openPinyinExpandedPanel()
                }
            }
        }

        candidateRowWrapper.addView(candidateScroll)
        candidateRowWrapper.addView(candidateExpandBtn)

        // 层 2B：打完字后的上下文联想栏（移入 topBarFrame 与工具栏同排，点 ✕ 秒切回工具栏，绝不顶起屏幕）
        predictionRowWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            setPadding(dp(2), 0, dp(2), 0)
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        predictionContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        initPredictionPool()

        predictionScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            addView(predictionContainer)
        }

        candDismissBtn = Button(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            isAllCaps = false
            setTextColor(Color.parseColor(currentTheme.funcKeyText))
            background = keyBg(currentTheme.rootBg, currentTheme.funcKeyBg, 6)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(30)).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            setOnClickListener {
                showIdleStatusView()
            }
        }

        predictionRowWrapper.addView(predictionScroll)
        predictionRowWrapper.addView(candDismissBtn)

        // 层 3：瞬时状态/录音进度浮层（平时隐藏，仅录音或操作反馈时短时浮现）
        transientStatusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.candidateBarBg))
            setPadding(dp(10), dp(2), dp(6), dp(2))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setOnClickListener {
                if (!voiceRecorder.isActive() && !isTranscribing) {
                    hideTransientStatus()
                }
            }
        }

        statusView = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.parseColor(currentTheme.statusNormalText))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        statusStopVoiceBtn = makeMiniPill("停止", "#DC2626") {
            if (voiceRecorder.isActive()) {
                finishVoiceAndTranscribe()
            }
        }.apply {
            visibility = View.GONE
        }

        transientStatusRow.addView(statusView)
        transientStatusRow.addView(statusStopVoiceBtn)
        topBarFrame.addView(transientStatusRow)

        // 层 4：谷歌风格表情搜索输入栏（圆形← + 圆角搜索胶囊 🔍 关键词 + ✕ 清除）
        emojiSearchHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            setPadding(dp(8), dp(3), dp(8), dp(3))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        emojiSearchBackBtn = Button(this).apply {
            text = "←"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(currentTheme.keyText))
            background = keyBg(currentTheme.keyNormalBg, currentTheme.keyPressedBg, 17)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginEnd = dp(6) }
            setOnClickListener {
                exitEmojiSearchMode(showIdle = false)
                showBodyPanel(BodyPanel.EMOJI)
            }
        }

        emojiSearchPillBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(currentTheme.keyNormalBg, 17)
            setPadding(dp(10), 0, dp(4), 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f)
        }

        emojiSearchQueryText = TextView(this).apply {
            text = "🔍 搜索表情符号"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
            setTextColor(Color.parseColor(currentTheme.idleHintText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        emojiSearchClearBtn = Button(this).apply {
            text = "✕"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(currentTheme.idleHintText))
            background = keyBg(currentTheme.keyNormalBg, currentTheme.keyPressedBg, 14)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
            setOnClickListener {
                if (emojiSearchQuery.isNotEmpty()) {
                    emojiSearchQuery.clear()
                    emojiSearchTopZh = ""
                    updateEmojiSearchResultsAsync()
                } else {
                    exitEmojiSearchMode(showIdle = true)
                }
            }
        }

        emojiSearchPillBox.addView(emojiSearchQueryText)
        emojiSearchPillBox.addView(emojiSearchClearBtn)
        emojiSearchHeaderRow.addView(emojiSearchBackBtn)
        emojiSearchHeaderRow.addView(emojiSearchPillBox)
    }

    private fun buildEmojiSearchResultBar() {
        emojiSearchResultContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        emojiSearchResultPool.clear()
        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val idx = i
            val tv = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 22f)
                includeFontPadding = false
                gravity = Gravity.CENTER
                visibility = View.GONE
                background = keyBg(currentTheme.candidateBarBg, currentTheme.keyPressedBg, 8)
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(34)).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    if (idx in activeEmojiSearchResults.indices) {
                        commitEmojiAndRecord(activeEmojiSearchResults[idx].emoji)
                        clearEmojiSearchTextKeepResults()
                    }
                }
            }
            emojiSearchResultPool.add(tv)
            emojiSearchResultContainer.addView(tv)
        }

        emojiSearchResultBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor(currentTheme.candidateBarBg))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addView(emojiSearchResultContainer)
        }
    }

    private fun initCandidatePool() {
        candidateContainer.removeAllViews()
        candidatePool.clear()

        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val idx = i
            val chip = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(currentTheme.candidateNormalText))
                background = keyBg(currentTheme.candidateNormalBg, currentTheme.candidatePressedBg, 8)
                setPadding(dp(11), dp(3), dp(11), dp(3))
                minHeight = dp(30)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(30)
                ).apply { setMargins(dp(3), 0, dp(3), 0) }
                setOnClickListener {
                    onCandidateChipClicked(idx)
                }
            }
            candidatePool.add(chip)
            candidateContainer.addView(chip)
        }
    }

    private fun initPredictionPool() {
        predictionContainer.removeAllViews()
        predictionPool.clear()

        for (i in 0 until PREDICTION_POOL_SIZE) {
            val idx = i
            val chip = TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(currentTheme.candidateNormalText))
                background = keyBg(currentTheme.candidateNormalBg, currentTheme.candidatePressedBg, 8)
                setPadding(dp(11), dp(3), dp(11), dp(3))
                minHeight = dp(30)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(30)
                ).apply { setMargins(dp(3), 0, dp(3), 0) }
                setOnClickListener {
                    onPredictionChipClicked(idx)
                }
            }
            predictionPool.add(chip)
            predictionContainer.addView(chip)
        }
    }

    private fun onPredictionChipClicked(index: Int) {
        if (index !in activePredictionWords.indices) return
        val rawWord = activePredictionWords[index]
        val outWord = maybeConvertOutputText(rawWord)
        val ic = currentInputConnection ?: return
        val prev = lastCommittedWord
        commitSmartPrediction(ic, outWord)
        if (!isSensitiveLocked) {
            val cleanLearn = rawWord.trimEnd('？', '?', '！', '!', '。', '，', ',', '.')
            if (cleanLearn.isNotEmpty()) {
                safeExecute(pinyinExecutor) {
                    CryptoStore.recordUserWord(applicationContext, cleanLearn)
                    pinyinEngine.reloadUserFreq()
                }
            }
            if (!prev.isNullOrEmpty() && rawWord != prev) {
                safeExecute(predictExecutor) {
                    CryptoStore.recordUserBigram(applicationContext, prev, rawWord)
                    predictEngine.recordLearnedBigramInMemory(prev, rawWord)
                }
            }
        }
        val endsSentence = rawWord.endsWith("？") || rawWord.endsWith("?") ||
            rawWord.endsWith("！") || rawWord.endsWith("!") || rawWord.endsWith("。")
        lastCommittedWord = rawWord.trimEnd('？', '?', '！', '!', '。', '，', ',', '.').ifEmpty { rawWord }
        if (endsSentence) {
            showIdleStatusView()
        } else {
            refreshPredictionsAsync(lastCommittedWord)
        }
    }

    private fun onCandidateChipClicked(index: Int) {
        if (isEmojiSearchMode) {
            if (index == 0) {
                exitEmojiSearchMode(showIdle = true)
                return
            }
            val emIdx = index - 1
            if (emIdx in activeEmojiSearchResults.indices) {
                commitEmojiAndRecord(activeEmojiSearchResults[emIdx].emoji)
            }
            return
        }

        if (showingPinyinMode) {
            if (activePinyinCandidates.isEmpty()) {
                if (index == 0 && composingPinyin.isNotEmpty()) {
                    resetComposing(commitRaw = true)
                    showIdleStatusView()
                }
                return
            }
            if (index in activePinyinCandidates.indices) {
                commitPinyinCandidate(activePinyinCandidates[index], fromExpandedPanel = false)
            }
        } else {
            if (index in activePredictionWords.indices) {
                val rawWord = activePredictionWords[index]
                val outWord = maybeConvertOutputText(rawWord)
                val ic = currentInputConnection ?: return
                val prev = lastCommittedWord
                commitSmartPrediction(ic, outWord)
                if (!isSensitiveLocked) {
                    val cleanLearn = rawWord.trimEnd('？', '?', '！', '!', '。', '，', ',', '.')
                    if (cleanLearn.isNotEmpty()) {
                        safeExecute(pinyinExecutor) {
                            CryptoStore.recordUserWord(applicationContext, cleanLearn)
                            pinyinEngine.reloadUserFreq()
                        }
                    }
                    if (!prev.isNullOrEmpty() && rawWord != prev) {
                        safeExecute(predictExecutor) {
                            CryptoStore.recordUserBigram(applicationContext, prev, rawWord)
                            predictEngine.recordLearnedBigramInMemory(prev, rawWord)
                        }
                    }
                }
                lastCommittedWord = rawWord.trimEnd('？', '?', '！', '!', '。', '，', ',', '.').ifEmpty { rawWord }
                refreshPredictionsAsync(lastCommittedWord)
            }
        }
    }

    /**
     * 智能聊天联想上屏防重复处理：
     * - 若前文是「怎么了」，点击「怎么了？」只补齐「？」（避免出现「怎么了怎么了？」）
     * - 若前文是「怎么了」，点击「你怎么了？」自动替换末尾「怎么了」为「你怎么了？」
     * - 其余正常续写（如「怎么回事？」「发生什么事情了？」「呀」）直接衔接上屏
     */
    private fun commitSmartPrediction(ic: android.view.inputmethod.InputConnection, outWord: String) {
        val before = ic.getTextBeforeCursor(10, 0)?.toString().orEmpty()
        val trailingAnchor = extractTrailingCjkShort(before)
        if (trailingAnchor.length >= 2) {
            val outCore = outWord.trimEnd('？', '?', '！', '!', '。', '，', ',', '.')
            when {
                outWord.startsWith(trailingAnchor) && outWord.length > trailingAnchor.length -> {
                    ic.commitText(outWord.substring(trailingAnchor.length), 1)
                    return
                }
                outCore.endsWith(trailingAnchor) && outCore.length > trailingAnchor.length -> {
                    ic.deleteSurroundingText(trailingAnchor.length, 0)
                    ic.commitText(outWord, 1)
                    return
                }
            }
        }
        ic.commitText(outWord, 1)
    }

    private fun extractTrailingCjkShort(text: String): String {
        val trimmed = text.trimEnd()
        var start = trimmed.length
        while (start > 0 && trimmed[start - 1] in '\u4e00'..'\u9fff' && (trimmed.length - start) < 6) {
            start--
        }
        return trimmed.substring(start)
    }

    // ==================== 6. 统一切换主体覆盖面板（零闪烁） ====================

    private fun showBodyPanel(panel: BodyPanel) {
        activePanel = panel
        if (!::keyboardRowsContainer.isInitialized) return

        // 所有面板严格锁死同一主体高度(212dp)，且 topBarFrame 始终常驻不隐藏：
        // 展开大候选栏、打开剪贴板均实现 0px 窗口高度变化与 0px Insets 跳变，彻底根治闪动
        val isExpandedPinyin = panel == BodyPanel.PINYIN_EXPANDED
        if (::topBarFrame.isInitialized && topBarFrame.visibility != View.VISIBLE) {
            topBarFrame.visibility = View.VISIBLE
        }
        if (::pyExpTopBar.isInitialized) {
            if (isExpandedPinyin) {
                iconToolbar.visibility = View.GONE
                candidateRowWrapper.visibility = View.GONE
                predictionRowWrapper.visibility = View.GONE
                transientStatusRow.visibility = View.GONE
                pyExpTopBar.visibility = View.VISIBLE
            } else {
                pyExpTopBar.visibility = View.GONE
                if (panel == BodyPanel.QWERTY && composingPinyin.isNotEmpty() && !isEmojiSearchMode && !voiceRecorder.isActive() && !isTranscribing) {
                    iconToolbar.visibility = View.GONE
                    predictionRowWrapper.visibility = View.GONE
                    candidateRowWrapper.visibility = View.VISIBLE
                }
            }
        }

        keyboardRowsContainer.visibility = if (panel == BodyPanel.QWERTY) View.VISIBLE else View.INVISIBLE
        pinyinExpandedOverlay.visibility = if (panel == BodyPanel.PINYIN_EXPANDED) View.VISIBLE else View.GONE
        numpadOverlay.visibility = if (panel == BodyPanel.NUMPAD) View.VISIBLE else View.GONE
        symbolPanelOverlay.visibility = if (panel == BodyPanel.SYMBOL) View.VISIBLE else View.GONE
        moreToolsOverlay.visibility = if (panel == BodyPanel.MORE_TOOLS) View.VISIBLE else View.GONE
        toolbarCustomizeOverlay.visibility = if (panel == BodyPanel.TOOLBAR_CUSTOMIZE) View.VISIBLE else View.GONE
        emojiPanelOverlay.visibility = if (panel == BodyPanel.EMOJI) View.VISIBLE else View.GONE
        translateOverlay.visibility = if (panel == BodyPanel.TRANSLATE) View.VISIBLE else View.GONE
        clipboardOverlay.visibility = if (panel == BodyPanel.CLIPBOARD) View.VISIBLE else View.GONE
        cursorEditOverlay.visibility = if (panel == BodyPanel.CURSOR_EDIT) View.VISIBLE else View.GONE
        skinPanelOverlay.visibility = if (panel == BodyPanel.SKIN) View.VISIBLE else View.GONE
        privatePanelOverlay.visibility = if (panel == BodyPanel.PRIVATE_PHRASES) View.VISIBLE else View.GONE
        voicePanelOverlay.visibility = if (panel == BodyPanel.VOICE_PANEL) View.VISIBLE else View.GONE

        if (::candidateExpandBtn.isInitialized) {
            candidateExpandBtn.text = if (panel == BodyPanel.PINYIN_EXPANDED) "∧" else "∨"
        }

        if (panel == BodyPanel.PRIVATE_PHRASES) {
            cachedPhrases = CryptoStore.loadPhrases(this)
            renderPrivatePanelItems()
        } else {
            cachedPhrases = emptyList()
            if (::privatePanelList.isInitialized) privatePanelList.removeAllViews()
        }

        if (panel == BodyPanel.CLIPBOARD) {
            renderClipboardVaultList()
        } else {
            cachedVaultClips = emptyList()
            if (::clipListContainer.isInitialized) clipListContainer.removeAllViews()
        }

        if (panel == BodyPanel.MORE_TOOLS) {
            refreshMoreToolsGridVisuals()
        }
        if (panel == BodyPanel.TOOLBAR_CUSTOMIZE) {
            renderToolbarCustomizeList()
        }
        if (panel == BodyPanel.CURSOR_EDIT) {
            isSelectAllCutReady = false
            hasActiveTextSelection = CursorController.hasActiveSelection(currentInputConnection)
            updateCursorSelectBtnStyle()
            updateSelectAllCutBtnStyle()
            refreshCursorPreview()
        } else {
            isSelectAllCutReady = false
            hasActiveTextSelection = false
            isCursorSelectMode = false
            CursorController.resetAnchor()
            stopCursorRepeat()
        }
        if (panel == BodyPanel.SYMBOL) {
            selectSymbolTab(selectedSymbolTab)
        }
        if (panel == BodyPanel.EMOJI) {
            if (isKaomojiSubMode) renderKaomojiList() else renderEmojiCategory(selectedEmojiCategory)
        }
        if (panel == BodyPanel.SKIN) {
            refreshSkinPanelButtons()
        }
        if (panel != BodyPanel.VOICE_PANEL) {
            updateVoiceVolumeBar(0f)
        }
        if (panel != BodyPanel.QWERTY && panel != BodyPanel.PINYIN_EXPANDED && !isEmojiSearchMode && composingPinyin.isEmpty()) {
            showIdleStatusView()
        }

        updateToolbarIconTints()
        updateVoicePanelControls()
        refreshStatusBar()
    }

    // ==================== 7. 需求2：安全粘贴默认直出最近一条 + 精准光标编辑面板 ====================

    /**
     * 安全粘贴：绝不弹出总粘贴板选择，直接从内部加密库解密并粘贴最近一次复制的内容；
     * 只有点击工具栏/工具箱里的“剪贴板”才弹出总剪贴板历史。
     */
    private fun performSafePasteLatest() {
        val latest = EncryptedClipboardManager.loadLatest(this)
        if (latest == null || latest.text.isEmpty()) {
            flashStatus("加密剪贴板暂无最近复制内容", currentTheme.statusWarnText)
        } else {
            currentInputConnection?.commitText(latest.text, 1)
            if (activePanel == BodyPanel.CURSOR_EDIT) {
                uiHandler.removeCallbacks(cursorPreviewFallbackRunnable)
                uiHandler.postDelayed(cursorPreviewFallbackRunnable, 40L)
            }
        }
        if (decoyClipboardGuard && !isPasswordLocked && !isVoiceLocked) {
            safeExecute(auxExecutor) {
                if (isPasswordLocked || isVoiceLocked) return@safeExecute
                EncryptedClipboardManager.interceptSystemClipboardIfNeeded(
                    applicationContext,
                    skipCapture = isPasswordLocked || isVoiceLocked
                )
            }
        }
    }

    private fun performShareCurrentText() {
        if (isPasswordLocked) {
            flashStatus("密码框已禁止分享", currentTheme.statusDangerText)
            return
        }
        val ic = currentInputConnection ?: return
        var shareText = try {
            ic.getSelectedText(0)?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        if (shareText.isEmpty()) {
            val et = try {
                ic.getExtractedText(ExtractedTextRequest(), 0)
            } catch (_: Exception) {
                null
            }
            val etText = et?.text?.toString().orEmpty()
            val bounds = CursorController.resolveSelectionBounds(
                etText.length,
                et?.selectionStart ?: -1,
                et?.selectionEnd ?: -1
            )
            shareText = when {
                etText.isNotEmpty() && bounds != null -> etText.substring(bounds.first, bounds.second)
                etText.isNotEmpty() -> etText
                else -> {
                    val before = try { ic.getTextBeforeCursor(2000, 0)?.toString().orEmpty() } catch (_: Exception) { "" }
                    val after = try { ic.getTextAfterCursor(2000, 0)?.toString().orEmpty() } catch (_: Exception) { "" }
                    before + after
                }
            }
        }
        if (shareText.isEmpty()) {
            flashStatus("当前输入框暂无可分享的文字", currentTheme.statusWarnText)
            return
        }
        try {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, shareText)
            }
            val chooser = Intent.createChooser(sendIntent, "分享文本").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(chooser)
        } catch (_: Exception) {
            flashStatus("无法打开系统分享面板", currentTheme.statusDangerText)
        }
    }

    private fun buildCursorEditOverlay() {
        cursorEditOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(5), dp(4), dp(5), dp(4))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        cursorPrimaryBtns.clear()
        cursorFuncBtns.clear()

        fun makeGridSpacer(): View {
            return View(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
            }
        }

        // 已移除顶部实时插入点预览条界面，所有光标定位与编辑功能完整保留
        // 4 行 × 5 列严格等宽等高布局：真四向十字方向键 (↑↓←→) 居中围绕等大的「长按滑控」

        // Row 1: 长按上下左右滑控 | (空) | ↑ | (空) | 全选(按后自动变成剪切)
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        cursorGestureTileBtn = makeCompactCursorBtn("长按上下\n左右滑控", 10f, true, onClick = null).apply {
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 2
            setLineSpacing(dp(1).toFloat(), 1.0f)
            background = keyBg(currentTheme.funcKeyBg, currentTheme.accentBg, 6)
        }
        attachFreeSlideTileTouch(cursorGestureTileBtn, verticalFirst = true)

        val upBtn = makeCompactCursorBtn("↑", 16f, false, onClick = null)
        attachRepeatCursorTouch(upBtn, CursorAction.UP)

        cursorSelectAllCutBtn = makeCompactCursorBtn("全选", 11.5f, true) {
            val canCut = isSelectAllCutReady || hasActiveTextSelection || CursorController.hasActiveSelection(currentInputConnection)
            if (!canCut) {
                currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
                isSelectAllCutReady = true
                hasActiveTextSelection = true
                isCursorSelectMode = false
                updateSelectAllCutBtnStyle()
                updateCursorSelectBtnStyle()
                uiHandler.removeCallbacks(cursorPreviewFallbackRunnable)
                uiHandler.postDelayed(cursorPreviewFallbackRunnable, 35L)
            } else {
                val wholeFallback = isSelectAllCutReady
                performSafeCopyOrCut(isCut = true, allowWholeFallback = wholeFallback)
                isSelectAllCutReady = false
                hasActiveTextSelection = false
                isCursorSelectMode = false
                CursorController.resetAnchor()
                updateSelectAllCutBtnStyle()
                updateCursorSelectBtnStyle()
            }
        }
        cursorPrimaryBtns.add(upBtn)
        row1.addView(cursorGestureTileBtn)
        row1.addView(makeGridSpacer())
        row1.addView(upBtn)
        row1.addView(makeGridSpacer())
        row1.addView(cursorSelectAllCutBtn)
        cursorEditOverlay.addView(row1)

        // Row 2: 长按左右上下滑控 | ← | 选择 | → | 复制
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        cursorGestureHorizTileBtn = makeCompactCursorBtn("长按左右\n上下滑控", 10f, true, onClick = null).apply {
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            maxLines = 2
            setLineSpacing(dp(1).toFloat(), 1.0f)
            background = keyBg(currentTheme.funcKeyBg, currentTheme.accentBg, 6)
        }
        attachFreeSlideTileTouch(cursorGestureHorizTileBtn, verticalFirst = false)

        val leftBtn = makeCompactCursorBtn("←", 16f, false, onClick = null)
        attachRepeatCursorTouch(leftBtn, CursorAction.LEFT)

        cursorSelectToggleBtn = makeCompactCursorBtn("选择", 11.5f, false) {
            isSelectAllCutReady = false
            if (!isCursorSelectMode) {
                isCursorSelectMode = true
                hasActiveTextSelection = CursorController.captureAnchorAndCheckSelection(currentInputConnection)
            } else {
                isCursorSelectMode = false
                CursorController.collapseSelection(currentInputConnection)
                hasActiveTextSelection = false
            }
            updateSelectAllCutBtnStyle()
            updateCursorSelectBtnStyle()
        }

        val rightBtn = makeCompactCursorBtn("→", 16f, false, onClick = null)
        attachRepeatCursorTouch(rightBtn, CursorAction.RIGHT)

        val safeCopyBtn = makeCompactCursorBtn("复制", 11.5f, true) {
            performSafeCopyOrCut(isCut = false)
            CursorController.collapseSelection(currentInputConnection)
            isSelectAllCutReady = false
            hasActiveTextSelection = false
            isCursorSelectMode = false
            CursorController.resetAnchor()
            updateSelectAllCutBtnStyle()
            updateCursorSelectBtnStyle()
        }
        cursorFuncBtns.add(safeCopyBtn)
        cursorPrimaryBtns.addAll(listOf(leftBtn, rightBtn))
        row2.addView(cursorGestureHorizTileBtn)
        row2.addView(leftBtn)
        row2.addView(cursorSelectToggleBtn)
        row2.addView(rightBtn)
        row2.addView(safeCopyBtn)
        cursorEditOverlay.addView(row2)

        // Row 3: 分享 | (空) | ↓ | (空) | 粘贴
        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val shareBtn = makeCompactCursorBtn("分享", 11.5f, true) {
            performShareCurrentText()
        }

        val downBtn = makeCompactCursorBtn("↓", 16f, false, onClick = null)
        attachRepeatCursorTouch(downBtn, CursorAction.DOWN)

        val safePasteBtn = makeCompactCursorBtn("粘贴", 11.5f, true) {
            isSelectAllCutReady = false
            hasActiveTextSelection = false
            isCursorSelectMode = false
            CursorController.resetAnchor()
            updateSelectAllCutBtnStyle()
            updateCursorSelectBtnStyle()
            performSafePasteLatest()
        }
        cursorFuncBtns.addAll(listOf(shareBtn, safePasteBtn))
        cursorPrimaryBtns.add(downBtn)
        row3.addView(shareBtn)
        row3.addView(makeGridSpacer())
        row3.addView(downBtn)
        row3.addView(makeGridSpacer())
        row3.addView(safePasteBtn)
        cursorEditOverlay.addView(row3)

        // Row 4: 返回 | 文首 | (空) | 文尾 | ⌫
        val row4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        cursorBackBtn = makeCompactCursorBtn("返回", 11.5f, true) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        val homeBtn = makeCompactCursorBtn("文首", 11.5f, true) {
            isSelectAllCutReady = false
            CursorController.moveToEdge(currentInputConnection, toEnd = false, selectMode = isCursorSelectMode)
            hasActiveTextSelection = CursorController.hasPendingSelection()
            updateSelectAllCutBtnStyle()
            refreshCursorPreview()
        }
        val endBtn = makeCompactCursorBtn("文尾", 11.5f, true) {
            isSelectAllCutReady = false
            CursorController.moveToEdge(currentInputConnection, toEnd = true, selectMode = isCursorSelectMode)
            hasActiveTextSelection = CursorController.hasPendingSelection()
            updateSelectAllCutBtnStyle()
            refreshCursorPreview()
        }

        cursorDelBtn = makeCompactCursorBtn("⌫", 15f, true, onClick = null)
        attachRepeatDeleteTouch(cursorDelBtn)

        cursorFuncBtns.addAll(listOf(homeBtn, endBtn))
        row4.addView(cursorBackBtn)
        row4.addView(homeBtn)
        row4.addView(makeGridSpacer())
        row4.addView(endBtn)
        row4.addView(cursorDelBtn)
        cursorEditOverlay.addView(row4)
    }

    private fun makeCompactCursorBtn(
        label: String,
        textDp: Float,
        isFunc: Boolean,
        onClick: (() -> Unit)? = null
    ): Button {
        val t = currentTheme
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, textDp)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(if (isFunc) t.funcKeyText else t.keyText))
            background = keyBg(
                if (isFunc) t.funcKeyBg else t.keyNormalBg,
                if (isFunc) t.funcKeyPressedBg else t.keyPressedBg,
                6
            )
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(2), 0, dp(2), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            if (onClick != null) {
                setOnClickListener { onClick() }
            }
        }
    }

    private fun updateCursorSelectBtnStyle() {
        if (!::cursorSelectToggleBtn.isInitialized) return
        val t = currentTheme
        cursorSelectToggleBtn.text = "选择"
        cursorSelectToggleBtn.setTextColor(Color.parseColor(if (isCursorSelectMode) t.accentText else t.keyText))
        cursorSelectToggleBtn.background = keyBg(
            if (isCursorSelectMode) t.accentBg else t.keyNormalBg,
            if (isCursorSelectMode) t.accentPressedBg else t.keyPressedBg,
            6
        )
    }

    private fun updateSelectAllCutBtnStyle() {
        if (!::cursorSelectAllCutBtn.isInitialized) return
        val t = currentTheme
        val showCut = isSelectAllCutReady || hasActiveTextSelection
        val desiredTag = "${t.id}:${if (showCut) 1 else 0}"
        if (cursorSelectAllCutBtn.tag == desiredTag) return
        cursorSelectAllCutBtn.tag = desiredTag
        cursorSelectAllCutBtn.text = if (showCut) "剪切" else "全选"
        cursorSelectAllCutBtn.setTextColor(Color.parseColor(if (showCut) t.accentText else t.funcKeyText))
        cursorSelectAllCutBtn.background = keyBg(
            if (showCut) t.accentBg else t.funcKeyBg,
            t.accentPressedBg,
            6
        )
    }

    private fun refreshCursorPreview(forceSnapshot: Boolean = false) {
        if (activePanel != BodyPanel.CURSOR_EDIT) return
        // 仅在滑控画布开启或显式需要兜底快照时才跨进程读取全文，彻底消除方向键连按/选字卡顿
        if (isGestureSlideActive) {
            updateGesturePadPreview()
            return
        }
        if (forceSnapshot) {
            val snap = CursorController.readSnapshot(currentInputConnection)
            hasActiveTextSelection = if (isSelectAllCutReady) {
                true
            } else {
                snap.selectedLen > 0 || CursorController.hasPendingSelection()
            }
            updateSelectAllCutBtnStyle()
        } else if (!isSelectAllCutReady) {
            updateSelectAllCutBtnStyle()
        }
    }

    private fun executeCursorAction(action: CursorAction) {
        if (isSelectAllCutReady) {
            isSelectAllCutReady = false
        }
        val ic = currentInputConnection
        when (action) {
            CursorAction.LEFT -> CursorController.moveHorizontal(ic, -1, isCursorSelectMode)
            CursorAction.RIGHT -> CursorController.moveHorizontal(ic, 1, isCursorSelectMode)
            CursorAction.UP -> CursorController.moveVertical(ic, down = false, selectMode = isCursorSelectMode)
            CursorAction.DOWN -> CursorController.moveVertical(ic, down = true, selectMode = isCursorSelectMode)
            CursorAction.WORD_LEFT -> CursorController.moveByWord(ic, forward = false, selectMode = isCursorSelectMode)
            CursorAction.WORD_RIGHT -> CursorController.moveByWord(ic, forward = true, selectMode = isCursorSelectMode)
            CursorAction.NONE -> return
        }
        if (action == CursorAction.UP || action == CursorAction.DOWN) {
            if (!isCursorSelectMode) hasActiveTextSelection = false
        } else {
            hasActiveTextSelection = isCursorSelectMode && CursorController.hasPendingSelection()
        }
        updateSelectAllCutBtnStyle()
    }

    private fun stopCursorRepeat() {
        repeatCursorAction = CursorAction.NONE
        uiHandler.removeCallbacks(cursorRepeatRunnable)
        uiHandler.removeCallbacks(cursorPreviewFallbackRunnable)
        uiHandler.removeCallbacks(gestureLongPressRunnable)
        deactivateCursorGesturePad()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachRepeatCursorTouch(btn: Button, action: CursorAction) {
        btn.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    stopCursorRepeat()
                    repeatCursorAction = action
                    executeCursorAction(action)
                    val initialDelay = when (action) {
                        CursorAction.UP, CursorAction.DOWN -> 250L
                        else -> 240L
                    }
                    uiHandler.postDelayed(cursorRepeatRunnable, initialDelay)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    stopCursorRepeat()
                    uiHandler.postDelayed(cursorPreviewFallbackRunnable, 35L)
                    true
                }
                else -> false
            }
        }
    }

    private fun activateCursorGesturePad(rawX: Float, rawY: Float) {
        if (isGestureSlideActive || !::cursorGesturePadView.isInitialized) return
        isGestureSlideActive = true
        gestureLastRawX = rawX
        gestureLastRawY = rawY
        slideSecondaryUnlocked = false
        gestureCarryX = 0f
        gestureCarryY = 0f

        val loc = IntArray(2)
        bodyStack.getLocationOnScreen(loc)
        val localX = (rawX - loc[0]).coerceIn(0f, bodyStack.width.toFloat().coerceAtLeast(1f))
        val localY = (rawY - loc[1]).coerceIn(0f, bodyStack.height.toFloat().coerceAtLeast(1f))

        cursorGesturePadView.visibility = View.VISIBLE
        cursorGesturePadView.bringToFront()
        cursorGesturePadView.startStroke(localX, localY)
        updateGesturePadPreview()
    }

    private fun deactivateCursorGesturePad() {
        isGestureSlideActive = false
        slideSecondaryUnlocked = false
        gestureCarryX = 0f
        gestureCarryY = 0f
        if (::cursorGesturePadView.isInitialized) {
            cursorGesturePadView.clearStroke()
            cursorGesturePadView.visibility = View.GONE
        }
    }

    private fun updateGesturePadPreview() {
        if (!::cursorGesturePadView.isInitialized || !isGestureSlideActive) return
        val snap = CursorController.readSnapshot(currentInputConnection)
        val posInfo = when {
            snap.selectedLen > 0 -> "已选${snap.selectedLen}字"
            snap.totalLen >= 0 -> "${snap.cursorPos}/${snap.totalLen}"
            else -> "滑控中"
        }
        val text = "[$posInfo]  ${snap.beforeSnippet}▎${snap.afterSnippet}"
        cursorGesturePadView.updatePreview(text)
    }

    /**
     * 小图块长按触发全键盘手写式 2D 滑控：
     * - verticalFirst = true（「长按上下左右滑控」）：上下优先响应、过滤横向轻微抖动；横向超过阈值后再平滑联动左右
     * - verticalFirst = false（「长按左右上下滑控」）：左右优先响应、过滤纵向轻微抖动防误跳行；纵向超过阈值后再平滑联动上下
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachFreeSlideTileTouch(tile: Button, verticalFirst: Boolean) {
        val stepX = if (verticalFirst) maxOf(10f, dp(12).toFloat()) else maxOf(9f, dp(11).toFloat())
        val stepY = if (verticalFirst) maxOf(16f, dp(18).toFloat()) else maxOf(20f, dp(24).toFloat())
        val secondaryUnlockX = maxOf(18f, dp(22).toFloat())
        val secondaryUnlockY = maxOf(24f, dp(28).toFloat())
        val dragTriggerDist = dp(6).toFloat()
        val stackLoc = IntArray(2)
        val hintText = if (verticalFirst) {
            "长按「长按上下左右滑控」不松手，上下优先兼顾左右滑动光标"
        } else {
            "长按「长按左右上下滑控」不松手，左右优先兼顾上下滑动光标"
        }

        tile.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    uiHandler.removeCallbacks(gestureLongPressRunnable)
                    gestureVerticalFirst = verticalFirst
                    slideSecondaryUnlocked = false
                    gestureDownRawX = event.rawX
                    gestureDownRawY = event.rawY
                    gestureLastRawX = event.rawX
                    gestureLastRawY = event.rawY
                    gestureCarryX = 0f
                    gestureCarryY = 0f
                    isGestureSlideActive = false
                    // 长按 160ms 自动进入全键盘 2D 滑控模式
                    uiHandler.postDelayed(gestureLongPressRunnable, 160L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isGestureSlideActive) {
                        val moved = kotlin.math.hypot(
                            (event.rawX - gestureDownRawX).toDouble(),
                            (event.rawY - gestureDownRawY).toDouble()
                        )
                        if (moved >= dragTriggerDist) {
                            uiHandler.removeCallbacks(gestureLongPressRunnable)
                            gestureVerticalFirst = verticalFirst
                            activateCursorGesturePad(event.rawX, event.rawY)
                            // 保留触发前的初始轻微位移，并同步更新 lastRaw 避免同一帧重复叠加
                            gestureCarryX = event.rawX - gestureDownRawX
                            gestureCarryY = event.rawY - gestureDownRawY
                            gestureLastRawX = event.rawX
                            gestureLastRawY = event.rawY
                        }
                    }
                    if (isGestureSlideActive) {
                        val dx = event.rawX - gestureLastRawX
                        val dy = event.rawY - gestureLastRawY
                        gestureLastRawX = event.rawX
                        gestureLastRawY = event.rawY

                        bodyStack.getLocationOnScreen(stackLoc)
                        val localX = (event.rawX - stackLoc[0]).coerceIn(0f, bodyStack.width.toFloat().coerceAtLeast(1f))
                        val localY = (event.rawY - stackLoc[1]).coerceIn(0f, bodyStack.height.toFloat().coerceAtLeast(1f))
                        cursorGesturePadView.moveStroke(localX, localY)

                        gestureCarryX += dx
                        gestureCarryY += dy

                        var movedCursor = false
                        var stepsX = 0
                        var stepsY = 0

                        if (gestureVerticalFirst) {
                            stepsY = (gestureCarryY / stepY).toInt()
                            if (stepsY != 0) {
                                gestureCarryY -= stepsY * stepY
                                val down = stepsY > 0
                                val countY = kotlin.math.abs(stepsY)
                                for (i in 0 until countY) {
                                    CursorController.moveVertical(currentInputConnection, down = down, selectMode = isCursorSelectMode)
                                }
                                movedCursor = true
                                if (kotlin.math.abs(dx) < kotlin.math.abs(dy) * 0.4f) {
                                    slideSecondaryUnlocked = false
                                    gestureCarryX *= 0.25f
                                } else if (!slideSecondaryUnlocked && kotlin.math.abs(dx) < kotlin.math.abs(dy)) {
                                    gestureCarryX *= 0.25f
                                }
                            }
                            if (!slideSecondaryUnlocked && kotlin.math.abs(gestureCarryX) >= secondaryUnlockX) {
                                slideSecondaryUnlocked = true
                            }
                            if (slideSecondaryUnlocked) {
                                stepsX = (gestureCarryX / stepX).toInt()
                                if (stepsX != 0) {
                                    gestureCarryX -= stepsX * stepX
                                    CursorController.moveHorizontal(currentInputConnection, stepsX, isCursorSelectMode)
                                    movedCursor = true
                                }
                            }
                        } else {
                            stepsX = (gestureCarryX / stepX).toInt()
                            if (stepsX != 0) {
                                gestureCarryX -= stepsX * stepX
                                CursorController.moveHorizontal(currentInputConnection, stepsX, isCursorSelectMode)
                                movedCursor = true
                                if (kotlin.math.abs(dy) < kotlin.math.abs(dx) * 0.4f) {
                                    slideSecondaryUnlocked = false
                                    gestureCarryY *= 0.25f
                                } else if (!slideSecondaryUnlocked && kotlin.math.abs(dy) < kotlin.math.abs(dx)) {
                                    gestureCarryY *= 0.25f
                                }
                            }
                            if (!slideSecondaryUnlocked && kotlin.math.abs(gestureCarryY) >= secondaryUnlockY) {
                                slideSecondaryUnlocked = true
                            }
                            if (slideSecondaryUnlocked) {
                                stepsY = (gestureCarryY / stepY).toInt()
                                if (stepsY != 0) {
                                    gestureCarryY -= stepsY * stepY
                                    val down = stepsY > 0
                                    val countY = kotlin.math.abs(stepsY)
                                    for (i in 0 until countY) {
                                        CursorController.moveVertical(currentInputConnection, down = down, selectMode = isCursorSelectMode)
                                    }
                                    movedCursor = true
                                }
                            }
                        }

                        if (movedCursor) {
                            if (isSelectAllCutReady) isSelectAllCutReady = false
                            if (!isCursorSelectMode) {
                                hasActiveTextSelection = false
                            } else if (stepsX != 0) {
                                hasActiveTextSelection = CursorController.hasPendingSelection()
                            }
                            updateSelectAllCutBtnStyle()
                            updateGesturePadPreview()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    uiHandler.removeCallbacks(gestureLongPressRunnable)
                    val wasActive = isGestureSlideActive
                    deactivateCursorGesturePad()
                    if (wasActive) {
                        refreshCursorPreview()
                    } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                        flashStatus(hintText, currentTheme.statusPinyinText)
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ==================== 8. 全量表情符号 + 分类 + 实时搜索 ====================

    private fun buildEmojiPanelOverlay() {
        emojiPanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(4), dp(4), dp(4), dp(4))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(34)
            ).apply { bottomMargin = dp(3) }
        }

        emojiTopBackBtn = Button(this).apply {
            text = "←"
            textSize = 15f
            isAllCaps = false
            setTextColor(Color.parseColor(currentTheme.funcKeyText))
            background = keyBg(currentTheme.funcKeyBg, currentTheme.funcKeyPressedBg, 16)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(30)).apply { marginEnd = dp(4) }
            setOnClickListener { showBodyPanel(BodyPanel.QWERTY) }
        }

        emojiSearchTriggerBtn = Button(this).apply {
            text = "🔍  搜索"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            isAllCaps = false
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setTextColor(Color.parseColor(currentTheme.idleHintText))
            background = keyBg(currentTheme.keyNormalBg, currentTheme.keyPressedBg, 16)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(12), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(30)).apply {
                marginEnd = dp(4)
            }
            setOnClickListener { enterEmojiSearchMode() }
        }

        val tabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f)
        }
        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        emojiTabButtons.clear()
        for ((catId, iconText) in EmojiEngine.CATEGORY_TABS) {
            val tabBtn = Button(this).apply {
                text = iconText
                textSize = 15f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(6), 0, dp(6), 0)
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(30)).apply {
                    setMargins(dp(1), 0, dp(1), 0)
                }
                setOnClickListener {
                    selectedEmojiCategory = catId
                    renderEmojiCategory(catId)
                }
            }
            emojiTabButtons.add(catId to tabBtn)
            tabsRow.addView(tabBtn)
        }
        tabsScroll.addView(tabsRow)

        topRow.addView(emojiTopBackBtn)
        topRow.addView(emojiSearchTriggerBtn)
        topRow.addView(tabsScroll)
        emojiPanelOverlay.addView(topRow)

        emojiListAdapter = object : BaseAdapter() {
            override fun getCount(): Int = emojiListRows.size
            override fun getItem(position: Int): Any = emojiListRows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getViewTypeCount(): Int = 2
            override fun getItemViewType(position: Int): Int {
                return if (emojiListRows[position] is EmojiListRow.Header) 0 else 1
            }
            override fun isEnabled(position: Int): Boolean = false

            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                return when (val item = emojiListRows[position]) {
                    is EmojiListRow.Header -> {
                        val tv = (convertView as? TextView) ?: TextView(this@PureInputMethodService).apply {
                            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                            includeFontPadding = false
                            setPadding(dp(6), dp(4), dp(6), dp(2))
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                        }
                        tv.text = item.title
                        tv.setTextColor(Color.parseColor(currentTheme.idleHintText))
                        tv
                    }
                    is EmojiListRow.Cells -> {
                        val row = (convertView as? LinearLayout) ?: LinearLayout(this@PureInputMethodService).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                dp(36)
                            )
                            for (c in 0 until 8) {
                                addView(TextView(this@PureInputMethodService).apply {
                                    setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20f)
                                    includeFontPadding = false
                                    gravity = Gravity.CENTER
                                    layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
                                })
                            }
                        }
                        val bgNormal = currentTheme.overlayBg
                        val bgPressed = currentTheme.keyPressedBg
                        val isKaomojiRow = isKaomojiSubMode
                        val visibleSlots = if (isKaomojiRow) 3 else 8
                        for (c in 0 until 8) {
                            val cell = row.getChildAt(c) as TextView
                            if (c < visibleSlots) {
                                if (c < item.emojis.size) {
                                    val em = item.emojis[c]
                                    cell.text = em
                                    cell.setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (isKaomojiRow) 12.5f else 20f)
                                    cell.setTextColor(Color.parseColor(currentTheme.keyText))
                                    cell.visibility = View.VISIBLE
                                    cell.background = keyBg(bgNormal, bgPressed, 6)
                                    cell.setOnClickListener { commitEmojiAndRecord(em) }
                                } else {
                                    cell.text = ""
                                    cell.visibility = View.INVISIBLE
                                    cell.setOnClickListener(null)
                                }
                            } else {
                                cell.visibility = View.GONE
                                cell.setOnClickListener(null)
                            }
                        }
                        row
                    }
                }
            }
        }

        emojiListView = ListView(this).apply {
            divider = null
            dividerHeight = 0
            isVerticalScrollBarEnabled = true
            adapter = emojiListAdapter
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        emojiPanelOverlay.addView(emojiListView)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32))
        }
        emojiBottomBackBtn = makeCompactCursorBtn("返回", 11.5f, true) {
            showBodyPanel(BodyPanel.QWERTY)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.2f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        }
        emojiModeEmojiBtn = makeCompactCursorBtn("😊 表情", 11.5f, false) {
            isKaomojiSubMode = false
            renderEmojiCategory(selectedEmojiCategory)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.5f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        }
        emojiModeKaomojiBtn = makeCompactCursorBtn(":-) 颜文字", 11.5f, false) {
            isKaomojiSubMode = true
            renderKaomojiList()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.5f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        }
        emojiDelBtn = makeCompactCursorBtn("⌫", 14.5f, true, onClick = null).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
        }
        attachRepeatDeleteTouch(emojiDelBtn)

        bottomRow.addView(emojiBottomBackBtn)
        bottomRow.addView(emojiModeEmojiBtn)
        bottomRow.addView(emojiModeKaomojiBtn)
        bottomRow.addView(emojiDelBtn)
        emojiPanelOverlay.addView(bottomRow)
    }

    private fun refreshEmojiTabHighlights() {
        val t = currentTheme
        for ((catId, btn) in emojiTabButtons) {
            val active = catId == selectedEmojiCategory
            btn.background = keyBg(
                if (active) t.accentBg else t.overlayBg,
                t.keyPressedBg,
                14
            )
        }
    }

    private fun appendEmojiChunkRows(target: MutableList<EmojiListRow>, emojis: List<String>) {
        var i = 0
        while (i < emojis.size) {
            val end = minOf(i + 8, emojis.size)
            target.add(EmojiListRow.Cells(emojis.subList(i, end)))
            i = end
        }
    }

    private fun refreshEmojiBottomModeButtons() {
        if (!::emojiModeEmojiBtn.isInitialized) return
        val t = currentTheme
        emojiModeEmojiBtn.setTextColor(Color.parseColor(if (!isKaomojiSubMode) t.accentText else t.funcKeyText))
        emojiModeEmojiBtn.background = keyBg(if (!isKaomojiSubMode) t.accentBg else t.funcKeyBg, t.accentPressedBg, 6)
        emojiModeKaomojiBtn.setTextColor(Color.parseColor(if (isKaomojiSubMode) t.accentText else t.funcKeyText))
        emojiModeKaomojiBtn.background = keyBg(if (isKaomojiSubMode) t.accentBg else t.funcKeyBg, t.accentPressedBg, 6)
    }

    private fun renderKaomojiList() {
        isKaomojiSubMode = true
        refreshEmojiBottomModeButtons()
        val rows = ArrayList<EmojiListRow>()
        rows.add(EmojiListRow.Header("颜文字 :-) (${offlineKaomojiList.size})"))
        var i = 0
        while (i < offlineKaomojiList.size) {
            val end = minOf(i + 3, offlineKaomojiList.size)
            rows.add(EmojiListRow.Cells(offlineKaomojiList.subList(i, end)))
            i = end
        }
        emojiListRows = rows
        emojiListAdapter.notifyDataSetChanged()
        emojiListView.setSelection(0)
    }

    private fun renderEmojiCategory(catId: Int) {
        isKaomojiSubMode = false
        selectedEmojiCategory = catId
        refreshEmojiTabHighlights()
        refreshEmojiBottomModeButtons()

        safeExecute(auxExecutor) {
            val rows = ArrayList<EmojiListRow>()
            val allList = emojiEngine.getAll().map { it.emoji }
            val totalCount = allList.size

            if (catId == EmojiEngine.CAT_RECENT) {
                // 打开表情默认页：顶部保留原有“最近使用的表情符号”不变，下方紧接完整“全部表情符号”
                val recents = CryptoStore.loadRecentEmojis(applicationContext)
                if (recents.isNotEmpty()) {
                    rows.add(EmojiListRow.Header("最近使用的表情符号 (${recents.size})"))
                    appendEmojiChunkRows(rows, recents)
                }
                rows.add(EmojiListRow.Header("全部表情符号 ($totalCount)"))
                appendEmojiChunkRows(rows, allList)
            } else {
                val catEmojis = emojiEngine.getCategory(catId).map { it.emoji }
                val catName = EmojiEngine.CATEGORY_NAMES[catId] ?: "表情符号"
                rows.add(EmojiListRow.Header("$catName (${catEmojis.size})"))
                appendEmojiChunkRows(rows, catEmojis)
            }

            uiHandler.post {
                if (activePanel != BodyPanel.EMOJI || isKaomojiSubMode || selectedEmojiCategory != catId) return@post
                emojiListRows = rows
                emojiListAdapter.notifyDataSetChanged()
                emojiListView.setSelection(0)
            }
        }
    }

    private fun commitEmojiAndRecord(emoji: String) {
        currentInputConnection?.commitText(emoji, 1)
        if (!isSensitiveLocked) {
            safeExecute(auxExecutor) {
                CryptoStore.recordRecentEmoji(applicationContext, emoji)
            }
        }
    }

    private fun enterEmojiSearchMode() {
        resetComposing(commitRaw = true)
        isEmojiSearchMode = true
        emojiSearchQuery.clear()
        emojiSearchTopZh = ""
        showBodyPanel(BodyPanel.QWERTY)
        updateEmojiSearchResultsAsync()
    }

    private fun exitEmojiSearchMode(showIdle: Boolean) {
        if (!isEmojiSearchMode) return
        isEmojiSearchMode = false
        emojiSearchQuery.clear()
        emojiSearchTopZh = ""
        activeEmojiSearchResults = emptyList()
        if (::emojiSearchHeaderRow.isInitialized) emojiSearchHeaderRow.visibility = View.GONE
        if (::emojiSearchResultBar.isInitialized) emojiSearchResultBar.visibility = View.GONE
        updateToolbarIconTints()
        if (showIdle) showIdleStatusView()
    }

    /**
     * 搜索表情成功后清空原搜索汉字/拼音，仅保留匹配表情陈列；
     * 随后输入任何新词都会直接开启新一轮搜索。
     */
    private fun clearEmojiSearchTextKeepResults() {
        emojiSearchQuery.clear()
        emojiSearchTopZh = ""
        if (::emojiSearchQueryText.isInitialized) {
            emojiSearchQueryText.text = "🔍  输入新词重新搜索"
            emojiSearchQueryText.setTextColor(Color.parseColor(currentTheme.idleHintText))
        }
        if (::emojiSearchClearBtn.isInitialized) {
            emojiSearchClearBtn.visibility = View.GONE
        }
    }

    private fun updateEmojiSearchResultsAsync() {
        val q = emojiSearchQuery.toString()
        safeExecute(auxExecutor) {
            val extraZh = if (q.isNotEmpty() && q.all { it in 'a'..'z' || it in 'A'..'Z' }) {
                pinyinEngine.query(q, 6).map { it.text }
            } else {
                emptyList()
            }
            val topZh = extraZh.firstOrNull().orEmpty()
            val matches = if (q.isEmpty()) {
                val recents = CryptoStore.loadRecentEmojis(applicationContext)
                if (recents.isNotEmpty()) {
                    recents.map { EmojiEntry(it, -1, "", "", "", "") }
                } else {
                    emojiEngine.getCategory(0).take(35)
                }
            } else {
                emojiEngine.search(q, extraZh, CANDIDATE_POOL_SIZE - 1)
            }
            uiHandler.post {
                if (!isEmojiSearchMode || emojiSearchQuery.toString() != q) return@post
                emojiSearchTopZh = topZh
                activeEmojiSearchResults = matches
                renderEmojiSearchBarInPlace(q, matches)
            }
        }
    }

    private fun renderEmojiSearchBarInPlace(query: String, matches: List<EmojiEntry>) {
        val t = currentTheme
        iconToolbar.visibility = View.GONE
        transientStatusRow.visibility = View.GONE
        candidateRowWrapper.visibility = View.GONE
        predictionRowWrapper.visibility = View.GONE
        if (::pyExpTopBar.isInitialized) pyExpTopBar.visibility = View.GONE
        emojiSearchHeaderRow.visibility = View.VISIBLE
        emojiSearchResultBar.visibility = View.VISIBLE
        emojiSearchResultBar.scrollTo(0, 0)

        if (query.isEmpty()) {
            emojiSearchQueryText.text = "🔍  输入新词搜索表情"
            emojiSearchQueryText.setTextColor(Color.parseColor(t.idleHintText))
            emojiSearchClearBtn.visibility = View.GONE
        } else {
            emojiSearchQueryText.text = "🔍  $query▎"
            emojiSearchQueryText.setTextColor(Color.parseColor(t.keyText))
            emojiSearchClearBtn.visibility = View.VISIBLE
        }

        val count = minOf(matches.size, CANDIDATE_POOL_SIZE)
        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val cell = emojiSearchResultPool[i]
            if (i < count) {
                cell.text = matches[i].emoji
                if (cell.visibility != View.VISIBLE) cell.visibility = View.VISIBLE
            } else if (cell.visibility != View.GONE) {
                cell.visibility = View.GONE
            }
        }
    }

    // ==================== 9. 离线双固定翻译面板（简中=繁中 | 中文=英语） ====================

    private fun restoreTranslatePairState(srcCode: String?, dstCode: String?) {
        val s = TransLang.byCode(srcCode)
        val d = TransLang.byCode(dstCode)
        when {
            s == TransLang.ZH_TW && d == TransLang.ZH_CN -> {
                transActiveGroup = 1
                transG1Reversed = true
            }
            s == TransLang.ZH_CN && d == TransLang.ZH_TW -> {
                transActiveGroup = 1
                transG1Reversed = false
            }
            s == TransLang.EN -> {
                transActiveGroup = 2
                transG2Reversed = true
            }
            d == TransLang.EN -> {
                transActiveGroup = 2
                transG2Reversed = false
            }
            else -> {
                transActiveGroup = 1
                transG1Reversed = false
            }
        }
        syncCurrentTranslateLangs()
    }

    private fun syncCurrentTranslateLangs() {
        if (transActiveGroup == 1) {
            transSrcLang = if (transG1Reversed) TransLang.ZH_TW else TransLang.ZH_CN
            transDstLang = if (transG1Reversed) TransLang.ZH_CN else TransLang.ZH_TW
        } else {
            transSrcLang = if (transG2Reversed) TransLang.EN else TransLang.ZH_CN
            transDstLang = if (transG2Reversed) TransLang.ZH_CN else TransLang.EN
        }
    }

    private fun makeTransPairLabel(textStr: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = textStr
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(4), dp(6), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnClickListener { onClick() }
        }
    }

    private fun makeTransEqButton(onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = "="
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(2), dp(6), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(22)
            )
            setOnClickListener { onClick() }
        }
    }

    private fun buildTranslateOverlay() {
        translateOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(6), dp(5), dp(6), dp(5))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 顶部固定双翻译组：[简中 = 繁中]  [中文 = 英语]    [读框] [返回]
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(32)
            ).apply { bottomMargin = dp(4) }
        }

        // 第一组：简中 = 繁中（点文字选中简繁组，点 = 立即简繁互译切换）
        transG1Box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(28)
            ).apply { marginEnd = dp(5) }
        }
        transG1LeftBtn = makeTransPairLabel("简中") {
            transActiveGroup = 1
            syncCurrentTranslateLangs()
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }
        transG1EqBtn = makeTransEqButton {
            if (transActiveGroup == 1) {
                transG1Reversed = !transG1Reversed
            } else {
                transActiveGroup = 1
            }
            syncCurrentTranslateLangs()
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }
        transG1RightBtn = makeTransPairLabel("繁中") {
            transActiveGroup = 1
            syncCurrentTranslateLangs()
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }
        transG1Box.addView(transG1LeftBtn)
        transG1Box.addView(transG1EqBtn)
        transG1Box.addView(transG1RightBtn)

        // 第二组：中文 = 英语（点文字选中中英组，点 = 立即中英互译切换）
        transG2Box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(28)
            ).apply { marginEnd = dp(4) }
        }
        transG2LeftBtn = makeTransPairLabel("中文") {
            transActiveGroup = 2
            syncCurrentTranslateLangs()
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }
        transG2EqBtn = makeTransEqButton {
            if (transActiveGroup == 2) {
                transG2Reversed = !transG2Reversed
            } else {
                transActiveGroup = 2
            }
            syncCurrentTranslateLangs()
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }
        transG2RightBtn = makeTransPairLabel("英语") {
            transActiveGroup = 2
            syncCurrentTranslateLangs()
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }
        transG2Box.addView(transG2LeftBtn)
        transG2Box.addView(transG2EqBtn)
        transG2Box.addView(transG2RightBtn)

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(1), 1f)
        }

        transReadBoxBtn = makeCompactPill("读框", currentTheme.toolbarNeutralBg, "#FFFFFF", 26) {
            readHostTextAndTranslate()
        }
        transCloseBtn = makeCompactPill("返回", currentTheme.secondaryAccentBg, "#FFFFFF", 26) {
            showBodyPanel(BodyPanel.QWERTY)
        }

        topRow.addView(transG1Box)
        topRow.addView(transG2Box)
        topRow.addView(spacer)
        topRow.addView(transReadBoxBtn)
        topRow.addView(transCloseBtn)
        translateOverlay.addView(topRow)

        transSourcePreview = TextView(this).apply {
            text = "原文：请在输入框打字或点下方“语音译”，再一键离线翻译"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11.5f)
            includeFontPadding = false
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(currentTheme.idleHintText))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedBg(currentTheme.candidateBarBg, 6)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(4) }
        }
        translateOverlay.addView(transSourcePreview)

        val resultScroll = ScrollView(this).apply {
            background = roundedBg(currentTheme.keyNormalBg, 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { bottomMargin = dp(5) }
        }
        transResultPreview = TextView(this).apply {
            text = "支持 简中 / 繁中(完整OpenCC) / 英语 纯离线互译"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14f)
            includeFontPadding = false
            setTextColor(Color.parseColor(currentTheme.keyText))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setOnClickListener {
                if (transResultText.isNotEmpty()) {
                    currentInputConnection?.commitText(transResultText, 1)
                    flashStatus("译文已直写上屏", currentTheme.statusNormalText)
                }
            }
        }
        resultScroll.addView(transResultPreview)
        translateOverlay.addView(resultScroll)

        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36))
        }

        transVoiceBtn = makeNumpadCell("🎙 语音译", 12.5f, true, isVerticalWeighted = false, weight = 1f) {
            if (isVoiceLocked) {
                flashStatus("安全熔断中：已禁用语音", currentTheme.statusDangerText)
                return@makeNumpadCell
            }
            pendingVoiceForTranslate = true
            if (voiceRecorder.isActive()) {
                finishVoiceAndTranscribe()
            } else {
                startVoiceCapture(openVoiceOverlay = false)
                transResultPreview.text = "正在聆听中文语音... 说完再点“🎙 语音译”或顶栏麦克风即自动翻译"
            }
        }

        transReplaceBtn = makeNumpadCell("替换原句", 12.5f, false, isVerticalWeighted = false, weight = 1f) {
            if (transResultText.isNotEmpty()) {
                val ic = currentInputConnection
                if (ic != null) {
                    val sel = ic.getSelectedText(0)
                    if (!sel.isNullOrEmpty()) {
                        ic.commitText(transResultText, 1)
                    } else if (transSourceCharLen > 0) {
                        ic.deleteSurroundingText(transSourceCharLen, 0)
                        ic.commitText(transResultText, 1)
                    } else {
                        ic.commitText(transResultText, 1)
                    }
                    transSourceCharLen = transResultText.length
                    transSourceText = transResultText
                    flashStatus("已用译文替换原句", currentTheme.statusNormalText)
                }
            }
        }

        transInsertBtn = makeNumpadCell("追加上屏", 12.5f, true, isVerticalWeighted = false, weight = 1f) {
            if (transResultText.isNotEmpty()) {
                currentInputConnection?.commitText(transResultText, 1)
                flashStatus("译文已追加上屏", currentTheme.statusNormalText)
            }
        }

        transSaveVaultBtn = makeNumpadCell("存剪贴板", 12.5f, false, isVerticalWeighted = false, weight = 1f) {
            if (transResultText.isNotEmpty()) {
                EncryptedClipboardManager.saveToVault(
                    this, transResultText, source = "离线翻译", writeDecoyToSystem = decoyClipboardGuard
                )
                flashStatus("译文已加密存入真剪贴板", currentTheme.statusNormalText)
            }
        }

        actionRow.addView(transVoiceBtn)
        actionRow.addView(transReplaceBtn)
        actionRow.addView(transInsertBtn)
        actionRow.addView(transSaveVaultBtn)
        translateOverlay.addView(actionRow)
        refreshTranslateLangButtons()
    }

    private fun openTranslatePanelWithAutoRead() {
        exitEmojiSearchMode(showIdle = false)
        resetComposing(commitRaw = true)
        showBodyPanel(BodyPanel.TRANSLATE)
        refreshTranslateLangButtons()
        readHostTextAndTranslate()
    }

    private fun persistTranslateLangs() {
        val cur = CryptoStore.loadSettings(this)
        CryptoStore.saveSettings(
            this,
            cur.copy(transSrcLang = transSrcLang.code, transDstLang = transDstLang.code)
        )
        refreshTranslateLangButtons()
    }

    private fun refreshTranslateLangButtons() {
        if (!::transG1Box.isInitialized) return
        val t = currentTheme
        val g1Active = transActiveGroup == 1
        val g2Active = transActiveGroup == 2

        transG1LeftBtn.text = if (transG1Reversed) "繁中" else "简中"
        transG1RightBtn.text = if (transG1Reversed) "简中" else "繁中"
        transG2LeftBtn.text = if (transG2Reversed) "英语" else "中文"
        transG2RightBtn.text = if (transG2Reversed) "中文" else "英语"

        fun stylePair(box: LinearLayout, left: TextView, eq: TextView, right: TextView, active: Boolean) {
            box.background = GradientDrawable().apply {
                setColor(Color.parseColor(if (active) t.keyNormalBg else t.funcKeyBg))
                cornerRadius = dp(7).toFloat()
                if (active) {
                    setStroke(dp(1), Color.parseColor(t.accentBg))
                }
            }
            left.setTextColor(Color.parseColor(if (active) t.keyText else t.funcKeyText))
            left.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            right.setTextColor(Color.parseColor(if (active) (if (t.isLight) t.accentBg else t.statusPinyinText) else t.funcKeyText))
            right.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            eq.setTextColor(Color.parseColor(if (active) t.accentText else t.funcKeyText))
            eq.background = roundedBg(if (active) t.accentBg else t.candidateBarBg, 5)
        }

        stylePair(transG1Box, transG1LeftBtn, transG1EqBtn, transG1RightBtn, g1Active)
        stylePair(transG2Box, transG2LeftBtn, transG2EqBtn, transG2RightBtn, g2Active)
    }

    private fun readHostTextAndTranslate() {
        val ic = currentInputConnection
        val selected = ic?.getSelectedText(0)?.toString().orEmpty()
        val text = if (selected.isNotEmpty()) {
            transSourceCharLen = 0
            selected
        } else {
            val before = ic?.getTextBeforeCursor(260, 0)?.toString().orEmpty()
            val lastLine = before.substringAfterLast('\n').trim()
            val candidate = if (lastLine.isNotEmpty()) lastLine else before.trim()
            transSourceCharLen = candidate.length
            candidate
        }

        transSourceText = text
        if (text.isEmpty()) {
            transResultText = ""
            transSourcePreview.text = "原文：(输入框为空，可先打字或点下方“🎙 语音译”)"
            transResultPreview.text = "支持 简中 / 繁中(完整OpenCC) / 英语 纯离线互译"
            return
        }
        runOfflineTranslationAsync()
    }

    private fun runOfflineTranslationAsync() {
        val src = transSourceText
        val sl = transSrcLang
        val dl = transDstLang
        if (src.isEmpty()) return
        val dirLabel = if (transActiveGroup == 1) {
            if (transG1Reversed) "繁中→简中" else "简中→繁中"
        } else {
            if (transG2Reversed) "英语→中文" else "中文→英语"
        }
        transSourcePreview.text = "原文($dirLabel)：$src"
        transResultPreview.text = "离线翻译中..."

        safeExecute(auxExecutor) {
            val out = translator.translate(src, sl, dl)
            uiHandler.post {
                transResultText = out
                transResultPreview.text = if (out.isNotEmpty()) out else src
            }
        }
    }

    // ==================== 10. 加密真实剪贴板总面板（只有点击“剪贴板”才弹出） ====================

    private fun buildClipboardOverlay() {
        clipboardOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            setPadding(dp(4), dp(2), dp(4), dp(3))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 谷歌/小企鹅风格极简顶栏：圆形 ← 返回 | 剪贴板标题 | 快捷动作胶囊（复制/剪切/占位/伪装/清空）
        clipHeaderBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(32)
            )
        }

        clipBackBtn = Button(this).apply {
            text = "←"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(currentTheme.funcKeyText))
            background = keyBg(currentTheme.funcKeyBg, currentTheme.funcKeyPressedBg, 14)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginEnd = dp(6) }
            setOnClickListener { showBodyPanel(BodyPanel.QWERTY) }
        }

        clipHeaderTitle = TextView(this).apply {
            text = "剪贴板"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(currentTheme.keyText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        clipSafeCopyBtn = makeCompactPill("复制", currentTheme.keyNormalBg, currentTheme.keyText, 24) {
            performSafeCopyOrCut(isCut = false)
        }
        clipSafeCutBtn = makeCompactPill("剪切", currentTheme.keyNormalBg, currentTheme.keyText, 24) {
            performSafeCopyOrCut(isCut = true)
        }
        clipDecoyNowBtn = makeCompactPill("占位", currentTheme.keyNormalBg, currentTheme.keyText, 24) {
            safeExecute(auxExecutor) {
                val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(applicationContext)
                uiHandler.post {
                    if (!isServiceDestroyed) {
                        flashStatus("系统剪贴板已伪装为: $decoy", currentTheme.statusWarnText)
                    }
                }
            }
        }
        clipGuardToggleBtn = makeCompactPill("护盾开", currentTheme.accentBg, currentTheme.accentText, 24) {
            decoyClipboardGuard = !decoyClipboardGuard
            val newGuard = decoyClipboardGuard
            val cur = CryptoStore.loadSettings(this)
            val updated = cur.copy(decoyClipboardGuard = newGuard)
            CryptoStore.updateSettingsCache(updated)
            safeExecute(auxExecutor) { CryptoStore.saveSettings(applicationContext, updated) }
            updateClipboardGuardBtn()
            if (newGuard) {
                safeExecute(auxExecutor) {
                    val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(applicationContext)
                    uiHandler.post {
                        if (!isServiceDestroyed) {
                            flashStatus("已开启虚假读取保护 · 系统板=$decoy", currentTheme.statusNormalText)
                        }
                    }
                }
            } else {
                flashStatus("已关闭自动拦截伪装", currentTheme.statusWarnText)
            }
        }
        clipClearUnpinnedBtn = makeCompactPill("清空", currentTheme.funcKeyBg, currentTheme.funcKeyText, 24) {
            val snap = EncryptedClipboardManager.clearUnpinnedMemoryImmediate(this)
            safeExecute(auxExecutor) { EncryptedClipboardManager.persistHistoryToDisk(applicationContext, snap) }
            renderClipboardVaultList()
        }

        clipHeaderBar.addView(clipBackBtn)
        clipHeaderBar.addView(clipHeaderTitle)
        clipHeaderBar.addView(clipSafeCopyBtn)
        clipHeaderBar.addView(clipSafeCutBtn)
        clipHeaderBar.addView(clipDecoyNowBtn)
        clipHeaderBar.addView(clipGuardToggleBtn)
        clipHeaderBar.addView(clipClearUnpinnedBtn)
        clipboardOverlay.addView(clipHeaderBar)

        // 双列卡片流滚动区（复刻小企鹅 + Gboard 卡片网格视觉）
        clipListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(4))
        }
        val listScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(clipListContainer)
        }
        clipboardOverlay.addView(listScroll)
    }

    private fun makeCompactClipOpBtn(label: String, isFunc: Boolean, onClick: () -> Unit): Button {
        val t = currentTheme
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(if (isFunc) t.funcKeyText else t.keyText))
            background = keyBg(
                if (isFunc) t.funcKeyBg else t.keyNormalBg,
                if (isFunc) t.funcKeyPressedBg else t.keyPressedBg,
                5
            )
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(2), 0, dp(2), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makeCompactPill(
        label: String,
        bgHex: String,
        textHex: String,
        heightDp: Int,
        onClick: () -> Unit
    ): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(textHex))
            background = roundedBg(bgHex, 5)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(heightDp)
            minimumHeight = dp(heightDp)
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(heightDp)
            ).apply { setMargins(dp(3), 0, 0, 0) }
            setOnClickListener { onClick() }
        }
    }

    private fun updateClipboardGuardBtn() {
        if (!::clipGuardToggleBtn.isInitialized) return
        val t = currentTheme
        clipGuardToggleBtn.text = if (decoyClipboardGuard) "护盾开" else "护盾关"
        clipGuardToggleBtn.setTextColor(Color.parseColor(if (decoyClipboardGuard) t.accentText else t.funcKeyText))
        clipGuardToggleBtn.background = roundedBg(
            if (decoyClipboardGuard) t.accentBg else t.funcKeyBg,
            12
        )
    }

    private fun performSafeCopyOrCut(isCut: Boolean, allowWholeFallback: Boolean = false) {
        if (isPasswordLocked) return
        val ic = currentInputConnection ?: return
        var selected = try {
            ic.getSelectedText(0)?.toString().orEmpty()
        } catch (_: Exception) {
            ""
        }
        var fallbackRange: Pair<Int, Int>? = null
        if (selected.isEmpty()) {
            val et = try {
                ic.getExtractedText(ExtractedTextRequest(), 0)
            } catch (_: Exception) {
                null
            }
            val etText = et?.text?.toString().orEmpty()
            val bounds = CursorController.resolveSelectionBounds(
                etText.length,
                et?.selectionStart ?: -1,
                et?.selectionEnd ?: -1
            )
            if (etText.isNotEmpty() && bounds != null) {
                selected = etText.substring(bounds.first, bounds.second)
                fallbackRange = bounds
            }
        }
        val captured: String
        val hadSelection: Boolean
        var usedWholeFallback = false

        if (selected.isNotEmpty()) {
            captured = selected
            hadSelection = true
        } else if (!isCut || allowWholeFallback) {
            val extracted = try {
                ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString().orEmpty()
            } catch (_: Exception) {
                ""
            }
            captured = if (extracted.isNotEmpty()) {
                extracted
            } else {
                ic.getTextBeforeCursor(500, 0)?.toString().orEmpty()
            }
            hadSelection = false
            usedWholeFallback = isCut && allowWholeFallback
        } else {
            return
        }

        if (captured.isEmpty()) {
            return
        }

        val vaultSnapshot = EncryptedClipboardManager.saveToVaultMemoryImmediate(
            context = this,
            realText = captured,
            source = if (isCut) "安全剪切" else "安全复制"
        )
        safeExecute(auxExecutor) {
            EncryptedClipboardManager.persistHistoryToDisk(applicationContext, vaultSnapshot)
            EncryptedClipboardManager.writeDecoyToSystemClipboard(applicationContext)
        }
        if (isCut) {
            if (hadSelection) {
                if (fallbackRange != null) {
                    ic.setSelection(fallbackRange.first, fallbackRange.second)
                }
                ic.commitText("", 1)
            } else if (usedWholeFallback) {
                val et = ic.getExtractedText(ExtractedTextRequest(), 0)
                if (et?.text != null) {
                    ic.setSelection(0, et.text.length)
                    ic.commitText("", 1)
                } else {
                    ic.performContextMenuAction(android.R.id.selectAll)
                    ic.commitText("", 1)
                }
            }
        }
        if (activePanel == BodyPanel.CLIPBOARD) {
            renderClipboardVaultList()
        }
    }

    private fun makeClipboardCardBg(normalHex: String, pressedHex: String, strokeHex: String): StateListDrawable {
        val normal = GradientDrawable().apply {
            setColor(Color.parseColor(normalHex))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
        val pressed = GradientDrawable().apply {
            setColor(Color.parseColor(pressedHex))
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun buildClipboardCard(item: VaultClipItem): LinearLayout {
        val t = currentTheme
        val cardBorderHex = if (item.pinned) t.accentBg else t.funcKeyBg

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = makeClipboardCardBg(t.keyNormalBg, t.keyPressedBg, cardBorderHex)
            setPadding(dp(9), dp(7), dp(7), dp(5))
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                1f
            ).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
            setOnClickListener {
                currentInputConnection?.commitText(item.text, 1)
            }
            setOnLongClickListener {
                val snap = EncryptedClipboardManager.togglePinMemoryImmediate(this@PureInputMethodService, item.id, item.text)
                safeExecute(auxExecutor) { EncryptedClipboardManager.persistHistoryToDisk(applicationContext, snap) }
                renderClipboardVaultList()
                true
            }
        }

        val display = if (isPasswordLocked) {
            "•••••• (${item.text.length}字)"
        } else {
            val cleaned = item.text.trim()
            if (cleaned.length > 64) cleaned.take(64) + "…" else cleaned
        }

        val bodyTv = TextView(this).apply {
            text = display
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12f)
            includeFontPadding = false
            setLineSpacing(dp(2).toFloat(), 1.0f)
            setTextColor(Color.parseColor(t.keyText))
            maxLines = 3
            minLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val footerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(20)
            ).apply { topMargin = dp(4) }
        }

        val metaTv = TextView(this).apply {
            text = if (item.pinned) "已置顶" else "${item.text.length}字"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9.5f)
            includeFontPadding = false
            setTextColor(Color.parseColor(if (item.pinned) (if (t.isLight) t.accentBg else t.statusPinyinText) else t.idleHintText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val pinIconBtn = TextView(this).apply {
            text = if (item.pinned) "📌" else "置顶"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (item.pinned) 11f else 9.5f)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(if (item.pinned) t.accentText else t.idleHintText))
            background = keyBg(
                if (item.pinned) t.accentBg else t.candidateBarBg,
                t.funcKeyBg,
                9
            )
            setPadding(dp(5), dp(1), dp(5), dp(1))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(18)
            ).apply { marginEnd = dp(4) }
            setOnClickListener {
                val snap = EncryptedClipboardManager.togglePinMemoryImmediate(this@PureInputMethodService, item.id, item.text)
                safeExecute(auxExecutor) { EncryptedClipboardManager.persistHistoryToDisk(applicationContext, snap) }
                renderClipboardVaultList()
            }
        }

        val delIconBtn = TextView(this).apply {
            text = "✕"
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(t.idleHintText))
            background = keyBg(t.candidateBarBg, t.toolbarShredBg, 9)
            setPadding(dp(5), dp(1), dp(5), dp(1))
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(18))
            setOnClickListener {
                val snap = EncryptedClipboardManager.deleteItemMemoryImmediate(this@PureInputMethodService, item.id)
                safeExecute(auxExecutor) { EncryptedClipboardManager.persistHistoryToDisk(applicationContext, snap) }
                renderClipboardVaultList()
            }
        }

        footerRow.addView(metaTv)
        footerRow.addView(pinIconBtn)
        footerRow.addView(delIconBtn)

        card.addView(bodyTv)
        card.addView(footerRow)
        return card
    }

    private fun appendClipboardCardSection(title: String?, items: List<VaultClipItem>) {
        if (items.isEmpty()) return
        val t = currentTheme
        if (!title.isNullOrEmpty()) {
            clipListContainer.addView(TextView(this).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10f)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                setTextColor(Color.parseColor(t.idleHintText))
                setPadding(dp(5), dp(4), dp(5), dp(2))
            })
        }

        var idx = 0
        while (idx < items.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            row.addView(buildClipboardCard(items[idx]))
            if (idx + 1 < items.size) {
                row.addView(buildClipboardCard(items[idx + 1]))
            } else {
                // 单数末尾占位，保持双列卡片严格等宽
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, dp(1), 1f).apply {
                        setMargins(dp(3), dp(3), dp(3), dp(3))
                    }
                })
            }
            clipListContainer.addView(row)
            idx += 2
        }
    }

    private fun renderClipboardVaultList() {
        if (!::clipListContainer.isInitialized) return
        updateClipboardGuardBtn()
        val t = currentTheme

        // 先立即渲染本地加密库首帧（零阻塞防闪动），同时后台异步检查系统板是否有外部新复制（密码框/敏感态自动屏蔽）
        if (decoyClipboardGuard && !isPasswordLocked && !isVoiceLocked) {
            safeExecute(auxExecutor) {
                if (isPasswordLocked || isVoiceLocked) return@safeExecute
                val caught = EncryptedClipboardManager.interceptSystemClipboardIfNeeded(
                    applicationContext,
                    skipCapture = isPasswordLocked || isVoiceLocked
                )
                if (caught) {
                    uiHandler.post {
                        if (!isServiceDestroyed && activePanel == BodyPanel.CLIPBOARD) renderClipboardVaultList()
                    }
                }
            }
        }

        cachedVaultClips = EncryptedClipboardManager.loadHistory(this)
        clipHeaderTitle.text = if (cachedVaultClips.isEmpty()) "剪贴板" else "剪贴板 · ${cachedVaultClips.size}"
        clipListContainer.removeAllViews()

        if (cachedVaultClips.isEmpty()) {
            val emptyBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(16), dp(36), dp(16), dp(24))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            emptyBox.addView(TextView(this).apply {
                text = "剪贴板为空"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor(t.keyText))
            })
            emptyBox.addView(TextView(this).apply {
                text = "复制的文本会自动加密存入此处\n系统剪贴板仅保留无意义假占位"
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f)
                includeFontPadding = false
                gravity = Gravity.CENTER
                setLineSpacing(dp(3).toFloat(), 1.0f)
                setTextColor(Color.parseColor(t.idleHintText))
                setPadding(0, dp(6), 0, 0)
            })
            clipListContainer.addView(emptyBox)
            return
        }

        val pinnedItems = cachedVaultClips.filter { it.pinned }
        val recentItems = cachedVaultClips.filterNot { it.pinned }

        if (pinnedItems.isNotEmpty() && recentItems.isNotEmpty()) {
            appendClipboardCardSection("已置顶", pinnedItems)
            appendClipboardCardSection("最近", recentItems)
        } else if (pinnedItems.isNotEmpty()) {
            appendClipboardCardSection("已置顶", pinnedItems)
        } else {
            appendClipboardCardSection("最近", recentItems)
        }
    }

    // ==================== 11. 经典九宫格数字键盘 ====================

    private fun buildNumpadOverlay() {
        numpadOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        numpadLeftRailBtns.clear()
        numpadDigitBtns.clear()
        numpadFuncBtns.clear()

        val topArea = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 3f)
        }

        val leftRail = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.85f)
        }
        for (sym in listOf("%", "/", "-", "+")) {
            val btn = makeNumpadCell(sym, 16f, true, isVerticalWeighted = true, weight = 1f) {
                commitCharOrEmojiSearch(sym)
            }
            numpadLeftRailBtns.add(btn)
            leftRail.addView(btn)
        }
        topArea.addView(leftRail)

        val rightGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 4.15f)
        }

        val digitRows = listOf(
            listOf("1", "2", "3", "DEL"),
            listOf("4", "5", "6", "."),
            listOf("7", "8", "9", "@")
        )
        for (rowKeys in digitRows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            for ((colIdx, k) in rowKeys.withIndex()) {
                val w = if (colIdx < 3) 1.05f else 1.0f
                if (k == "DEL") {
                    numpadDelBtn = makeNumpadCell("⌫", 18f, true, isVerticalWeighted = false, weight = w, onClick = null)
                    attachRepeatDeleteTouch(numpadDelBtn)
                    row.addView(numpadDelBtn)
                } else {
                    val isRightFunc = colIdx == 3
                    val btn = makeNumpadCell(
                        k,
                        if (isRightFunc) 19f else 21f,
                        isRightFunc,
                        isVerticalWeighted = false,
                        weight = w
                    ) {
                        commitCharOrEmojiSearch(k)
                    }
                    if (isRightFunc) numpadFuncBtns.add(btn) else numpadDigitBtns.add(btn)
                    row.addView(btn)
                }
            }
            rightGrid.addView(row)
        }
        topArea.addView(rightGrid)
        numpadOverlay.addView(topArea)

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        val returnBtn = makeNumpadCell("返回", 15f, true, isVerticalWeighted = false, weight = 0.85f) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        numpadFuncBtns.add(returnBtn)

        val symBtn = makeNumpadCell("符", 15f, true, isVerticalWeighted = false, weight = 1.05f) {
            showBodyPanel(BodyPanel.SYMBOL)
        }
        numpadFuncBtns.add(symBtn)

        val zeroBtn = makeNumpadCell("0", 21f, false, isVerticalWeighted = false, weight = 1.05f) {
            commitCharOrEmojiSearch("0")
        }
        numpadDigitBtns.add(zeroBtn)

        val spaceNumBtn = makeNumpadCell("␣", 18f, false, isVerticalWeighted = false, weight = 1.05f) {
            commitCharOrEmojiSearch(" ")
        }
        numpadDigitBtns.add(spaceNumBtn)

        numpadEnterBtn = makeNumpadCell("↵", 20f, true, isVerticalWeighted = false, weight = 1.0f) {
            handleEnterKey()
        }

        bottomRow.addView(returnBtn)
        bottomRow.addView(symBtn)
        bottomRow.addView(zeroBtn)
        bottomRow.addView(spaceNumBtn)
        bottomRow.addView(numpadEnterBtn)
        numpadOverlay.addView(bottomRow)
    }

    private fun commitCharOrEmojiSearch(ch: String) {
        if (isEmojiSearchMode) {
            if (emojiSearchQuery.length < 24) {
                emojiSearchQuery.append(ch)
                updateEmojiSearchResultsAsync()
            }
        } else {
            currentInputConnection?.commitText(ch, 1)
        }
    }

    private fun makeNumpadCell(
        label: String,
        textSp: Float,
        isFunc: Boolean,
        isVerticalWeighted: Boolean,
        weight: Float,
        onClick: (() -> Unit)?
    ): Button {
        val t = currentTheme
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = textSp
            setTextColor(Color.parseColor(if (isFunc) t.funcKeyText else t.keyText))
            background = keyBg(
                if (isFunc) t.funcKeyBg else t.keyNormalBg,
                if (isFunc) t.funcKeyPressedBg else t.keyPressedBg,
                7
            )
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            layoutParams = if (isVerticalWeighted) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, weight).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
            } else {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
            }
            if (onClick != null) {
                setOnClickListener { onClick() }
            }
        }
    }

    // ==================== 12. 符号扩展面板 ====================

    private fun buildSymbolPanelOverlay() {
        symbolPanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.keyNormalBg))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 1. 顶部 8 个小企鹅风格分类标签栏：🕒 | 1?# | () | → | ±×÷ | ① | ◇ | [全]
        symbolTabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.candidateBarBg))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32))
        }
        symbolTabBtns.clear()
        symbolTabUnderlines.clear()

        for ((tabId, label) in fcitxSymbolTabs) {
            val tabCell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                setOnClickListener { selectSymbolTab(tabId) }
            }
            val tv = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (tabId == 4) 11f else 13f)
                includeFontPadding = false
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            val underline = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(2))
            }
            tabCell.addView(tv)
            tabCell.addView(underline)
            symbolTabBtns.add(tabId to tv)
            symbolTabUnderlines.add(underline)
            symbolTabBar.addView(tabCell)
        }
        symbolPanelOverlay.addView(symbolTabBar)

        // 2. 中部符号主区 FrameLayout（1?# 固定 3 行键位 + 其他 7 类 10 列可滚动网格）
        val symbolMidStack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        // 2A. 默认 1?# 精确 3 行极简无边框键位（1:1 复刻小企鹅截图）
        symbolPrimaryGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        symbolPrimaryKeyBtns.clear()

        val row1Keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        val row2Keys = listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")")
        val row3Keys = listOf("'", "\"", "=", "_", "`", ":", ";", "?")

        for (rKeys in listOf(row1Keys, row2Keys)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            for (sym in rKeys) {
                val btn = makeFlatSymbolBtn(sym, 17f, 1f) { commitSymbolAndRecord(sym) }
                symbolPrimaryKeyBtns.add(btn)
                row.addView(btn)
            }
            symbolPrimaryGrid.addView(row)
        }

        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        for (sym in row3Keys) {
            val btn = makeFlatSymbolBtn(sym, 17f, 1f) { commitSymbolAndRecord(sym) }
            symbolPrimaryKeyBtns.add(btn)
            row3.addView(btn)
        }
        symbolPrimaryDelBtn = Button(this).apply {
            text = "⌫"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(currentTheme.funcKeyText))
            background = keyBg(currentTheme.funcKeyBg, "#991B1B", 6)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 1.45f).apply {
                setMargins(dp(4), dp(2), dp(4), dp(2))
            }
        }
        attachRepeatDeleteTouch(symbolPrimaryDelBtn)
        row3.addView(symbolPrimaryDelBtn)
        symbolPrimaryGrid.addView(row3)

        // 2B. 其他 7 类符号的可滚动 10 列网格
        symbolCategoryGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        symbolCategoryScroll = ScrollView(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addView(symbolCategoryGrid)
        }

        symbolMidStack.addView(symbolPrimaryGrid)
        symbolMidStack.addView(symbolCategoryScroll)
        symbolPanelOverlay.addView(symbolMidStack)

        // 3. 底栏（1:1 复刻小企鹅底栏）：ABC | , | 12/34 | [ 空格条 ] | . | 圆形蓝色回车 ↵
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(3), dp(6), dp(3))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42))
        }

        symbolBottomAbcBtn = makeFlatSymbolBtn("ABC", 13.5f, 1.35f) {
            showBodyPanel(BodyPanel.QWERTY)
        }.apply { typeface = Typeface.DEFAULT_BOLD }

        symbolBottomCommaBtn = makeFlatSymbolBtn(",", 18f, 0.85f) {
            commitSymbolAndRecord(",")
        }

        symbolBottomNumBtn = makeFlatSymbolBtn("12\n34", 10.5f, 1.0f) {
            showBodyPanel(BodyPanel.NUMPAD)
        }.apply {
            typeface = Typeface.DEFAULT_BOLD
            setLineSpacing(0f, 0.88f)
        }

        symbolBottomSpaceBtn = Button(this).apply {
            text = ""
            isAllCaps = false
            stateListAnimator = null
            elevation = 0f
            background = keyBg(currentTheme.funcKeyBg, currentTheme.funcKeyPressedBg, 6)
            minWidth = 0
            minimumWidth = 0
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 3.1f).apply {
                setMargins(dp(4), 0, dp(4), 0)
            }
            setOnClickListener { currentInputConnection?.commitText(" ", 1) }
        }

        symbolBottomPeriodBtn = makeFlatSymbolBtn(".", 18f, 0.85f) {
            commitSymbolAndRecord(".")
        }

        symbolBottomEnterBtn = Button(this).apply {
            text = "↵"
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18f)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(currentTheme.accentText))
            background = keyBg(currentTheme.accentBg, currentTheme.accentPressedBg, 18)
            minWidth = 0
            minimumWidth = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginStart = dp(4)
            }
            setOnClickListener { handleEnterKey() }
        }

        bottomBar.addView(symbolBottomAbcBtn)
        bottomBar.addView(symbolBottomCommaBtn)
        bottomBar.addView(symbolBottomNumBtn)
        bottomBar.addView(symbolBottomSpaceBtn)
        bottomBar.addView(symbolBottomPeriodBtn)
        bottomBar.addView(symbolBottomEnterBtn)
        symbolPanelOverlay.addView(bottomBar)

        selectSymbolTab(1)
    }

    private fun makeFlatSymbolBtn(label: String, textDp: Float, weight: Float, onClick: () -> Unit): Button {
        val t = currentTheme
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, textDp)
            includeFontPadding = false
            stateListAnimator = null
            elevation = 0f
            setTextColor(Color.parseColor(t.keyText))
            background = keyBg(t.keyNormalBg, t.keyPressedBg, 6)
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight).apply {
                setMargins(dp(1), dp(1), dp(1), dp(1))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun commitSymbolAndRecord(sym: String) {
        currentInputConnection?.commitText(sym, 1)
        if (!isSensitiveLocked) {
            safeExecute(auxExecutor) {
                CryptoStore.recordRecentSymbol(applicationContext, sym)
            }
        }
    }

    private fun selectSymbolTab(tabId: Int) {
        selectedSymbolTab = tabId
        refreshSymbolTabVisuals()
        if (tabId == 1) {
            symbolPrimaryGrid.visibility = View.VISIBLE
            symbolCategoryScroll.visibility = View.GONE
            return
        }
        symbolPrimaryGrid.visibility = View.GONE
        symbolCategoryScroll.visibility = View.VISIBLE
        symbolCategoryScroll.scrollTo(0, 0)

        val symbols: List<String> = if (tabId == 0) {
            val recents = CryptoStore.loadRecentSymbols(this)
            if (recents.isNotEmpty()) recents else listOf("，", "。", "？", "！", "、", "：", "；", "“", "”", "（", "）", "@", "#", "%", "¥", "✓", "→", "★", "①", "②")
        } else {
            fcitxSymbolCategories[tabId].orEmpty()
        }
        populateSymbolCategoryGrid(symbols)
    }

    private fun populateSymbolCategoryGrid(symbols: List<String>) {
        symbolCategoryGrid.removeAllViews()
        val t = currentTheme
        val cols = 10
        var i = 0
        while (i < symbols.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (c in 0 until cols) {
                val idx = i + c
                if (idx < symbols.size) {
                    val sym = symbols[idx]
                    val tv = TextView(this).apply {
                        text = sym
                        setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (sym.length >= 2) 13f else 16f)
                        includeFontPadding = false
                        gravity = Gravity.CENTER
                        setTextColor(Color.parseColor(t.keyText))
                        background = keyBg(t.keyNormalBg, t.keyPressedBg, 6)
                        layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
                        setOnClickListener { commitSymbolAndRecord(sym) }
                    }
                    row.addView(tv)
                } else {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
                    })
                }
            }
            symbolCategoryGrid.addView(row)
            i += cols
        }
    }

    private fun refreshSymbolTabVisuals() {
        val t = currentTheme
        val activeColor = Color.parseColor(if (t.isLight) t.keyText else t.statusPinyinText)
        val inactiveColor = Color.parseColor(t.idleHintText)
        val lineColor = Color.parseColor(t.accentBg)
        symbolTabBtns.forEachIndexed { idx, (tabId, tv) ->
            val active = tabId == selectedSymbolTab
            tv.setTextColor(if (active) activeColor else inactiveColor)
            tv.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            symbolTabUnderlines[idx].setBackgroundColor(if (active) lineColor else Color.TRANSPARENT)
        }
    }

    // ==================== 13. 7 色皮肤原位同步换肤 ====================

    private fun applyThemeInPlace(theme: KeyboardTheme) {
        currentTheme = theme
        if (!::rootContainer.isInitialized) return

        rootContainer.setBackgroundColor(Color.TRANSPARENT)
        topCandidateSlot.setBackgroundColor(Color.TRANSPARENT)
        keyboardShell.setBackgroundColor(Color.parseColor(theme.rootBg))
        topBarFrame.setBackgroundColor(Color.parseColor(theme.rootBg))
        candidateRowWrapper.setBackgroundColor(Color.parseColor(theme.rootBg))
        predictionRowWrapper.setBackgroundColor(Color.parseColor(theme.rootBg))
        transientStatusRow.setBackgroundColor(Color.parseColor(theme.candidateBarBg))

        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val chip = candidatePool[i]
            chip.tag = null
            if (chip.visibility == View.VISIBLE) {
                styleCandidateChip(chip, highlight = (i == 0))
            }
        }
        for (i in 0 until PREDICTION_POOL_SIZE) {
            val chip = predictionPool[i]
            chip.tag = null
            if (chip.visibility == View.VISIBLE) {
                styleCandidateChip(chip, highlight = false)
            }
        }
        if (::candidateExpandBtn.isInitialized) {
            candidateExpandBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            candidateExpandBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 6)
        }
        if (::candDismissBtn.isInitialized) {
            candDismissBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            candDismissBtn.background = keyBg(theme.rootBg, theme.funcKeyBg, 6)
        }

        if (::pinyinExpandedOverlay.isInitialized) {
            pinyinExpandedOverlay.setBackgroundColor(Color.parseColor(theme.rootBg))
            pyExpTopBar.setBackgroundColor(Color.parseColor(theme.rootBg))
            pyExpComposingView.setTextColor(Color.parseColor(theme.keyText))
            pyExpCursorLeftBtn.background = roundedBg(theme.funcKeyBg, 5)
            pyExpCursorLeftBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            pyExpCursorRightBtn.background = roundedBg(theme.funcKeyBg, 5)
            pyExpCursorRightBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            pyExpLeftHintScroll.background = roundedBg(theme.candidateBarBg, 8)
            pyExpGridCard.background = roundedBg(theme.keyNormalBg, 8)

            for (btn in listOf(pyExpReturnBtn, pyExpPrevPageBtn, pyExpNextPageBtn, pyExpResetBtn)) {
                btn.setTextColor(Color.parseColor(theme.funcKeyText))
                btn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 7)
            }
            pyExpDelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            pyExpDelBtn.background = keyBg(theme.funcKeyBg, "#991B1B", 7)
            if (activePanel == BodyPanel.PINYIN_EXPANDED) {
                refreshExpandedTopBar()
                renderExpandedLeftHints()
                renderExpandedGridPage()
            }
        }

        if (::numpadOverlay.isInitialized) {
            numpadOverlay.setBackgroundColor(Color.parseColor(theme.rootBg))
            for (b in numpadLeftRailBtns) {
                b.setTextColor(Color.parseColor(theme.funcKeyText))
                b.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 7)
            }
            for (b in numpadDigitBtns) {
                b.setTextColor(Color.parseColor(theme.keyText))
                b.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 7)
            }
            for (b in numpadFuncBtns) {
                b.setTextColor(Color.parseColor(theme.funcKeyText))
                b.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 7)
            }
            numpadDelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            numpadDelBtn.background = keyBg(theme.funcKeyBg, "#991B1B", 7)
            numpadEnterBtn.setTextColor(Color.parseColor(theme.accentText))
            numpadEnterBtn.background = keyBg(theme.accentBg, theme.accentPressedBg, 7)
        }

        if (::emojiSearchHeaderRow.isInitialized) {
            emojiSearchHeaderRow.setBackgroundColor(Color.parseColor(theme.rootBg))
            emojiSearchBackBtn.setTextColor(Color.parseColor(theme.keyText))
            emojiSearchBackBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 17)
            emojiSearchPillBox.background = roundedBg(theme.keyNormalBg, 17)
            emojiSearchClearBtn.setTextColor(Color.parseColor(theme.idleHintText))
            emojiSearchClearBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 14)
            emojiSearchResultBar.setBackgroundColor(Color.parseColor(theme.candidateBarBg))
            for (cell in emojiSearchResultPool) {
                cell.background = keyBg(theme.candidateBarBg, theme.keyPressedBg, 8)
            }
        }

        if (::symbolPanelOverlay.isInitialized) {
            symbolPanelOverlay.setBackgroundColor(Color.parseColor(theme.keyNormalBg))
            symbolTabBar.setBackgroundColor(Color.parseColor(theme.candidateBarBg))
            for (b in symbolPrimaryKeyBtns) {
                b.setTextColor(Color.parseColor(theme.keyText))
                b.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 6)
            }
            symbolPrimaryDelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            symbolPrimaryDelBtn.background = keyBg(theme.funcKeyBg, "#991B1B", 6)
            for (b in listOf(symbolBottomAbcBtn, symbolBottomCommaBtn, symbolBottomNumBtn, symbolBottomPeriodBtn)) {
                b.setTextColor(Color.parseColor(theme.keyText))
                b.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 6)
            }
            symbolBottomSpaceBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 6)
            symbolBottomEnterBtn.setTextColor(Color.parseColor(theme.accentText))
            symbolBottomEnterBtn.background = keyBg(theme.accentBg, theme.accentPressedBg, 18)
            refreshSymbolTabVisuals()
            if (activePanel == BodyPanel.SYMBOL && selectedSymbolTab != 1) {
                selectSymbolTab(selectedSymbolTab)
            }
        }

        refreshMoreToolsGridVisuals()

        if (::toolbarCustomizeOverlay.isInitialized) {
            toolbarCustomizeOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            tbCustTitle.setTextColor(Color.parseColor(theme.statusPinyinText))
            tbCustResetBtn.background = roundedBg(theme.funcKeyBg, 6)
            tbCustResetBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            tbCustDoneBtn.background = roundedBg(theme.secondaryAccentBg, 6)
            if (activePanel == BodyPanel.TOOLBAR_CUSTOMIZE) renderToolbarCustomizeList()
        }

        if (::emojiPanelOverlay.isInitialized) {
            emojiPanelOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            emojiTopBackBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            emojiTopBackBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 16)
            emojiSearchTriggerBtn.setTextColor(Color.parseColor(theme.idleHintText))
            emojiSearchTriggerBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 16)
            emojiBottomBackBtn.setTextColor(Color.parseColor(theme.accentText))
            emojiBottomBackBtn.background = keyBg(theme.secondaryAccentBg, theme.secondaryAccentPressedBg, 6)
            emojiDelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            emojiDelBtn.background = keyBg(theme.funcKeyBg, "#991B1B", 6)
            refreshEmojiTabHighlights()
            refreshEmojiBottomModeButtons()
            if (::emojiListAdapter.isInitialized) emojiListAdapter.notifyDataSetChanged()
        }

        if (::translateOverlay.isInitialized) {
            translateOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            refreshTranslateLangButtons()
            transReadBoxBtn.background = roundedBg(theme.toolbarNeutralBg, 5)
            transCloseBtn.background = roundedBg(theme.secondaryAccentBg, 5)
            transSourcePreview.background = roundedBg(theme.candidateBarBg, 6)
            transSourcePreview.setTextColor(Color.parseColor(theme.idleHintText))
            (transResultPreview.parent as? View)?.background = roundedBg(theme.keyNormalBg, 8)
            transResultPreview.setTextColor(Color.parseColor(theme.keyText))
            transVoiceBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            transVoiceBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 7)
            transReplaceBtn.setTextColor(Color.parseColor(theme.keyText))
            transReplaceBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 7)
            transInsertBtn.setTextColor(Color.parseColor(theme.accentText))
            transInsertBtn.background = keyBg(theme.accentBg, theme.accentPressedBg, 7)
            transSaveVaultBtn.setTextColor(Color.parseColor(theme.keyText))
            transSaveVaultBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 7)
        }

        if (::clipboardOverlay.isInitialized) {
            clipboardOverlay.setBackgroundColor(Color.parseColor(theme.rootBg))
            clipHeaderTitle.setTextColor(Color.parseColor(theme.keyText))
            clipBackBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            clipBackBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 14)
            clipSafeCopyBtn.setTextColor(Color.parseColor(theme.keyText))
            clipSafeCopyBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 12)
            clipSafeCutBtn.setTextColor(Color.parseColor(theme.keyText))
            clipSafeCutBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 12)
            clipDecoyNowBtn.setTextColor(Color.parseColor(theme.keyText))
            clipDecoyNowBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 12)
            clipClearUnpinnedBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            clipClearUnpinnedBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 12)
            updateClipboardGuardBtn()
            if (activePanel == BodyPanel.CLIPBOARD) renderClipboardVaultList()
        }

        if (::cursorEditOverlay.isInitialized) {
            cursorEditOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            for (b in cursorPrimaryBtns) {
                b.setTextColor(Color.parseColor(theme.keyText))
                b.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 6)
            }
            for (b in cursorFuncBtns) {
                b.setTextColor(Color.parseColor(theme.funcKeyText))
                b.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 6)
            }
            updateCursorSelectBtnStyle()
            updateSelectAllCutBtnStyle()
            cursorDelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            cursorDelBtn.background = keyBg(theme.funcKeyBg, "#991B1B", 6)
            cursorBackBtn.setTextColor(Color.parseColor(theme.accentText))
            cursorBackBtn.background = keyBg(theme.secondaryAccentBg, theme.secondaryAccentPressedBg, 6)
            cursorGestureTileBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            cursorGestureTileBtn.background = keyBg(theme.funcKeyBg, theme.accentBg, 6)
            cursorGestureHorizTileBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            cursorGestureHorizTileBtn.background = keyBg(theme.funcKeyBg, theme.accentBg, 6)
            if (::cursorGesturePadView.isInitialized) {
                cursorGesturePadView.applyColors(
                    isLight = theme.isLight,
                    overlayBgHex = theme.overlayBg,
                    accentHex = theme.accentBg,
                    candidateBgHex = theme.candidateBarBg,
                    keyTextHex = theme.keyText,
                    hintHex = theme.idleHintText
                )
            }
        }

        if (::privatePanelOverlay.isInitialized) {
            privatePanelOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            privatePanelTitle.setTextColor(Color.parseColor(theme.statusPinyinText))
            privatePanelCloseBtn.background = roundedBg(theme.secondaryAccentBg, 6)
            if (activePanel == BodyPanel.PRIVATE_PHRASES) renderPrivatePanelItems()
        }

        if (::skinPanelOverlay.isInitialized) {
            skinPanelOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            skinPanelTitle.setTextColor(Color.parseColor(theme.statusPinyinText))
            skinPanelCloseBtn.background = roundedBg(theme.secondaryAccentBg, 6)
            refreshSkinPanelButtons()
        }

        if (::voicePanelOverlay.isInitialized) {
            voicePanelOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            voiceMeterTrack.background = roundedBg(theme.meterTrackBg, 6)
            voiceVolumeBarFill.background = roundedBg(theme.meterFillBg, 6)
            voiceCancelBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 6)
            voiceCancelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            voiceDelBtn.background = keyBg("#5C1E24", "#991B1B", 6)
            voiceDelBtn.setTextColor(Color.WHITE)
            voiceBackBtn.background = keyBg(theme.secondaryAccentBg, theme.secondaryAccentPressedBg, 6)
            voiceBackBtn.setTextColor(Color.WHITE)
            if (!voiceRecorder.isActive() && !isTranscribing) {
                voicePanelStatusText.setTextColor(Color.parseColor(theme.statusPinyinText))
            }
        }

        updateKeyboardVisuals()
        updateToolbarIconTints()
        updateVoicePanelControls()
        refreshStatusBar()
    }

    private fun buildSkinPanelOverlay() {
        skinPanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        skinPanelTitle = TextView(this).apply {
            text = "选择键盘皮肤（7 色即时切换，纯本地保存）"
            textSize = 12f
            setTextColor(Color.parseColor(currentTheme.statusPinyinText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        skinPanelCloseBtn = makeMiniPill("返回键盘", currentTheme.secondaryAccentBg) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        headerRow.addView(skinPanelTitle)
        headerRow.addView(skinPanelCloseBtn)
        skinPanelOverlay.addView(headerRow)

        skinOptionButtons.clear()
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(4))
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(2))
        }

        KeyboardTheme.ALL.forEachIndexed { idx, themeItem ->
            val btn = Button(this).apply {
                isAllCaps = false
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(52)
                minimumHeight = dp(52)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                    setMargins(dp(4), dp(2), dp(4), dp(2))
                }
                setOnClickListener {
                    val curSettings = CryptoStore.loadSettings(this@PureInputMethodService)
                    CryptoStore.saveSettings(
                        this@PureInputMethodService,
                        curSettings.copy(themeId = themeItem.id)
                    )
                    applyThemeInPlace(themeItem)
                    flashStatus("已切换皮肤：${themeItem.displayName}", currentTheme.statusNormalText)
                }
            }
            skinOptionButtons.add(themeItem to btn)
            if (idx < 4) row1.addView(btn) else row2.addView(btn)
        }

        skinPanelOverlay.addView(row1)
        skinPanelOverlay.addView(row2)
        refreshSkinPanelButtons()
    }

    private fun refreshSkinPanelButtons() {
        for ((themeItem, btn) in skinOptionButtons) {
            val selected = themeItem.id == currentTheme.id
            btn.text = if (selected) "✓ ${themeItem.displayName}" else themeItem.displayName
            val textColor = if (themeItem.id == "snow") "#0F172A" else "#FFFFFF"
            btn.setTextColor(Color.parseColor(textColor))
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(themeItem.swatchHex))
                cornerRadius = dp(10).toFloat()
                if (selected) {
                    setStroke(dp(2), Color.parseColor(if (themeItem.isLight) "#2563EB" else "#FFFFFF"))
                } else {
                    setStroke(dp(1), Color.parseColor("#64748B"))
                }
            }
        }
    }

    // ==================== 14. 主键盘固定网格 ====================

    private fun initKeyboardGridOnce() {
        gridKeyButtons.clear()
        keyboardRowsContainer.removeAllViews()
        keyboardRowsContainer.isMotionEventSplittingEnabled = true

        for (rowIdx in 0 until 3) {
            val rowKeys = letterRows[rowIdx]
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isMotionEventSplittingEnabled = true
                val horizontalPad = if (rowIdx == 1) dp(14) else 0
                setPadding(horizontalPad, dp(2), horizontalPad, dp(2))
            }
            val rowBtnList = ArrayList<Button>(rowKeys.size)
            for (colIdx in rowKeys.indices) {
                val keyCode = rowKeys[colIdx]
                val weight = when (keyCode) {
                    "SHIFT", "DEL" -> 1.45f
                    else -> 1f
                }
                val r = rowIdx
                val c = colIdx
                val btn = makeKeyButton(keyCode, currentTheme.keyNormalBg, currentTheme.keyPressedBg, weight, null)

                when {
                    r == 2 && c == rowKeys.lastIndex -> {
                        attachRepeatDeleteTouch(btn)
                    }
                    r == 2 && c == 0 -> {
                        btn.setOnClickListener { handleShiftClick() }
                        btn.setOnLongClickListener {
                            lockCapsDirectly()
                            true
                        }
                    }
                    else -> {
                        attachReliableCharKeyTouch(btn, r, c)
                    }
                }

                rowBtnList.add(btn)
                rowLayout.addView(btn)
            }
            attachRowGapTouchRescue(rowLayout, rowIdx, rowBtnList)
            gridKeyButtons.add(rowBtnList)
            keyboardRowsContainer.addView(rowLayout)
        }

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(2))
        }
        numpadToggleBtn = makeKeyButton("123", currentTheme.funcKeyBg, currentTheme.funcKeyPressedBg, 1.35f) {
            if (!isEmojiSearchMode) resetComposing(commitRaw = true)
            showBodyPanel(BodyPanel.NUMPAD)
        }
        langToggleBtn = makeKeyButton("中", currentTheme.secondaryAccentBg, currentTheme.secondaryAccentPressedBg, 1.15f) {
            if (isPasswordLocked) {
                flashStatus("密码框锁定直输字符", currentTheme.statusDangerText)
                return@makeKeyButton
            }
            resetComposing(commitRaw = true)
            isChineseMode = !isChineseMode
            updateKeyboardVisuals()
            refreshStatusBar()
            if (composingPinyin.isEmpty() && !isEmojiSearchMode) showIdleStatusView()
        }
        commaBtn = makeKeyButton("，", currentTheme.keyNormalBg, currentTheme.keyPressedBg, 0.9f) {
            if (isEmojiSearchMode) {
                exitEmojiSearchMode(showIdle = true)
                return@makeKeyButton
            }
            val ch = if (isChineseMode) "，" else ","
            flushComposingBeforePunctuation()
            currentInputConnection?.commitText(ch, 1)
            lastCommittedWord = null
            sessionCommittedPrefix = ""
            showIdleStatusView()
        }
        spaceBtn = makeKeyButton("空格", currentTheme.keyNormalBg, currentTheme.keyPressedBg, 3.4f) {
            handleSpaceKey()
        }
        periodBtn = makeKeyButton("。", currentTheme.keyNormalBg, currentTheme.keyPressedBg, 0.9f) {
            if (isEmojiSearchMode) {
                exitEmojiSearchMode(showIdle = true)
                return@makeKeyButton
            }
            val ch = if (isChineseMode) "。" else "."
            flushComposingBeforePunctuation()
            currentInputConnection?.commitText(ch, 1)
            lastCommittedWord = null
            sessionCommittedPrefix = ""
            showIdleStatusView()
        }
        enterBtn = makeKeyButton("回车", currentTheme.accentBg, currentTheme.accentPressedBg, 1.6f) {
            handleEnterKey()
        }

        bottomRow.addView(numpadToggleBtn)
        bottomRow.addView(langToggleBtn)
        bottomRow.addView(commaBtn)
        bottomRow.addView(spaceBtn)
        bottomRow.addView(periodBtn)
        bottomRow.addView(enterBtn)
        keyboardRowsContainer.addView(bottomRow)
    }

    /**
     * 高容错字母键触摸响应：
     * 解决原生 Button.setOnClickListener 在快速打字/拇指轻微滑动出按键边界时吞掉按键的问题，
     * 并保持双手多指交替快打的独立事件分发。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachReliableCharKeyTouch(btn: Button, row: Int, col: Int) {
        val cancelSlop = dp(46).toFloat()
        var downX = 0f
        var downY = 0f
        var armed = false
        btn.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    downX = event.x
                    downY = event.y
                    armed = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (armed) {
                        val dist = kotlin.math.hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                        if (dist > cancelSlop) {
                            armed = false
                            view.isPressed = false
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val shouldFire = armed
                    armed = false
                    view.isPressed = false
                    if (shouldFire) {
                        handleGridCharPress(row, col)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    armed = false
                    view.isPressed = false
                    true
                }
                else -> false
            }
        }
    }

    /**
     * 按键缝隙与两侧留白兜底吸附：
     * 手指不小心点到两个字母间的 4dp 缝隙或中排 a/l 两侧 14dp 边距时，自动吸附到最近字母键，消除盲区。
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachRowGapTouchRescue(rowLayout: LinearLayout, rowIdx: Int, rowBtns: List<Button>) {
        val cancelSlop = dp(46).toFloat()
        var targetCol = -1
        var downX = 0f
        var downY = 0f
        rowLayout.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val tx = event.x
                    var bestCol = -1
                    var bestDist = Float.MAX_VALUE
                    for (c in rowBtns.indices) {
                        // 第 3 行跳过 SHIFT 和 DEL，缝隙吸附仅触发字母键，避免误删或误切大小写
                        if (rowIdx == 2 && (c == 0 || c == rowBtns.lastIndex)) continue
                        val b = rowBtns[c]
                        if (b.width <= 0) continue
                        val center = (b.left + b.right) * 0.5f
                        val d = kotlin.math.abs(tx - center)
                        if (d < bestDist) {
                            bestDist = d
                            bestCol = c
                        }
                    }
                    if (bestCol >= 0) {
                        targetCol = bestCol
                        downX = event.x
                        downY = event.y
                        rowBtns[bestCol].isPressed = true
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    if (targetCol in rowBtns.indices) {
                        val dist = kotlin.math.hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                        if (dist > cancelSlop) {
                            rowBtns[targetCol].isPressed = false
                            targetCol = -1
                        }
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    val firedCol = targetCol
                    targetCol = -1
                    if (firedCol in rowBtns.indices) {
                        rowBtns[firedCol].isPressed = false
                        handleGridCharPress(rowIdx, firedCol)
                        true
                    } else {
                        false
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (targetCol in rowBtns.indices) {
                        rowBtns[targetCol].isPressed = false
                    }
                    targetCol = -1
                    true
                }
                else -> false
            }
        }
    }

    private fun updateKeyboardVisuals() {
        if (gridKeyButtons.isEmpty()) return
        val t = currentTheme
        val showUpper = !isChineseMode && (shiftState != ShiftState.LOWER)

        for (r in 0 until 3) {
            val rowBtns = gridKeyButtons[r]
            val keys = letterRows[r]
            for (c in rowBtns.indices) {
                val btn = rowBtns[c]
                val rawKey = keys[c]
                when {
                    r == 2 && c == 0 -> {
                        when (shiftState) {
                            ShiftState.LOWER -> {
                                btn.text = "⇧"
                                btn.textSize = 16f
                                btn.typeface = Typeface.DEFAULT
                                btn.setTextColor(Color.parseColor(t.funcKeyText))
                                btn.background = keyBg(t.funcKeyBg, t.funcKeyPressedBg, 6)
                            }
                            ShiftState.SHIFT_ONCE -> {
                                btn.text = "⇧"
                                btn.textSize = 16f
                                btn.typeface = Typeface.DEFAULT_BOLD
                                btn.setTextColor(Color.parseColor(t.accentText))
                                btn.background = keyBg(t.accentBg, t.accentPressedBg, 6)
                            }
                            ShiftState.CAPS_LOCK -> {
                                btn.text = "⇪锁定"
                                btn.textSize = 12f
                                btn.typeface = Typeface.DEFAULT_BOLD
                                btn.setTextColor(Color.parseColor(t.accentText))
                                btn.background = keyBg(t.capsLockBg, t.accentPressedBg, 6)
                            }
                        }
                    }
                    r == 2 && c == rowBtns.lastIndex -> {
                        btn.text = "⌫"
                        btn.textSize = 16f
                        btn.setTextColor(Color.parseColor(t.funcKeyText))
                        btn.background = keyBg(t.funcKeyBg, "#991B1B", 6)
                    }
                    else -> {
                        val display = if (showUpper && rawKey.length == 1) rawKey.uppercase() else rawKey
                        if (btn.text.toString() != display) {
                            btn.text = display
                        }
                        btn.textSize = 17f
                        btn.setTextColor(Color.parseColor(t.keyText))
                        btn.background = keyBg(t.keyNormalBg, t.keyPressedBg, 6)
                    }
                }
            }
        }

        numpadToggleBtn.setTextColor(Color.parseColor(t.funcKeyText))
        numpadToggleBtn.background = keyBg(t.funcKeyBg, t.funcKeyPressedBg, 6)

        langToggleBtn.text = if (isChineseMode) (if (isTraditionalInput) "繁" else "中") else "EN"
        langToggleBtn.setTextColor(Color.parseColor(if (isChineseMode) t.accentText else t.funcKeyText))
        langToggleBtn.background = keyBg(
            if (isChineseMode) t.secondaryAccentBg else t.funcKeyBg,
            t.secondaryAccentPressedBg,
            6
        )

        commaBtn.text = if (isChineseMode) "，" else ","
        commaBtn.setTextColor(Color.parseColor(t.keyText))
        commaBtn.background = keyBg(t.keyNormalBg, t.keyPressedBg, 6)

        periodBtn.text = if (isChineseMode) "。" else "."
        periodBtn.setTextColor(Color.parseColor(t.keyText))
        periodBtn.background = keyBg(t.keyNormalBg, t.keyPressedBg, 6)

        spaceBtn.text = when {
            isEmojiSearchMode -> "空格 (表情搜索中)"
            isChineseMode -> if (isTraditionalInput) "空格 (繁體)" else "空格"
            shiftState == ShiftState.CAPS_LOCK -> "SPACE (大写固定)"
            else -> "SPACE"
        }
        spaceBtn.setTextColor(Color.parseColor(t.keyText))
        spaceBtn.background = keyBg(t.keyNormalBg, t.keyPressedBg, 6)

        enterBtn.text = resolveEnterKeyLabel()
        enterBtn.setTextColor(Color.parseColor(t.accentText))
        enterBtn.background = keyBg(t.accentBg, t.accentPressedBg, 6)
    }

    // ==================== 15. 大屏离线语音面板 ====================

    private fun buildVoicePanelOverlay() {
        voicePanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        voicePanelStatusText = TextView(this).apply {
            text = "离线大屏语音输入 · 长句完整识别（最长 90 秒）"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(currentTheme.statusPinyinText))
            setPadding(0, dp(2), 0, dp(8))
        }
        voicePanelOverlay.addView(voicePanelStatusText)

        voiceMeterTrack = FrameLayout(this).apply {
            background = roundedBg(currentTheme.meterTrackBg, 6)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply { bottomMargin = dp(12) }
        }
        voiceVolumeBarFill = View(this).apply {
            background = roundedBg(currentTheme.meterFillBg, 6)
            layoutParams = FrameLayout.LayoutParams(dp(8), FrameLayout.LayoutParams.MATCH_PARENT)
        }
        voiceMeterTrack.addView(voiceVolumeBarFill)
        voicePanelOverlay.addView(voiceMeterTrack)

        voiceMainActionBtn = Button(this).apply {
            text = "🎙 点此开始说话"
            isAllCaps = false
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = keyBg(currentTheme.accentBg, currentTheme.accentPressedBg, 26)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply {
                setMargins(dp(16), dp(2), dp(16), dp(8))
            }
            setOnClickListener {
                if (voiceRecorder.isActive()) {
                    finishVoiceAndTranscribe()
                } else {
                    pendingVoiceForTranslate = false
                    startVoiceCapture(openVoiceOverlay = true)
                }
            }
        }
        voicePanelOverlay.addView(voiceMainActionBtn)

        val bottomTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        voiceCancelBtn = makeKeyButton("取消重录", currentTheme.funcKeyBg, currentTheme.funcKeyPressedBg, 1f) {
            voiceRecorder.cancelAndWipe()
            updateVoiceVolumeBar(0f)
            hideTransientStatus()
            updateVoicePanelControls()
            updateToolbarIconTints()
            refreshStatusBar()
            voicePanelStatusText.text = "已清空录音缓存，可随时重新说话"
            voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.idleHintText))
        }

        voiceDelBtn = makeKeyButton("⌫ 删字", "#5C1E24", "#991B1B", 0.9f, null)
        attachRepeatDeleteTouch(voiceDelBtn)

        voiceAutoStopToggleBtn = makeKeyButton("自动停:关", currentTheme.funcKeyBg, currentTheme.funcKeyPressedBg, 1.15f) {
            voiceAutoStopOnSilence = !voiceAutoStopOnSilence
            val old = CryptoStore.loadSettings(this)
            CryptoStore.saveSettings(this, old.copy(voiceAutoStopOnSilence = voiceAutoStopOnSilence))
            updateVoicePanelControls()
            val tip = if (voiceAutoStopOnSilence) "已开：15秒内无语音输入自动识别" else "已关：说再长也不中途打断，手动点识别"
            voicePanelStatusText.text = tip
            voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusWarnText))
        }

        voiceBackBtn = makeKeyButton("返回键盘", currentTheme.secondaryAccentBg, currentTheme.secondaryAccentPressedBg, 1f) {
            showBodyPanel(BodyPanel.QWERTY)
        }

        bottomTools.addView(voiceCancelBtn)
        bottomTools.addView(voiceDelBtn)
        bottomTools.addView(voiceAutoStopToggleBtn)
        bottomTools.addView(voiceBackBtn)
        voicePanelOverlay.addView(bottomTools)
    }

    private fun openVoicePanelAndListen(autoStart: Boolean) {
        if (isVoiceLocked) {
            flashStatus("安全熔断中：已禁用语音", currentTheme.statusDangerText)
            return
        }
        showBodyPanel(BodyPanel.VOICE_PANEL)
        if (autoStart && !voiceRecorder.isActive() && !isTranscribing) {
            startVoiceCapture(openVoiceOverlay = true)
        }
    }

    private fun updateVoiceVolumeBar(level: Float) {
        if (!::voiceVolumeBarFill.isInitialized) return
        val parent = voiceVolumeBarFill.parent as? View ?: return
        val maxW = parent.width
        if (maxW <= 0) return
        val targetW = maxOf(dp(8), (maxW * level.coerceIn(0f, 1f)).toInt())
        val lp = voiceVolumeBarFill.layoutParams
        if (lp.width != targetW) {
            lp.width = targetW
            voiceVolumeBarFill.layoutParams = lp
        }
    }

    private fun updateVoicePanelControls() {
        if (!::voiceMainActionBtn.isInitialized) return
        val t = currentTheme
        voiceAutoStopToggleBtn.text = if (voiceAutoStopOnSilence) "自动停:开" else "自动停:关"
        voiceAutoStopToggleBtn.setTextColor(Color.parseColor(if (voiceAutoStopOnSilence) t.accentText else t.funcKeyText))
        voiceAutoStopToggleBtn.background = keyBg(
            if (voiceAutoStopOnSilence) t.accentBg else t.funcKeyBg,
            t.funcKeyPressedBg,
            6
        )

        if (::statusStopVoiceBtn.isInitialized) {
            statusStopVoiceBtn.visibility = if (voiceRecorder.isActive()) View.VISIBLE else View.GONE
        }

        when {
            voiceRecorder.isActive() -> {
                voiceMainActionBtn.text = "⏹ 说完了 · 点此识别上屏"
                voiceMainActionBtn.background = keyBg("#DC2626", "#B91C1C", 28)
            }
            isTranscribing -> {
                voiceMainActionBtn.text = "⏳ 离线分段识别中..."
                voiceMainActionBtn.background = keyBg(t.accentBg, t.accentPressedBg, 28)
            }
            else -> {
                voiceMainActionBtn.text = "🎙 点此开始说话"
                voiceMainActionBtn.background = keyBg(t.accentBg, t.accentPressedBg, 28)
            }
        }
    }

    // ==================== 16. 私密直输面板 ====================

    private fun buildPrivatePanelOverlay() {
        privatePanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        privatePanelTitle = TextView(this).apply {
            text = "私密直输（AES 本地加密，直接上屏不走剪贴板）"
            textSize = 12f
            setTextColor(Color.parseColor(currentTheme.statusPinyinText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        privatePanelCloseBtn = makeMiniPill("返回键盘", currentTheme.secondaryAccentBg) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        headerRow.addView(privatePanelTitle)
        headerRow.addView(privatePanelCloseBtn)
        privatePanelOverlay.addView(headerRow)

        val hScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        privatePanelList = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hScroll.addView(privatePanelList)
        privatePanelOverlay.addView(hScroll)
    }

    private fun renderPrivatePanelItems() {
        privatePanelList.removeAllViews()
        if (cachedPhrases.isEmpty()) {
            privatePanelList.addView(TextView(this).apply {
                text = "暂无私有短语，请在主界面添加"
                textSize = 13f
                setTextColor(Color.parseColor(currentTheme.idleHintText))
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            return
        }
        for (phrase in cachedPhrases) {
            val preview = if (phrase.length > 16) phrase.take(16) + "…" else phrase
            val chip = Button(this).apply {
                text = preview
                isAllCaps = false
                textSize = 13f
                setTextColor(Color.parseColor(currentTheme.keyText))
                background = keyBg(currentTheme.keyNormalBg, currentTheme.keyPressedBg, 8)
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(40)
                ).apply { setMargins(dp(4), 0, dp(4), 0) }
                setOnClickListener {
                    currentInputConnection?.commitText(phrase, 1)
                    flashStatus("已直写上屏(未走剪贴板)", currentTheme.statusNormalText)
                }
            }
            privatePanelList.addView(chip)
        }
    }

    // ==================== 17. 退格键三段加速连删（支持拼音光标位置删改） ====================

    private fun stopDeleteRepeat() {
        isDeleteHeld = false
        deleteRepeatCount = 0
        uiHandler.removeCallbacks(deleteRepeatRunnable)
    }

    private fun performDeleteTick(repeatCount: Int, refreshPredictAfter: Boolean) {
        if (isEmojiSearchMode) {
            if (emojiSearchQuery.isNotEmpty()) {
                if (repeatCount >= 10) {
                    emojiSearchQuery.clear()
                } else {
                    emojiSearchQuery.deleteCharAt(emojiSearchQuery.length - 1)
                }
                updateEmojiSearchResultsAsync()
            } else {
                exitEmojiSearchMode(showIdle = true)
            }
            return
        }

        val ic = currentInputConnection ?: return
        finalizePendingAsrDraft(finishHostComposing = true)
        if (composingPinyin.isNotEmpty()) {
            if (repeatCount >= 10) {
                composingPinyin.clear()
                composingCursorPos = 0
            } else if (composingCursorPos > 0) {
                val delPos = (composingCursorPos - 1).coerceIn(0, composingPinyin.length - 1)
                composingPinyin.deleteCharAt(delPos)
                composingCursorPos = delPos
            } else {
                composingPinyin.deleteCharAt(composingPinyin.length - 1)
                composingCursorPos = composingPinyin.length
            }
            expandedSelectedSyllable = null
            expandedPageIndex = 0
            if (composingPinyin.isEmpty()) {
                ic.setComposingText("", 1)
                ic.finishComposingText()
                activePinyinCandidates = emptyList()
                expandedCandidates = emptyList()
                sessionCommittedPrefix = ""
                if (activePanel == BodyPanel.PINYIN_EXPANDED) {
                    showBodyPanel(BodyPanel.QWERTY)
                }
                refreshStatusBar()
                showIdleStatusView()
            } else {
                updatePinyinCandidatesAsync()
                if (activePanel == BodyPanel.PINYIN_EXPANDED) {
                    refreshExpandedPinyinDataAsync()
                }
            }
            return
        }

        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            val graphemeSteps = if (repeatCount >= 32) 2 else 1
            val before = ic.getTextBeforeCursor(24, 0)?.toString().orEmpty()
            val delUtf16Len = if (before.isNotEmpty()) {
                computeTrailingGraphemeUtf16Len(before, graphemeSteps)
            } else {
                graphemeSteps
            }
            ic.deleteSurroundingText(delUtf16Len, 0)
        }
        lastCommittedWord = null
        sessionCommittedPrefix = ""
        if (activePanel == BodyPanel.QWERTY) {
            showIdleStatusView()
        }
    }

    /**
     * 按完整字素簇 (Grapheme Cluster) 计算末尾 N 个字符/表情的实际 UTF-16 长度，
     * 确保 ❤️、😀、🇸🇬、❤️‍🔥 等多码元/ZWJ 复合表情按一次 ⌫ 即完整删除不裂开。
     */
    private fun computeTrailingGraphemeUtf16Len(text: String, graphemeCount: Int): Int {
        if (text.isEmpty()) return 1
        return try {
            val it = BreakIterator.getCharacterInstance()
            it.setText(text)
            var pos = text.length
            var steps = 0
            while (steps < graphemeCount && pos > 0) {
                val prev = it.preceding(pos)
                if (prev == BreakIterator.DONE) {
                    pos = 0
                    break
                }
                pos = prev
                steps++
            }
            (text.length - pos).coerceAtLeast(1)
        } catch (_: Exception) {
            minOf(graphemeCount, text.length)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachRepeatDeleteTouch(btn: Button) {
        btn.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    stopDeleteRepeat()
                    isDeleteHeld = true
                    deleteRepeatCount = 0
                    performDeleteTick(repeatCount = 0, refreshPredictAfter = false)
                    if (activePanel == BodyPanel.CURSOR_EDIT) {
                        if (isSelectAllCutReady || hasActiveTextSelection) {
                            isSelectAllCutReady = false
                            hasActiveTextSelection = false
                            updateSelectAllCutBtnStyle()
                        }
                        if (isCursorSelectMode) {
                            isCursorSelectMode = false
                            CursorController.resetAnchor()
                            updateCursorSelectBtnStyle()
                        }
                        refreshCursorPreview()
                    }
                    uiHandler.postDelayed(deleteRepeatRunnable, 320L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    stopDeleteRepeat()
                    if (activePanel == BodyPanel.CURSOR_EDIT) {
                        refreshCursorPreview()
                    } else if (!isEmojiSearchMode && composingPinyin.isEmpty() && activePanel == BodyPanel.QWERTY) {
                        showIdleStatusView()
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ==================== 18. 离线 SenseVoice 长句语音控制 ====================

    private fun handleQuickVoiceTap() {
        if (isVoiceLocked) {
            flashStatus("安全熔断中：已禁用语音", currentTheme.statusDangerText)
            return
        }
        if (isTranscribing) return
        if (voiceRecorder.isActive()) {
            finishVoiceAndTranscribe()
        } else {
            startVoiceCapture(openVoiceOverlay = (activePanel == BodyPanel.VOICE_PANEL))
        }
    }

    private fun startVoiceCapture(openVoiceOverlay: Boolean) {
        if (isVoiceLocked || isTranscribing) return

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            flashStatus("请先在主界面授予本地录音权限", currentTheme.statusWarnText)
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("request_audio_perm", true)
            }
            startActivity(intent)
            return
        }

        if (!asrEngine.isModelBundled()) {
            flashStatus("未检测到内置语音模型", currentTheme.statusDangerText)
            return
        }

        finalizePendingAsrDraft(finishHostComposing = true)
        if (composingPinyin.isNotEmpty()) {
            resetComposing(commitRaw = true)
        }

        uiHandler.removeCallbacks(idleReleaseRunnable)
        uiHandler.removeCallbacks(statusRestoreRunnable)

        val autoStop = voiceAutoStopOnSilence
        val started = voiceRecorder.start(
            autoStopOnSilence = autoStop,
            onProgress = { sec, level, speaking ->
                uiHandler.post {
                    if (voiceRecorder.isActive()) {
                        val icon = if (speaking) "● 说话中" else "● 聆听中"
                        val color = if (speaking) currentTheme.statusDangerText else currentTheme.statusWarnText
                        showTransientStatus(String.format("%s %.1fs", icon, sec), color, showStopBtn = true)
                        if (activePanel == BodyPanel.VOICE_PANEL) {
                            voicePanelStatusText.text = String.format("%s %.1fs / 最长90秒", icon, sec)
                            voicePanelStatusText.setTextColor(Color.parseColor(color))
                            updateVoiceVolumeBar(level)
                        }
                    }
                }
            },
            onAutoSilenceStop = {
                uiHandler.post {
                    if (!isTranscribing) finishVoiceAndTranscribe()
                }
            },
            onError = { err ->
                uiHandler.post {
                    updateVoiceVolumeBar(0f)
                    updateVoicePanelControls()
                    updateToolbarIconTints()
                    flashStatus(err, currentTheme.statusDangerText)
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = err
                        voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusDangerText))
                    }
                }
            }
        )

        if (started) {
            if (openVoiceOverlay && activePanel != BodyPanel.VOICE_PANEL) {
                showBodyPanel(BodyPanel.VOICE_PANEL)
            }
            updateVoicePanelControls()
            updateToolbarIconTints()
            showTransientStatus("● 正在聆听...（可连续说长句）", currentTheme.statusDangerText, showStopBtn = true)
            if (activePanel == BodyPanel.VOICE_PANEL) {
                voicePanelStatusText.text = "● 正在聆听... 放心说完整长句，说完点下方红色按钮"
                voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusDangerText))
            }
            if (!asrEngine.isLoaded()) {
                safeExecute(voiceExecutor) {
                    asrEngine.ensureLoaded { msg ->
                        uiHandler.post {
                            if (!voiceRecorder.isActive() && isTranscribing) {
                                statusView.text = "● $msg"
                                if (activePanel == BodyPanel.VOICE_PANEL) voicePanelStatusText.text = msg
                            }
                        }
                    }
                }
            }
        }
    }

    private fun finishVoiceAndTranscribe() {
        if (isTranscribing) return
        isTranscribing = true
        updateVoiceVolumeBar(0f)
        updateVoicePanelControls()
        updateToolbarIconTints()
        showTransientStatus("● 离线识别中...", currentTheme.statusPinyinText, showStopBtn = false)
        if (activePanel == BodyPanel.VOICE_PANEL) {
            voicePanelStatusText.text = "● 离线识别中（长句自动分段）..."
            voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusPinyinText))
        }

        safeExecute(voiceExecutor) {
            val samples = voiceRecorder.stopAndTakeSamples()
            if (samples.isEmpty()) {
                uiHandler.post {
                    isTranscribing = false
                    pendingVoiceForTranslate = false
                    hideTransientStatus()
                    updateVoicePanelControls()
                    updateToolbarIconTints()
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = "未检测到有效人声，请靠近麦克风重试"
                        voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.idleHintText))
                    }
                }
                return@safeExecute
            }

            val loadRes = asrEngine.ensureLoaded { msg ->
                uiHandler.post {
                    statusView.text = "● $msg"
                    if (activePanel == BodyPanel.VOICE_PANEL) voicePanelStatusText.text = msg
                }
            }
            if (loadRes.isFailure) {
                samples.fill(0f)
                val msg = loadRes.exceptionOrNull()?.message ?: "模型加载失败"
                uiHandler.post {
                    isTranscribing = false
                    pendingVoiceForTranslate = false
                    updateVoicePanelControls()
                    updateToolbarIconTints()
                    flashStatus(msg, currentTheme.statusDangerText, durationMs = 6000L)
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = msg
                        voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusDangerText))
                    }
                }
                return@safeExecute
            }

            val simplifiedNorm: ((String) -> String)? = if (!isTraditionalInput) {
                { s -> translator.convertSimplifiedTraditional(s, toTraditional = false) }
            } else {
                null
            }
            val recRes = asrEngine.transcribe(samples, toSimplifiedNormalizer = simplifiedNorm) { cur, total ->
                uiHandler.post {
                    val progressMsg = "离线长句识别中 ($cur/$total)..."
                    statusView.text = "● $progressMsg"
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = "● $progressMsg"
                    }
                }
            }

            val rawDraft = if (recRes.isSuccess) recRes.getOrNull().orEmpty() else ""
            val doCsc = enableVoiceCscCorrection && rawDraft.length >= 2 && !isVoiceLocked
            val doLiveUnderline = doCsc && voiceCscLiveUnderline && !(pendingVoiceForTranslate && activePanel == BodyPanel.TRANSLATE)

            if (doLiveUnderline) {
                val cscGen = asrCorrectionGen.incrementAndGet()
                val draftOut = maybeConvertOutputText(rawDraft)
                uiHandler.post {
                    if (isServiceDestroyed || isVoiceLocked || asrCorrectionGen.get() != cscGen) return@post
                    lastAsrComposingSetMs = SystemClock.uptimeMillis()
                    pendingAsrDraft = draftOut
                    currentInputConnection?.setComposingText(draftOut, 1)
                    showTransientStatus("● 离线二遍纠错中...", currentTheme.statusPinyinText, showStopBtn = false)
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = "● 正在离线语义纠错..."
                        voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusPinyinText))
                    }
                }

                val corrected = cscEngine.correct(rawDraft, pinyinEngine, predictEngine)
                val finalOut = maybeConvertOutputText(corrected)
                val changed = corrected != rawDraft

                uiHandler.post {
                    isTranscribing = false
                    pendingVoiceForTranslate = false
                    updateVoicePanelControls()
                    updateToolbarIconTints()
                    if (!isServiceDestroyed && asrCorrectionGen.get() == cscGen && pendingAsrDraft != null && !isVoiceLocked) {
                        pendingAsrDraft = null
                        lastAsrComposingSetMs = 0L
                        currentInputConnection?.commitText(finalOut, 1)
                        lastCommittedWord = corrected.takeLast(minOf(4, corrected.length))
                        hideTransientStatus()
                        if (activePanel == BodyPanel.VOICE_PANEL) {
                            voicePanelStatusText.text = if (changed) {
                                "✓ 已纠错上屏（${finalOut.length}字）"
                            } else {
                                "✓ 已上屏（${finalOut.length}字），可直接继续点下面说下一句"
                            }
                            voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusNormalText))
                        } else {
                            showIdleStatusView()
                        }
                    }
                    uiHandler.removeCallbacks(idleReleaseRunnable)
                    uiHandler.postDelayed(idleReleaseRunnable, 180_000L)
                }
                return@safeExecute
            }

            // 静默模式（纠完一次性上屏）或纠错开关关闭 / 语音翻译场景
            val finalRaw = if (doCsc) cscEngine.correct(rawDraft, pinyinEngine, predictEngine) else rawDraft
            val cscChanged = doCsc && finalRaw != rawDraft

            uiHandler.post {
                isTranscribing = false
                val forTranslate = pendingVoiceForTranslate
                pendingVoiceForTranslate = false
                hideTransientStatus()
                updateVoicePanelControls()
                updateToolbarIconTints()
                if (recRes.isSuccess) {
                    if (finalRaw.isNotEmpty() && !isVoiceLocked) {
                        if (forTranslate && activePanel == BodyPanel.TRANSLATE) {
                            transSourceText = finalRaw
                            transSourceCharLen = 0
                            runOfflineTranslationAsync()
                        } else {
                            val outText = maybeConvertOutputText(finalRaw)
                            currentInputConnection?.commitText(outText, 1)
                            lastCommittedWord = finalRaw.takeLast(minOf(4, finalRaw.length))
                            if (activePanel == BodyPanel.VOICE_PANEL) {
                                voicePanelStatusText.text = if (cscChanged) {
                                    "✓ 已纠错上屏（${outText.length}字）"
                                } else {
                                    "✓ 已上屏（${outText.length}字），可直接继续点下面说下一句"
                                }
                                voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusNormalText))
                            } else {
                                showIdleStatusView()
                            }
                        }
                    } else {
                        if (activePanel == BodyPanel.VOICE_PANEL) {
                            voicePanelStatusText.text = "未识别出文字，请再试一次"
                            voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.idleHintText))
                        }
                    }
                } else {
                    val err = recRes.exceptionOrNull()?.message ?: "识别失败"
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = err
                        voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusDangerText))
                    }
                }
                uiHandler.removeCallbacks(idleReleaseRunnable)
                uiHandler.postDelayed(idleReleaseRunnable, 180_000L)
            }
        }
    }

    /**
     * 若离线语音二遍纠错的下划线草稿仍处于未定稿状态，立即定稿并作废在途纠错回调。
     */
    private fun finalizePendingAsrDraft(finishHostComposing: Boolean) {
        if (pendingAsrDraft == null) return
        asrCorrectionGen.incrementAndGet()
        pendingAsrDraft = null
        lastAsrComposingSetMs = 0L
        if (finishHostComposing) {
            currentInputConnection?.finishComposingText()
        }
        if (!voiceRecorder.isActive() && !isTranscribing) {
            hideTransientStatus()
        }
    }

    // ==================== 19. 零闪烁拼音与 40+ 下文联想 ====================

    private fun updatePinyinCandidatesAsync() {
        val py = composingPinyin.toString()
        if (py.isEmpty()) {
            pinyinQueryGen.incrementAndGet()
            activePinyinCandidates = emptyList()
            refreshStatusBar()
            showIdleStatusView()
            return
        }
        val formattedForHost = pinyinEngine.segmentSyllables(py).joinToString("'")
        lastComposingSetMs = SystemClock.uptimeMillis()
        currentInputConnection?.setComposingText(formattedForHost.ifEmpty { py }, 1)

        val gen = pinyinQueryGen.incrementAndGet()
        val ctxBefore = if (!isSensitiveLocked) {
            val hostBefore = currentInputConnection?.getTextBeforeCursor(12, 0)?.toString().orEmpty()
            // 去掉当前 composingText，只保留光标前的真实上文
            val stripped = if (formattedForHost.isNotEmpty() && hostBefore.endsWith(formattedForHost)) {
                hostBefore.dropLast(formattedForHost.length)
            } else {
                hostBefore
            }
            if (stripped.isNotEmpty()) stripped else lastCommittedWord.orEmpty()
        } else {
            ""
        }

        safeExecute(pinyinExecutor) {
            if (pinyinQueryGen.get() != gen) return@safeExecute
            val scorer: ((String, String) -> Int)? = if (!isSensitiveLocked) {
                { prev, cand -> predictEngine.scoreTransition(prev, cand) }
            } else {
                null
            }
            val list = pinyinEngine.query(py, CANDIDATE_POOL_SIZE, ctxBefore, scorer)
            if (pinyinQueryGen.get() != gen) return@safeExecute
            val err = pinyinEngine.lastError
            uiHandler.post {
                if (pinyinQueryGen.get() != gen || composingPinyin.toString() != py) return@post
                activePinyinCandidates = list
                if (list.isEmpty() && !err.isNullOrEmpty()) {
                    flashStatus("词库异常: $err", currentTheme.statusDangerText)
                    return@post
                }
                renderPinyinCandidatesInPlace(list)
            }
        }
    }

    private fun renderPinyinCandidatesInPlace(list: List<PinyinCandidate>) {
        showingPinyinMode = true
        // 1. 先就地刷新全部候选芯片文本与可见性，避免先显示旧内容再重排造成闪动
        if (list.isEmpty()) {
            val raw = composingPinyin.toString()
            for (i in 0 until CANDIDATE_POOL_SIZE) {
                val chip = candidatePool[i]
                if (i == 0 && raw.isNotEmpty()) {
                    if (chip.text.toString() != raw) chip.text = raw
                    styleCandidateChip(chip, highlight = true)
                    if (chip.visibility != View.VISIBLE) chip.visibility = View.VISIBLE
                } else if (chip.visibility != View.GONE) {
                    chip.visibility = View.GONE
                }
            }
        } else {
            val count = minOf(list.size, CANDIDATE_POOL_SIZE)
            for (i in 0 until CANDIDATE_POOL_SIZE) {
                val chip = candidatePool[i]
                if (i < count) {
                    val label = maybeConvertOutputText(list[i].text)
                    if (chip.text.toString() != label) chip.text = label
                    styleCandidateChip(chip, highlight = (i == 0))
                    if (chip.visibility != View.VISIBLE) chip.visibility = View.VISIBLE
                } else if (chip.visibility != View.GONE) {
                    chip.visibility = View.GONE
                }
            }
        }

        // 2. 芯片就绪后一次性切换可见层并回滚起点
        candidateExpandBtn.visibility = View.VISIBLE
        val expLabel = if (activePanel == BodyPanel.PINYIN_EXPANDED) "∧" else "∨"
        if (candidateExpandBtn.text.toString() != expLabel) candidateExpandBtn.text = expLabel
        predictionRowWrapper.visibility = View.GONE
        candDismissBtn.visibility = View.GONE
        if (!voiceRecorder.isActive() && !isTranscribing) {
            transientStatusRow.visibility = View.GONE
            iconToolbar.visibility = View.GONE
            if (activePanel == BodyPanel.PINYIN_EXPANDED) {
                candidateRowWrapper.visibility = View.GONE
                pyExpTopBar.visibility = View.VISIBLE
            } else {
                pyExpTopBar.visibility = View.GONE
                candidateRowWrapper.visibility = View.VISIBLE
            }
        }
        if (candidateScroll.scrollX != 0) candidateScroll.scrollTo(0, 0)
    }

    private fun commitPinyinCandidate(cand: PinyinCandidate, fromExpandedPanel: Boolean) {
        val ic = currentInputConnection ?: return
        val prevWord = lastCommittedWord
        val rawWord = cand.text
        val outWord = maybeConvertOutputText(rawWord)

        val remain = if (cand.consumedLen < composingPinyin.length) {
            composingPinyin.substring(cand.consumedLen)
        } else {
            ""
        }

        pinyinQueryGen.incrementAndGet()
        ic.commitText(outWord, 1)

        lastCommittedWord = rawWord
        val combinedAutoPhrase = sessionAutoPhraseRaw + rawWord
        val combinedSegCount = sessionAutoPhraseSegCount + 1
        composingPinyin.clear()

        if (remain.isNotEmpty()) {
            sessionCommittedPrefix = (sessionCommittedPrefix + outWord).takeLast(8)
            sessionAutoPhraseRaw = combinedAutoPhrase.takeLast(8)
            sessionAutoPhraseSegCount = combinedSegCount
            composingPinyin.append(remain)
            composingCursorPos = composingPinyin.length
            // 先查剩余拼音候选，再排队记录词频，防止选词瞬间被后台学习/清缓存阻塞闪动
            updatePinyinCandidatesAsync()
            if (fromExpandedPanel || activePanel == BodyPanel.PINYIN_EXPANDED) {
                refreshExpandedPinyinDataAsync()
            }
        } else {
            sessionCommittedPrefix = ""
            sessionAutoPhraseRaw = ""
            sessionAutoPhraseSegCount = 0
            composingCursorPos = 0
            activePinyinCandidates = emptyList()
            expandedCandidates = emptyList()
            expandedSelectedSyllable = null
            if (activePanel == BodyPanel.PINYIN_EXPANDED) {
                showBodyPanel(BodyPanel.QWERTY)
            }
            // 先立即触发联想刷新（命中内存缓存可 0ms 同帧直出，彻底消除按空格时候选栏闪动）
            val hostBefore = ic.getTextBeforeCursor(18, 0)?.toString().orEmpty()
            val effectiveBefore = if (hostBefore.endsWith(outWord)) {
                hostBefore
            } else {
                (hostBefore + outWord).takeLast(18)
            }
            refreshPredictionsAsync(rawWord, effectiveBefore)

            // 自动造词放在联想之后异步入库
            if (!isSensitiveLocked && combinedSegCount >= 2 && combinedAutoPhrase.length in 2..6 &&
                combinedAutoPhrase.all { it in '\u4e00'..'\u9fff' }
            ) {
                val learnedPhrase = combinedAutoPhrase
                safeExecute(pinyinExecutor) {
                    val tokens = pinyinEngine.inferPinyinTokens(learnedPhrase)
                    if (tokens != null) {
                        CryptoStore.learnAutoPhrase(applicationContext, learnedPhrase, tokens)
                        pinyinEngine.reloadUserFreq()
                    }
                }
            }
        }

        // 后台词频与个人 Bigram 学习排在候选/联想之后，并使用增量更新不清空全局预测缓存
        if (!isSensitiveLocked) {
            safeExecute(pinyinExecutor) {
                CryptoStore.recordUserWord(applicationContext, rawWord)
                pinyinEngine.reloadUserFreq()
            }
            if (!prevWord.isNullOrEmpty()) {
                safeExecute(predictExecutor) {
                    CryptoStore.recordUserBigram(applicationContext, prevWord, rawWord)
                    predictEngine.recordLearnedBigramInMemory(prevWord, rawWord)
                }
            }
        }
    }

    private fun refreshPredictionsAsync(anchorWord: String?, precomputedBefore: String? = null) {
        if (!isChineseMode || isEmojiSearchMode || isSensitiveLocked || composingPinyin.isNotEmpty() || activePanel != BodyPanel.QWERTY) {
            if (!isEmojiSearchMode) showIdleStatusView()
            return
        }
        if (anchorWord.isNullOrEmpty()) {
            showIdleStatusView()
            return
        }
        val before = precomputedBefore ?: currentInputConnection?.getTextBeforeCursor(18, 0)?.toString().orEmpty()
        if (before.isEmpty()) {
            showIdleStatusView()
            return
        }

        val gen = predictQueryGen.incrementAndGet()
        // 优先尝试纯内存缓存同帧渲染（<0.05ms），按空格选词上屏零延迟零闪动
        val cachedPreds = predictEngine.getCachedPrediction(before, anchorWord, 45)
        if (cachedPreds != null) {
            if (cachedPreds.isEmpty()) {
                showIdleStatusView()
            } else {
                renderPredictionsInPlace(cachedPreds)
            }
            return
        }

        safeExecute(predictExecutor) {
            if (predictQueryGen.get() != gen) return@safeExecute
            val preds = predictEngine.predict(before, anchorWord, 45)
            if (predictQueryGen.get() != gen) return@safeExecute
            uiHandler.post {
                if (isServiceDestroyed || predictQueryGen.get() != gen || !isChineseMode || isEmojiSearchMode || isSensitiveLocked || composingPinyin.isNotEmpty() || activePanel != BodyPanel.QWERTY) return@post
                if (preds.isEmpty()) {
                    showIdleStatusView()
                } else {
                    renderPredictionsInPlace(preds)
                }
            }
        }
    }

    private fun renderPredictionsInPlace(preds: List<String>) {
        showingPinyinMode = false
        activePredictionWords = preds

        // 1. 先就地填充全部联想词芯片，防止先露出上一词旧联想再瞬间跳变产生闪动
        val count = minOf(preds.size, PREDICTION_POOL_SIZE)
        for (i in 0 until PREDICTION_POOL_SIZE) {
            val chip = predictionPool[i]
            if (i < count) {
                val label = maybeConvertOutputText(preds[i])
                if (chip.text.toString() != label) chip.text = label
                styleCandidateChip(chip, highlight = false)
                if (chip.visibility != View.VISIBLE) chip.visibility = View.VISIBLE
            } else if (chip.visibility != View.GONE) {
                chip.visibility = View.GONE
            }
        }

        // 2. 芯片就绪后一次性原子切换顶栏视图
        candDismissBtn.visibility = View.VISIBLE
        candidateExpandBtn.visibility = View.GONE
        candidateRowWrapper.visibility = View.GONE
        if (!voiceRecorder.isActive() && !isTranscribing) {
            transientStatusRow.visibility = View.GONE
            iconToolbar.visibility = View.GONE
            predictionRowWrapper.visibility = View.VISIBLE
        }
        if (predictionScroll.scrollX != 0) predictionScroll.scrollTo(0, 0)
    }

    private fun showIdleStatusView() {
        predictQueryGen.incrementAndGet()
        if (!::iconToolbar.isInitialized || isEmojiSearchMode) return
        showingPinyinMode = false
        activePinyinCandidates = emptyList()
        activePredictionWords = emptyList()
        candidateRowWrapper.visibility = View.GONE
        predictionRowWrapper.visibility = View.GONE
        candDismissBtn.visibility = View.GONE
        candidateExpandBtn.visibility = View.GONE
        if (!voiceRecorder.isActive() && !isTranscribing) {
            transientStatusRow.visibility = View.GONE
            iconToolbar.visibility = View.VISIBLE
        }
        updateToolbarIconTints()
        updateVoicePanelControls()
    }

    private fun styleCandidateChip(chip: TextView, highlight: Boolean) {
        val desiredTag = "${currentTheme.id}:${if (highlight) 1 else 0}"
        if (chip.tag == desiredTag) return
        chip.tag = desiredTag
        val t = currentTheme
        chip.setTextColor(Color.parseColor(if (highlight) t.candidateHighlightText else t.candidateNormalText))
        chip.background = keyBg(
            if (highlight) t.candidateHighlightBg else t.candidateNormalBg,
            t.candidatePressedBg,
            8
        )
    }

    private fun resetComposing(commitRaw: Boolean) {
        pinyinQueryGen.incrementAndGet()
        lastComposingSetMs = 0L
        if (composingPinyin.isNotEmpty()) {
            if (commitRaw) {
                currentInputConnection?.commitText(composingPinyin.toString(), 1)
            } else {
                currentInputConnection?.finishComposingText()
            }
            composingPinyin.clear()
        }
        composingCursorPos = 0
        sessionCommittedPrefix = ""
        sessionAutoPhraseRaw = ""
        sessionAutoPhraseSegCount = 0
        activePinyinCandidates = emptyList()
        expandedCandidates = emptyList()
        expandedSelectedSyllable = null
        if (::statusView.isInitialized && !isEmojiSearchMode) {
            refreshStatusBar()
        }
    }

    /**
     * 在输入中文/英文标点前完整结束当前拼音组合态并作废在途查库，
     * 防止输错词或仅部分匹配时残留字母与标点冲突、或过期查库回调把字母弹回候选栏。
     */
    private fun flushComposingBeforePunctuation() {
        finalizePendingAsrDraft(finishHostComposing = true)
        pinyinQueryGen.incrementAndGet()
        lastComposingSetMs = 0L
        if (composingPinyin.isEmpty()) return
        val ic = currentInputConnection
        val raw = composingPinyin.toString()
        val first = activePinyinCandidates.firstOrNull()
        val commitText = when {
            first != null && first.consumedLen >= raw.length -> maybeConvertOutputText(first.text)
            first != null && first.consumedLen > 0 -> maybeConvertOutputText(first.text) + raw.substring(first.consumedLen)
            else -> raw
        }
        ic?.commitText(commitText, 1)
        ic?.finishComposingText()
        composingPinyin.clear()
        composingCursorPos = 0
        sessionCommittedPrefix = ""
        sessionAutoPhraseRaw = ""
        sessionAutoPhraseSegCount = 0
        activePinyinCandidates = emptyList()
        expandedCandidates = emptyList()
        expandedSelectedSyllable = null
        if (activePanel == BodyPanel.PINYIN_EXPANDED) {
            showBodyPanel(BodyPanel.QWERTY)
        }
    }

    // ==================== 20. 主键盘按键处理（支持拼音光标位插入 + 大小写固定 + 严格无自动纠错） ====================

    private fun handleShiftClick() {
        val now = SystemClock.uptimeMillis()
        if (isChineseMode) {
            resetComposing(commitRaw = true)
            isChineseMode = false
            shiftState = if (now - lastShiftTapTime <= DOUBLE_TAP_MS) ShiftState.CAPS_LOCK else ShiftState.SHIFT_ONCE
            lastShiftTapTime = now
        } else {
            shiftState = when (shiftState) {
                ShiftState.LOWER -> {
                    lastShiftTapTime = now
                    ShiftState.SHIFT_ONCE
                }
                ShiftState.SHIFT_ONCE -> {
                    if (now - lastShiftTapTime <= DOUBLE_TAP_MS) ShiftState.CAPS_LOCK else ShiftState.LOWER
                }
                ShiftState.CAPS_LOCK -> ShiftState.LOWER
            }
        }
        updateKeyboardVisuals()
        refreshStatusBar()
        if (composingPinyin.isEmpty() && !isEmojiSearchMode) showIdleStatusView()
    }

    private fun lockCapsDirectly() {
        resetComposing(commitRaw = true)
        isChineseMode = false
        shiftState = if (shiftState == ShiftState.CAPS_LOCK) ShiftState.LOWER else ShiftState.CAPS_LOCK
        updateKeyboardVisuals()
        refreshStatusBar()
        if (composingPinyin.isEmpty() && !isEmojiSearchMode) showIdleStatusView()
    }

    private fun handleGridCharPress(row: Int, col: Int) {
        val key = letterRows[row][col]

        if (isEmojiSearchMode) {
            if (emojiSearchQuery.length < 24) {
                emojiSearchQuery.append(key)
                updateEmojiSearchResultsAsync()
            }
            return
        }

        val ic = currentInputConnection ?: return
        finalizePendingAsrDraft(finishHostComposing = true)

        if (isChineseMode && !isPasswordLocked && key.length == 1 && key[0] in 'a'..'z') {
            if (composingPinyin.length >= 32) {
                commitFirstOrRaw()
            }
            val pos = composingCursorPos.coerceIn(0, composingPinyin.length)
            composingPinyin.insert(pos, key)
            composingCursorPos = pos + 1
            expandedSelectedSyllable = null
            expandedPageIndex = 0
            updatePinyinCandidatesAsync()
            return
        }

        val out = if (shiftState != ShiftState.LOWER && key.length == 1) {
            key.uppercase()
        } else {
            key
        }
        ic.commitText(out, 1)

        if (shiftState == ShiftState.SHIFT_ONCE) {
            shiftState = ShiftState.LOWER
            updateKeyboardVisuals()
            refreshStatusBar()
        }
    }

    private fun commitFirstOrRaw() {
        if (composingPinyin.isEmpty()) return
        val first = activePinyinCandidates.firstOrNull()
        if (first != null) {
            commitPinyinCandidate(first, fromExpandedPanel = false)
        } else {
            resetComposing(commitRaw = true)
        }
    }

    private fun handleSpaceKey() {
        finalizePendingAsrDraft(finishHostComposing = true)
        if (isEmojiSearchMode) {
            if (activeEmojiSearchResults.isNotEmpty()) {
                commitEmojiAndRecord(activeEmojiSearchResults[0].emoji)
                clearEmojiSearchTextKeepResults()
            }
            return
        }
        val ic = currentInputConnection ?: return
        if (composingPinyin.isNotEmpty()) {
            val first = activePinyinCandidates.firstOrNull()
            if (first != null) {
                commitPinyinCandidate(first, fromExpandedPanel = false)
            } else {
                resetComposing(commitRaw = true)
                showIdleStatusView()
            }
            return
        }
        ic.commitText(" ", 1)
        lastCommittedWord = null
        showIdleStatusView()
    }

    private fun resolveEnterKeyLabel(): String {
        val info = currentInputEditorInfo ?: return "回车"
        val imeOptions = info.imeOptions
        val action = imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (action == EditorInfo.IME_ACTION_SEARCH) return "搜索"
        if (action == EditorInfo.IME_ACTION_GO) return "前往"
        if (noEnterAction) return "回车"
        return when (action) {
            EditorInfo.IME_ACTION_SEND -> "发送"
            EditorInfo.IME_ACTION_NEXT -> "下一项"
            EditorInfo.IME_ACTION_DONE -> "完成"
            else -> "回车"
        }
    }

    private fun handleEnterKey() {
        finalizePendingAsrDraft(finishHostComposing = true)
        if (isEmojiSearchMode) {
            exitEmojiSearchMode(showIdle = true)
            return
        }
        val ic = currentInputConnection ?: return
        if (composingPinyin.isNotEmpty()) {
            resetComposing(commitRaw = true)
            showIdleStatusView()
            return
        }
        val info = currentInputEditorInfo
        val imeOptions = info?.imeOptions ?: 0
        val action = imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val isMultiLine = ((info?.inputType ?: 0) and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0

        showIdleStatusView()

        // 1. 宿主显式指定自定义 actionId 时直接触发
        if (info != null && info.actionId != 0 && !noEnterAction) {
            if (!ic.performEditorAction(info.actionId)) {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            }
            return
        }

        // 2. 搜索 / 前往动作（如 Google Play 商店、浏览器地址栏、Compose 搜索框）：无视 multiLine 标记直接提交搜索
        if (action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_GO) {
            if (!ic.performEditorAction(action)) {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            }
            return
        }

        // 3. 发送 / 完成 / 下一项 / 上一项：只要未声明 IME_FLAG_NO_ENTER_ACTION 即执行对应动作
        if (!noEnterAction &&
            action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            if (!ic.performEditorAction(action)) {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
            }
            return
        }

        // 4. 单行输入框（含未声明 IME_ACTION 的搜索框）发送标准 KEYCODE_ENTER 触发搜索/确认；真正多行框才插入换行
        if (!isMultiLine) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        } else {
            ic.commitText("\n", 1)
        }
    }

    private fun showTransientStatus(msg: String, colorHex: String, showStopBtn: Boolean) {
        if (!::transientStatusRow.isInitialized) return
        statusView.text = msg
        statusView.setTextColor(Color.parseColor(colorHex))
        statusStopVoiceBtn.visibility = if (showStopBtn) View.VISIBLE else View.GONE
        iconToolbar.visibility = View.GONE
        candidateRowWrapper.visibility = View.GONE
        predictionRowWrapper.visibility = View.GONE
        if (::pyExpTopBar.isInitialized) pyExpTopBar.visibility = View.GONE
        transientStatusRow.visibility = View.VISIBLE
    }

    private fun hideTransientStatus() {
        if (!::transientStatusRow.isInitialized) return
        transientStatusRow.visibility = View.GONE
        statusStopVoiceBtn.visibility = View.GONE
        if (isEmojiSearchMode) {
            iconToolbar.visibility = View.GONE
            candidateRowWrapper.visibility = View.GONE
            predictionRowWrapper.visibility = View.GONE
            emojiSearchHeaderRow.visibility = View.VISIBLE
            emojiSearchResultBar.visibility = View.VISIBLE
        } else if (composingPinyin.isNotEmpty()) {
            emojiSearchHeaderRow.visibility = View.GONE
            emojiSearchResultBar.visibility = View.GONE
            predictionRowWrapper.visibility = View.GONE
            iconToolbar.visibility = View.GONE
            if (activePanel == BodyPanel.PINYIN_EXPANDED && ::pyExpTopBar.isInitialized) {
                candidateRowWrapper.visibility = View.GONE
                pyExpTopBar.visibility = View.VISIBLE
            } else {
                if (::pyExpTopBar.isInitialized) pyExpTopBar.visibility = View.GONE
                candidateRowWrapper.visibility = View.VISIBLE
            }
        } else if (activePredictionWords.isNotEmpty()) {
            emojiSearchHeaderRow.visibility = View.GONE
            emojiSearchResultBar.visibility = View.GONE
            candidateRowWrapper.visibility = View.GONE
            iconToolbar.visibility = View.GONE
            predictionRowWrapper.visibility = View.VISIBLE
        } else {
            emojiSearchHeaderRow.visibility = View.GONE
            emojiSearchResultBar.visibility = View.GONE
            candidateRowWrapper.visibility = View.GONE
            predictionRowWrapper.visibility = View.GONE
            iconToolbar.visibility = View.VISIBLE
        }
        updateToolbarIconTints()
    }

    private fun refreshStatusBar() {
        if (!::iconToolbar.isInitialized) return
        updateToolbarIconTints()
        updateVoicePanelControls()
    }

    private fun flashStatus(msg: String, colorHex: String, durationMs: Long = 1600L) {
        if (isEmojiSearchMode || !::transientStatusRow.isInitialized) return
        uiHandler.removeCallbacks(statusRestoreRunnable)
        showTransientStatus("● $msg", colorHex, showStopBtn = voiceRecorder.isActive())
        uiHandler.postDelayed(statusRestoreRunnable, durationMs)
    }

    // ==================== 21. UI 工厂方法 ====================

    private fun makeMiniPill(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.WHITE)
            background = roundedBg(bgHex, 6)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(26)
            minimumHeight = dp(26)
            setPadding(dp(7), 0, dp(7), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(26)
            ).apply { setMargins(dp(3), 0, 0, 0) }
            setOnClickListener { onClick() }
        }
    }

    private fun makeKeyButton(
        label: String,
        bgHex: String,
        pressedHex: String,
        weight: Float,
        onClick: (() -> Unit)?
    ): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = if (label.length == 1) 17f else 12f
            setTextColor(Color.parseColor(currentTheme.keyText))
            background = keyBg(bgHex, pressedHex, 6)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), weight).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            if (onClick != null) {
                setOnClickListener { onClick() }
            }
        }
    }

    private fun keyBg(normalHex: String, pressedHex: String, radiusDp: Int): StateListDrawable {
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), roundedBg(pressedHex, radiusDp))
            addState(intArrayOf(), roundedBg(normalHex, radiusDp))
        }
    }

    private fun roundedBg(colorHex: String, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(colorHex))
            cornerRadius = dp(radiusDp).toFloat()
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}