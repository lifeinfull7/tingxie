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
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.local.pureime.R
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
import java.util.concurrent.Executors

class PureInputMethodService : InputMethodService() {

    private enum class ShiftState {
        LOWER,      // 小写固定
        SHIFT_ONCE, // 单次大写
        CAPS_LOCK   // 大写固定 (Caps Lock)
    }

    private enum class BodyPanel {
        QWERTY,
        NUMPAD,
        SYMBOL,
        MORE_TOOLS,
        EMOJI,
        CURSOR_EDIT,
        CLIPBOARD,
        TRANSLATE,
        SKIN,
        PRIVATE_PHRASES,
        VOICE_PANEL
    }

    companion object {
        private const val CANDIDATE_POOL_SIZE = 60
        private const val DOUBLE_TAP_MS = 450L
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val pinyinExecutor = Executors.newSingleThreadExecutor()
    private val predictExecutor = Executors.newSingleThreadExecutor()
    private val auxExecutor = Executors.newSingleThreadExecutor()
    private val voiceExecutor = Executors.newSingleThreadExecutor()

    private lateinit var pinyinEngine: PinyinEngine
    private lateinit var predictEngine: PredictEngine
    private lateinit var emojiEngine: EmojiEngine
    private lateinit var translator: OfflineTranslator
    private lateinit var asrEngine: SherpaSenseVoiceEngine
    private val voiceRecorder = VoiceRecorder()

    private var currentTheme: KeyboardTheme = KeyboardTheme.ALL[0]
    private var activePanel: BodyPanel = BodyPanel.QWERTY

    // 系统剪贴板虚假读取保护监听器
    private var clipboardManager: ClipboardManager? = null
    private val systemClipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (decoyClipboardGuard) {
            auxExecutor.execute {
                val intercepted = EncryptedClipboardManager.interceptSystemClipboardIfNeeded(applicationContext)
                if (intercepted) {
                    uiHandler.post {
                        if (activePanel == BodyPanel.CLIPBOARD) {
                            renderClipboardVaultList()
                        }
                        flashStatus("真实复制已加密入库 · 系统板已写入假占位", currentTheme.statusNormalText)
                    }
                }
            }
        }
    }

    // 1. 顶部 6 图标经典工具栏
    private lateinit var rootContainer: LinearLayout
    private lateinit var iconToolbar: LinearLayout
    private lateinit var tbMenuBtn: ImageButton
    private lateinit var tbKeyboardBtn: ImageButton
    private lateinit var tbEmojiBtn: ImageButton
    private lateinit var tbCursorBtn: ImageButton
    private lateinit var tbMicBtn: ImageButton
    private lateinit var tbHideBtn: ImageButton

    // 2. 固定高度 38dp 候选词 / 40+ 联想 / 表情搜索结果 / 状态速览条
    private lateinit var candidateBarFrame: FrameLayout
    private lateinit var candidateScroll: HorizontalScrollView
    private lateinit var candidateContainer: LinearLayout
    private val candidatePool = ArrayList<TextView>(CANDIDATE_POOL_SIZE)
    private var activePinyinCandidates: List<PinyinCandidate> = emptyList()
    private var activePredictionWords: List<String> = emptyList()
    private var activeEmojiSearchResults: List<EmojiEntry> = emptyList()
    private var showingPinyinMode = false

    // 表情搜索模式状态（复用固定高度候选栏，零闪烁）
    private var isEmojiSearchMode = false
    private val emojiSearchQuery = StringBuilder()

    private lateinit var idleStatusRow: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var quickTransPill: Button
    private lateinit var quickClipPill: Button
    private lateinit var quickVoicePanelPill: Button

    // 3. 固定高度主体区 FrameLayout
    private lateinit var bodyStack: FrameLayout
    private lateinit var keyboardRowsContainer: LinearLayout

    // 九宫格数字键盘
    private lateinit var numpadOverlay: LinearLayout
    private val numpadLeftRailBtns = ArrayList<Button>()
    private val numpadDigitBtns = ArrayList<Button>()
    private val numpadFuncBtns = ArrayList<Button>()
    private lateinit var numpadDelBtn: Button
    private lateinit var numpadEnterBtn: Button

    // 符号扩展面板
    private lateinit var symbolPanelOverlay: LinearLayout
    private val symbolKeyBtns = ArrayList<Button>()
    private val symbolFuncBtns = ArrayList<Button>()
    private lateinit var symbolDelBtn: Button
    private lateinit var symbolEnterBtn: Button

    // 功能中心面板
    private lateinit var moreToolsOverlay: LinearLayout
    private lateinit var moreToolsTitle: TextView
    private lateinit var moreToolsBackBtn: Button
    private val moreToolsTileBtns = ArrayList<Button>()

    // 全量表情符号 + 搜索 + 分类面板（复刻参考截图风格）
    private lateinit var emojiPanelOverlay: LinearLayout
    private lateinit var emojiTopBackBtn: Button
    private lateinit var emojiSearchTriggerBtn: Button
    private val emojiTabButtons = ArrayList<Pair<Int, Button>>()
    private lateinit var emojiCategoryTitleView: TextView
    private lateinit var emojiGridScroll: ScrollView
    private lateinit var emojiGridContainer: LinearLayout
    private lateinit var emojiBottomBackBtn: Button
    private lateinit var emojiBottomInfoText: TextView
    private lateinit var emojiDelBtn: Button
    private var selectedEmojiCategory = EmojiEngine.CAT_RECENT

    // 离线 6 语种翻译面板
    private lateinit var translateOverlay: LinearLayout
    private lateinit var transSrcBtn: Button
    private lateinit var transSwapBtn: Button
    private lateinit var transDstBtn: Button
    private lateinit var transReadBoxBtn: Button
    private lateinit var transCloseBtn: Button
    private lateinit var transSourcePreview: TextView
    private lateinit var transResultPreview: TextView
    private lateinit var transVoiceBtn: Button
    private lateinit var transReplaceBtn: Button
    private lateinit var transInsertBtn: Button
    private lateinit var transSaveVaultBtn: Button
    private var transSrcLang: TransLang = TransLang.ZH_CN
    private var transDstLang: TransLang = TransLang.EN
    private var transSourceText: String = ""
    private var transResultText: String = ""
    private var transSourceCharLen: Int = 0
    private var pendingVoiceForTranslate: Boolean = false

    // 加密真实剪贴板 + 虚假读取保护面板
    private lateinit var clipboardOverlay: LinearLayout
    private lateinit var clipHeaderTitle: TextView
    private lateinit var clipGuardToggleBtn: Button
    private lateinit var clipBackBtn: Button
    private lateinit var clipSafeCopyBtn: Button
    private lateinit var clipSafeCutBtn: Button
    private lateinit var clipDecoyNowBtn: Button
    private lateinit var clipClearUnpinnedBtn: Button
    private lateinit var clipListContainer: LinearLayout
    private var cachedVaultClips: List<VaultClipItem> = emptyList()

    // 光标与文本编辑面板 (<I>)
    private lateinit var cursorEditOverlay: LinearLayout
    private lateinit var cursorTitle: TextView
    private val cursorActionBtns = ArrayList<Button>()
    private lateinit var cursorBackBtn: Button
    private lateinit var cursorDelBtn: Button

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
    private var isSensitiveLocked = false
    private var isPasswordLocked = false
    private var sensitiveReason = ""
    private var isTranscribing = false
    private var voiceAutoStopOnSilence = false
    private var decoyClipboardGuard = true

    private val composingPinyin = StringBuilder()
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
            val nextDelay = when {
                deleteRepeatCount < 10 -> 68L
                deleteRepeatCount < 30 -> 38L
                else -> 30L
            }
            uiHandler.postDelayed(this, nextDelay)
        }
    }

    // 光标左右移动长按连发
    private var repeatNavKeyCode = 0
    private val navRepeatRunnable = object : Runnable {
        override fun run() {
            if (repeatNavKeyCode == 0) return
            sendDownUpKeyEvents(repeatNavKeyCode)
            uiHandler.postDelayed(this, 65L)
        }
    }

    private val idleReleaseRunnable = Runnable {
        voiceExecutor.execute {
            if (!voiceRecorder.isActive() && !isTranscribing) {
                asrEngine.release()
            }
        }
    }

    private val statusRestoreRunnable = Runnable {
        if (!voiceRecorder.isActive() && !isTranscribing && !isEmojiSearchMode) {
            refreshStatusBar()
        }
    }

    private val letterRows = listOf(
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
        listOf("SHIFT", "z", "x", "c", "v", "b", "n", "m", "DEL")
    )

    private val symbolPanelRows = listOf(
        listOf("，", "。", "？", "！", "、", "：", "；", "“", "”"),
        listOf("（", "）", "【", "】", "《", "》", "~", "…", "·"),
        listOf("_", "*", "#", "&", "$", "￥", "=", "+", ":")
    )

    override fun onCreate() {
        super.onCreate()
        pinyinEngine = PinyinEngine(applicationContext)
        predictEngine = PredictEngine(applicationContext)
        emojiEngine = EmojiEngine(applicationContext)
        translator = OfflineTranslator(applicationContext)
        asrEngine = SherpaSenseVoiceEngine(applicationContext)

        val settings = CryptoStore.loadSettings(applicationContext)
        voiceAutoStopOnSilence = settings.voiceAutoStopOnSilence
        decoyClipboardGuard = settings.decoyClipboardGuard
        currentTheme = KeyboardTheme.byId(settings.themeId)
        transSrcLang = TransLang.byCode(settings.transSrcLang)
        transDstLang = TransLang.byCode(settings.transDstLang)

        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        try {
            clipboardManager?.addPrimaryClipChangedListener(systemClipListener)
        } catch (_: Exception) {
        }

        pinyinExecutor.execute { pinyinEngine.ensureOpen() }
        predictExecutor.execute { predictEngine.ensureOpen() }
        auxExecutor.execute {
            emojiEngine.ensureLoaded()
            translator.ensureOpen()
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        val settings = CryptoStore.loadSettings(this)
        currentTheme = KeyboardTheme.byId(settings.themeId)
        voiceAutoStopOnSilence = settings.voiceAutoStopOnSilence
        decoyClipboardGuard = settings.decoyClipboardGuard
        transSrcLang = TransLang.byCode(settings.transSrcLang)
        transDstLang = TransLang.byCode(settings.transDstLang)

        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            setPadding(dp(4), dp(4), dp(4), dp(8))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // 1. 顶部 6 图标经典工具栏
        buildIconToolbar()
        rootContainer.addView(iconToolbar)

        // 2. 固定高度 38dp 候选词 / 40+ 联想 / 表情搜索 / 状态速览条
        buildCandidateAndStatusBar()
        rootContainer.addView(candidateBarFrame)

        // 3. 固定高度主体区 FrameLayout（所有面板等高切换，零闪烁）
        bodyStack = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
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

        buildNumpadOverlay()
        bodyStack.addView(numpadOverlay)

        buildSymbolPanelOverlay()
        bodyStack.addView(symbolPanelOverlay)

        buildMoreToolsOverlay()
        bodyStack.addView(moreToolsOverlay)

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

        rootContainer.addView(bodyStack)

        applyThemeInPlace(currentTheme)
        showBodyPanel(BodyPanel.QWERTY)
        showIdleStatusView()
        return rootContainer
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        stopDeleteRepeat()
        stopNavRepeat()

        val settings = CryptoStore.loadSettings(this)
        voiceAutoStopOnSilence = settings.voiceAutoStopOnSilence
        decoyClipboardGuard = settings.decoyClipboardGuard
        val desiredTheme = KeyboardTheme.byId(settings.themeId)
        if (::rootContainer.isInitialized && desiredTheme.id != currentTheme.id) {
            applyThemeInPlace(desiredTheme)
        }

        // 每次呼出键盘时自动巡检系统剪贴板：若外部刚复制过真实文本，立即吸入加密库并写回无意义占位符
        if (decoyClipboardGuard) {
            auxExecutor.execute {
                val caught = EncryptedClipboardManager.interceptSystemClipboardIfNeeded(applicationContext)
                if (caught) {
                    uiHandler.post {
                        if (activePanel == BodyPanel.CLIPBOARD) renderClipboardVaultList()
                    }
                }
            }
        }

        if (restarting && ::keyboardRowsContainer.isInitialized) {
            return
        }

        exitEmojiSearchMode(showIdle = false)
        pendingVoiceForTranslate = false

        cachedBlacklist = CryptoStore.loadBlacklist(this)
        val result = SensitiveDetector.evaluate(info, cachedBlacklist)
        isSensitiveLocked = result.isSensitive
        isPasswordLocked = result.isPassword
        sensitiveReason = result.reason

        resetComposing(commitRaw = false)
        lastCommittedWord = null

        val inputClass = (info?.inputType ?: 0) and InputType.TYPE_MASK_CLASS
        val isNumberField = inputClass == InputType.TYPE_CLASS_NUMBER ||
            inputClass == InputType.TYPE_CLASS_PHONE ||
            inputClass == InputType.TYPE_CLASS_DATETIME

        if (isSensitiveLocked) {
            voiceRecorder.cancelAndWipe()
        }

        if (isPasswordLocked) {
            if (isChineseMode) wasForcedAsciiByPassword = true
            isChineseMode = false
            showBodyPanel(if (isNumberField) BodyPanel.NUMPAD else BodyPanel.QWERTY)
            showIdleStatusView()
        } else {
            if (wasForcedAsciiByPassword) {
                isChineseMode = true
                wasForcedAsciiByPassword = false
            }
            showBodyPanel(if (isNumberField) BodyPanel.NUMPAD else BodyPanel.QWERTY)
            if (isSensitiveLocked || isNumberField) {
                showIdleStatusView()
            } else {
                pinyinExecutor.execute { pinyinEngine.reloadUserFreq() }
                predictExecutor.execute { predictEngine.reloadUserData() }
                refreshPredictionsAsync(null)
            }
        }
        updateKeyboardVisuals()
        updateVoicePanelControls()
        refreshStatusBar()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        stopDeleteRepeat()
        stopNavRepeat()
        voiceRecorder.cancelAndWipe()
        exitEmojiSearchMode(showIdle = false)
        resetComposing(commitRaw = false)
        showBodyPanel(BodyPanel.QWERTY)
        showIdleStatusView()
        uiHandler.removeCallbacks(idleReleaseRunnable)
        uiHandler.postDelayed(idleReleaseRunnable, 180_000L)
    }

    override fun onDestroy() {
        try {
            clipboardManager?.removePrimaryClipChangedListener(systemClipListener)
        } catch (_: Exception) {
        }
        stopDeleteRepeat()
        stopNavRepeat()
        voiceRecorder.cancelAndWipe()
        uiHandler.removeCallbacksAndMessages(null)
        pinyinExecutor.execute { pinyinEngine.close() }
        predictExecutor.execute { predictEngine.close() }
        auxExecutor.execute { translator.close() }
        voiceExecutor.execute { asrEngine.release() }
        pinyinExecutor.shutdown()
        predictExecutor.shutdown()
        auxExecutor.shutdown()
        voiceExecutor.shutdown()
        cachedPhrases = emptyList()
        cachedVaultClips = emptyList()
        super.onDestroy()
    }

    // ==================== 1. 顶部 6 图标经典工具栏 ====================

    private fun buildIconToolbar() {
        iconToolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(1), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(38)
            )
        }

        tbMenuBtn = makeToolbarIconBtn(R.drawable.ic_tb_menu, "功能中心") {
            exitEmojiSearchMode(showIdle = false)
            if (activePanel == BodyPanel.MORE_TOOLS) {
                showBodyPanel(BodyPanel.QWERTY)
            } else {
                showBodyPanel(BodyPanel.MORE_TOOLS)
            }
        }

        tbKeyboardBtn = makeToolbarIconBtn(R.drawable.ic_tb_keyboard, "切换数字或主键盘") {
            if (!isEmojiSearchMode) resetComposing(commitRaw = true)
            if (activePanel == BodyPanel.QWERTY) {
                showBodyPanel(BodyPanel.NUMPAD)
            } else {
                showBodyPanel(BodyPanel.QWERTY)
            }
        }

        tbEmojiBtn = makeToolbarIconBtn(R.drawable.ic_tb_emoji, "全量表情符号与搜索") {
            exitEmojiSearchMode(showIdle = false)
            if (activePanel == BodyPanel.EMOJI) {
                showBodyPanel(BodyPanel.QWERTY)
            } else {
                resetComposing(commitRaw = true)
                showBodyPanel(BodyPanel.EMOJI)
            }
        }

        tbCursorBtn = makeToolbarIconBtn(R.drawable.ic_tb_cursor, "光标与安全剪贴编辑") {
            exitEmojiSearchMode(showIdle = false)
            if (activePanel == BodyPanel.CURSOR_EDIT) {
                showBodyPanel(BodyPanel.QWERTY)
            } else {
                resetComposing(commitRaw = true)
                showBodyPanel(BodyPanel.CURSOR_EDIT)
            }
        }

        tbMicBtn = makeToolbarIconBtn(R.drawable.ic_tb_mic, "离线语音") {
            exitEmojiSearchMode(showIdle = false)
            pendingVoiceForTranslate = false
            handleQuickVoiceTap()
        }.apply {
            setOnLongClickListener {
                exitEmojiSearchMode(showIdle = false)
                pendingVoiceForTranslate = false
                openVoicePanelAndListen(autoStart = true)
                true
            }
        }

        tbHideBtn = makeToolbarIconBtn(R.drawable.ic_tb_hide, "收起键盘") {
            requestHideSelf(0)
        }

        iconToolbar.addView(tbMenuBtn)
        iconToolbar.addView(tbKeyboardBtn)
        iconToolbar.addView(tbEmojiBtn)
        iconToolbar.addView(tbCursorBtn)
        iconToolbar.addView(tbMicBtn)
        iconToolbar.addView(tbHideBtn)
    }

    private fun makeToolbarIconBtn(drawableRes: Int, desc: String, onClick: () -> Unit): ImageButton {
        return ImageButton(this).apply {
            setImageResource(drawableRes)
            contentDescription = desc
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = keyBg(currentTheme.rootBg, currentTheme.funcKeyBg, 8)
            layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                setMargins(dp(2), 0, dp(2), 0)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun updateToolbarIconTints() {
        if (!::tbMenuBtn.isInitialized) return
        val t = currentTheme
        val normalTint = Color.parseColor(t.funcKeyText)
        val activeTint = Color.parseColor(if (t.isLight) t.accentBg else t.statusPinyinText)
        val recordingTint = Color.parseColor("#EF4444")

        fun styleIcon(btn: ImageButton, isActive: Boolean, customColor: Int? = null, alphaVal: Float = 1f) {
            val tint = customColor ?: if (isActive) activeTint else normalTint
            btn.setColorFilter(tint, PorterDuff.Mode.SRC_IN)
            btn.alpha = alphaVal
            btn.background = keyBg(
                if (isActive) t.candidateBarBg else t.rootBg,
                t.funcKeyBg,
                8
            )
        }

        val inMenuPanel = activePanel == BodyPanel.MORE_TOOLS ||
            activePanel == BodyPanel.SKIN ||
            activePanel == BodyPanel.PRIVATE_PHRASES ||
            activePanel == BodyPanel.TRANSLATE ||
            activePanel == BodyPanel.CLIPBOARD

        styleIcon(tbMenuBtn, inMenuPanel)
        styleIcon(tbKeyboardBtn, activePanel == BodyPanel.NUMPAD || activePanel == BodyPanel.SYMBOL)
        styleIcon(tbEmojiBtn, activePanel == BodyPanel.EMOJI || isEmojiSearchMode)
        styleIcon(tbCursorBtn, activePanel == BodyPanel.CURSOR_EDIT)

        when {
            isSensitiveLocked -> styleIcon(tbMicBtn, false, normalTint, 0.35f)
            voiceRecorder.isActive() -> styleIcon(tbMicBtn, true, recordingTint, 1f)
            activePanel == BodyPanel.VOICE_PANEL -> styleIcon(tbMicBtn, true, activeTint, 1f)
            else -> styleIcon(tbMicBtn, false, normalTint, 1f)
        }

        styleIcon(tbHideBtn, false)
    }

    // ==================== 2. 候选词 / 40+ 联想 / 表情搜索结果 / 状态速览条 ====================

    private fun buildCandidateAndStatusBar() {
        candidateBarFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor(currentTheme.candidateBarBg))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(38)
            ).apply { bottomMargin = dp(4) }
        }

        idleStatusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(6), dp(2))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        statusView = TextView(this).apply {
            text = "● 听写中文 · 伪装保护"
            textSize = 11.5f
            setTextColor(Color.parseColor(currentTheme.statusNormalText))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        quickTransPill = makeMiniPill("翻译", currentTheme.toolbarNeutralBg) {
            openTranslatePanelWithAutoRead()
        }
        quickClipPill = makeMiniPill("剪贴板", currentTheme.toolbarNeutralBg) {
            showBodyPanel(BodyPanel.CLIPBOARD)
        }
        quickVoicePanelPill = makeMiniPill("语音板", currentTheme.secondaryAccentBg) {
            pendingVoiceForTranslate = false
            openVoicePanelAndListen(autoStart = true)
        }

        idleStatusRow.addView(statusView)
        idleStatusRow.addView(quickTransPill)
        idleStatusRow.addView(quickClipPill)
        idleStatusRow.addView(quickVoicePanelPill)

        candidateContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        initCandidatePool()

        candidateScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            addView(candidateContainer)
        }

        candidateBarFrame.addView(idleStatusRow)
        candidateBarFrame.addView(candidateScroll)
    }

    private fun initCandidatePool() {
        candidateContainer.removeAllViews()
        candidatePool.clear()

        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val idx = i
            val chip = TextView(this).apply {
                textSize = 14f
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

    private fun onCandidateChipClicked(index: Int) {
        // 表情搜索模式：槽位 0 为退出搜索，槽位 1..N 为匹配表情点击直输
        if (isEmojiSearchMode) {
            if (index == 0) {
                exitEmojiSearchMode(showIdle = true)
                return
            }
            val emIdx = index - 1
            if (emIdx in activeEmojiSearchResults.indices) {
                val em = activeEmojiSearchResults[emIdx].emoji
                commitEmojiAndRecord(em)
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
                commitPinyinCandidate(activePinyinCandidates[index])
            }
        } else {
            if (index in activePredictionWords.indices) {
                val word = activePredictionWords[index]
                val ic = currentInputConnection ?: return
                val prev = lastCommittedWord
                ic.commitText(word, 1)
                if (!isSensitiveLocked) {
                    pinyinExecutor.execute {
                        CryptoStore.recordUserWord(applicationContext, word)
                        pinyinEngine.reloadUserFreq()
                    }
                    if (!prev.isNullOrEmpty()) {
                        predictExecutor.execute {
                            CryptoStore.recordUserBigram(applicationContext, prev, word)
                            predictEngine.reloadUserData()
                        }
                    }
                }
                lastCommittedWord = word
                refreshPredictionsAsync(word)
            }
        }
    }

    // ==================== 3. 统一切换主体覆盖面板（零闪烁） ====================

    private fun showBodyPanel(panel: BodyPanel) {
        activePanel = panel
        if (!::keyboardRowsContainer.isInitialized) return

        // QWERTY 保持 INVISIBLE 锁死整个键盘窗口高度，避免任何面板切换引发跳动
        keyboardRowsContainer.visibility = if (panel == BodyPanel.QWERTY) View.VISIBLE else View.INVISIBLE
        numpadOverlay.visibility = if (panel == BodyPanel.NUMPAD) View.VISIBLE else View.GONE
        symbolPanelOverlay.visibility = if (panel == BodyPanel.SYMBOL) View.VISIBLE else View.GONE
        moreToolsOverlay.visibility = if (panel == BodyPanel.MORE_TOOLS) View.VISIBLE else View.GONE
        emojiPanelOverlay.visibility = if (panel == BodyPanel.EMOJI) View.VISIBLE else View.GONE
        translateOverlay.visibility = if (panel == BodyPanel.TRANSLATE) View.VISIBLE else View.GONE
        clipboardOverlay.visibility = if (panel == BodyPanel.CLIPBOARD) View.VISIBLE else View.GONE
        cursorEditOverlay.visibility = if (panel == BodyPanel.CURSOR_EDIT) View.VISIBLE else View.GONE
        skinPanelOverlay.visibility = if (panel == BodyPanel.SKIN) View.VISIBLE else View.GONE
        privatePanelOverlay.visibility = if (panel == BodyPanel.PRIVATE_PHRASES) View.VISIBLE else View.GONE
        voicePanelOverlay.visibility = if (panel == BodyPanel.VOICE_PANEL) View.VISIBLE else View.GONE

        // 离开私密面板或加密剪贴板时立即清除内存列表视图，不留残影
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

        if (panel == BodyPanel.EMOJI) {
            renderEmojiCategory(selectedEmojiCategory)
        }
        if (panel == BodyPanel.SKIN) {
            refreshSkinPanelButtons()
        }
        if (panel != BodyPanel.VOICE_PANEL) {
            updateVoiceVolumeBar(0f)
        }
        if (panel != BodyPanel.QWERTY && !isEmojiSearchMode && composingPinyin.isEmpty()) {
            showIdleStatusView()
        }

        updateToolbarIconTints()
        updateVoicePanelControls()
        refreshStatusBar()
    }

    // ==================== 4. 功能 1：全量表情符号 + 分类 + 实时搜索 ====================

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

        // 顶栏：← 返回 + 🔍 搜索 + 横滑 10 分类标签（复刻参考截图风格）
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
            text = "🔍 搜索"
            textSize = 12f
            isAllCaps = false
            setTextColor(Color.parseColor(currentTheme.keyText))
            background = keyBg(currentTheme.keyNormalBg, currentTheme.keyPressedBg, 16)
            minWidth = 0
            minimumWidth = 0
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply {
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

        // 当前分类标题
        emojiCategoryTitleView = TextView(this).apply {
            text = "最近使用的表情符号"
            textSize = 11f
            setTextColor(Color.parseColor(currentTheme.idleHintText))
            setPadding(dp(6), dp(1), dp(6), dp(2))
        }
        emojiPanelOverlay.addView(emojiCategoryTitleView)

        // 中部 8 列可滚动全表情网格
        emojiGridContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        emojiGridScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(emojiGridContainer)
        }
        emojiPanelOverlay.addView(emojiGridScroll)

        // 底栏：返回 + 表情总数提示 + ⌫ 加速连删
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(3), dp(2), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38))
        }
        emojiBottomBackBtn = makeNumpadCell("返回", 14f, true, isVerticalWeighted = false, weight = 1.3f) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        emojiBottomInfoText = TextView(this).apply {
            text = "全量离线表情 · 点🔍可搜拼音/中英文"
            textSize = 11.5f
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor(currentTheme.idleHintText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 3.2f)
        }
        emojiDelBtn = makeNumpadCell("⌫", 17f, true, isVerticalWeighted = false, weight = 1.2f, onClick = null)
        attachRepeatDeleteTouch(emojiDelBtn)

        bottomRow.addView(emojiBottomBackBtn)
        bottomRow.addView(emojiBottomInfoText)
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

    private fun renderEmojiCategory(catId: Int) {
        selectedEmojiCategory = catId
        refreshEmojiTabHighlights()
        emojiGridScroll.scrollTo(0, 0)

        auxExecutor.execute {
            val emojis: List<String> = if (catId == EmojiEngine.CAT_RECENT) {
                val recents = CryptoStore.loadRecentEmojis(applicationContext)
                if (recents.isEmpty()) {
                    // 首次无历史时展示精选常用表情引导
                    emojiEngine.getCategory(0).take(32).map { it.emoji }
                } else {
                    recents
                }
            } else {
                emojiEngine.getCategory(catId).map { it.emoji }
            }
            val totalCount = emojiEngine.countAll()
            uiHandler.post {
                if (activePanel != BodyPanel.EMOJI || selectedEmojiCategory != catId) return@post
                val catName = EmojiEngine.CATEGORY_NAMES[catId] ?: "表情符号"
                emojiCategoryTitleView.text = "$catName (${emojis.size})"
                emojiBottomInfoText.text = "已内置全量 $totalCount 个离线表情 · 点🔍搜"
                populateEmojiGrid(emojis)
            }
        }
    }

    private fun populateEmojiGrid(emojis: List<String>) {
        emojiGridContainer.removeAllViews()
        val cols = 8
        var i = 0
        while (i < emojis.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            for (c in 0 until cols) {
                val idx = i + c
                if (idx < emojis.size) {
                    val em = emojis[idx]
                    val tv = TextView(this).apply {
                        text = em
                        textSize = 21f
                        gravity = Gravity.CENTER
                        background = keyBg(currentTheme.overlayBg, currentTheme.keyPressedBg, 8)
                        layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
                        setOnClickListener {
                            commitEmojiAndRecord(em)
                        }
                    }
                    row.addView(tv)
                } else {
                    row.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f)
                    })
                }
            }
            emojiGridContainer.addView(row)
            i += cols
        }
    }

    private fun commitEmojiAndRecord(emoji: String) {
        currentInputConnection?.commitText(emoji, 1)
        if (!isSensitiveLocked) {
            auxExecutor.execute {
                CryptoStore.recordRecentEmoji(applicationContext, emoji)
            }
        }
    }

    private fun enterEmojiSearchMode() {
        resetComposing(commitRaw = true)
        isEmojiSearchMode = true
        emojiSearchQuery.clear()
        showBodyPanel(BodyPanel.QWERTY)
        updateEmojiSearchResultsAsync()
    }

    private fun exitEmojiSearchMode(showIdle: Boolean) {
        if (!isEmojiSearchMode) return
        isEmojiSearchMode = false
        emojiSearchQuery.clear()
        activeEmojiSearchResults = emptyList()
        updateToolbarIconTints()
        if (showIdle) {
            showIdleStatusView()
        }
    }

    private fun updateEmojiSearchResultsAsync() {
        val q = emojiSearchQuery.toString()
        auxExecutor.execute {
            val matches = if (q.isEmpty()) {
                val recents = CryptoStore.loadRecentEmojis(applicationContext)
                if (recents.isNotEmpty()) {
                    recents.map { EmojiEntry(it, -1, "", "", "", "") }
                } else {
                    emojiEngine.getCategory(0).take(35)
                }
            } else {
                emojiEngine.search(q, CANDIDATE_POOL_SIZE - 1)
            }
            uiHandler.post {
                if (!isEmojiSearchMode || emojiSearchQuery.toString() != q) return@post
                activeEmojiSearchResults = matches
                renderEmojiSearchBarInPlace(q, matches)
            }
        }
    }

    private fun renderEmojiSearchBarInPlace(query: String, matches: List<EmojiEntry>) {
        idleStatusRow.visibility = View.GONE
        candidateScroll.visibility = View.VISIBLE
        candidateScroll.scrollTo(0, 0)

        // 槽位 0：搜索词 + 退出按钮
        val exitChip = candidatePool[0]
        exitChip.text = if (query.isEmpty()) "✕ 搜表情(输拼音/英/数)" else "✕ 搜:$query"
        exitChip.textSize = 12f
        styleCandidateChip(exitChip, highlight = true)
        exitChip.visibility = View.VISIBLE

        val count = minOf(matches.size, CANDIDATE_POOL_SIZE - 1)
        for (i in 1 until CANDIDATE_POOL_SIZE) {
            val chip = candidatePool[i]
            val emIdx = i - 1
            if (emIdx < count) {
                chip.text = matches[emIdx].emoji
                chip.textSize = 19f
                styleCandidateChip(chip, highlight = false)
                if (chip.visibility != View.VISIBLE) chip.visibility = View.VISIBLE
            } else if (chip.visibility != View.GONE) {
                chip.visibility = View.GONE
            }
        }
    }

    // ==================== 5. 功能 2：离线 6 语种翻译面板（简繁/英/日/韩/越） ====================

    private fun buildTranslateOverlay() {
        translateOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 顶部语言切换行：[简中] ⇄ [英语]  [读框] [返回]
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(34)
            ).apply { bottomMargin = dp(4) }
        }

        transSrcBtn = makeMiniPill(transSrcLang.label, currentTheme.funcKeyBg) {
            transSrcLang = TransLang.next(transSrcLang)
            if (transSrcLang == transDstLang) transDstLang = TransLang.next(transDstLang)
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }
        transSwapBtn = makeMiniPill("⇄", currentTheme.toolbarNeutralBg) {
            val tmp = transSrcLang
            transSrcLang = transDstLang
            transDstLang = tmp
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }
        transDstBtn = makeMiniPill(transDstLang.label, currentTheme.accentBg) {
            transDstLang = TransLang.next(transDstLang)
            if (transDstLang == transSrcLang) transDstLang = TransLang.next(transDstLang)
            persistTranslateLangs()
            runOfflineTranslationAsync()
        }

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(1), 1f)
        }

        transReadBoxBtn = makeMiniPill("读输入框", currentTheme.toolbarNeutralBg) {
            readHostTextAndTranslate()
        }
        transCloseBtn = makeMiniPill("返回", currentTheme.secondaryAccentBg) {
            showBodyPanel(BodyPanel.QWERTY)
        }

        topRow.addView(transSrcBtn)
        topRow.addView(transSwapBtn)
        topRow.addView(transDstBtn)
        topRow.addView(spacer)
        topRow.addView(transReadBoxBtn)
        topRow.addView(transCloseBtn)
        translateOverlay.addView(topRow)

        // 中部：原文预览 + 译文展示区
        transSourcePreview = TextView(this).apply {
            text = "原文：请在输入框打字或点下方“语音译”，再一键离线翻译"
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(currentTheme.idleHintText))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = roundedBg(currentTheme.candidateBarBg, 6)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(5) }
        }
        translateOverlay.addView(transSourcePreview)

        val resultScroll = ScrollView(this).apply {
            background = roundedBg(currentTheme.keyNormalBg, 8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            ).apply { bottomMargin = dp(6) }
        }
        transResultPreview = TextView(this).apply {
            text = "译文将显示在此（支持简中/繁中/英/日/韩/越纯离线互译）"
            textSize = 15f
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

        // 底部操作按钮行
        val actionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38))
        }

        transVoiceBtn = makeNumpadCell("🎙 语音译", 13f, true, isVerticalWeighted = false, weight = 1f) {
            if (isSensitiveLocked) {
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

        transReplaceBtn = makeNumpadCell("替换原句", 13f, false, isVerticalWeighted = false, weight = 1f) {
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

        transInsertBtn = makeNumpadCell("追加上屏", 13f, true, isVerticalWeighted = false, weight = 1f) {
            if (transResultText.isNotEmpty()) {
                currentInputConnection?.commitText(transResultText, 1)
                flashStatus("译文已追加上屏", currentTheme.statusNormalText)
            }
        }

        transSaveVaultBtn = makeNumpadCell("存剪贴板", 13f, false, isVerticalWeighted = false, weight = 1f) {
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
        if (!::transSrcBtn.isInitialized) return
        transSrcBtn.text = transSrcLang.label
        transDstBtn.text = transDstLang.label
    }

    private fun readHostTextAndTranslate() {
        val ic = currentInputConnection
        val selected = ic?.getSelectedText(0)?.toString().orEmpty()
        val text = if (selected.isNotEmpty()) {
            transSourceCharLen = 0
            selected
        } else {
            val before = ic?.getTextBeforeCursor(260, 0)?.toString().orEmpty()
            // 优先取最后一行非空文本
            val lastLine = before.substringAfterLast('\n').trim()
            val candidate = if (lastLine.isNotEmpty()) lastLine else before.trim()
            transSourceCharLen = candidate.length
            candidate
        }

        transSourceText = text
        if (text.isEmpty()) {
            transResultText = ""
            transSourcePreview.text = "原文：(输入框为空，可先打字或点下方“🎙 语音译”)"
            transResultPreview.text = "支持 简中 / 繁中(完整OpenCC) / 英语 / 日语 / 韩语 / 越南语 纯离线互译"
            return
        }
        runOfflineTranslationAsync()
    }

    private fun runOfflineTranslationAsync() {
        val src = transSourceText
        val sl = transSrcLang
        val dl = transDstLang
        if (src.isEmpty()) return
        transSourcePreview.text = "原文(${sl.label})：$src"
        transResultPreview.text = "离线翻译中..."

        auxExecutor.execute {
            val out = translator.translate(src, sl, dl)
            uiHandler.post {
                transResultText = out
                transResultPreview.text = if (out.isNotEmpty()) out else src
            }
        }
    }

    // ==================== 6. 功能 3：加密真实剪贴板 + 历史 + 虚假读取保护 ====================

    private fun buildClipboardOverlay() {
        clipboardOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 顶栏：标题 + 伪装保护开关 + 返回
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(30)
            ).apply { bottomMargin = dp(4) }
        }
        clipHeaderTitle = TextView(this).apply {
            text = "🔒 内部真实剪贴板（AES加密 · 不进系统板）"
            textSize = 11.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(Color.parseColor(currentTheme.statusPinyinText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        clipGuardToggleBtn = makeMiniPill("伪装:开", currentTheme.accentBg) {
            decoyClipboardGuard = !decoyClipboardGuard
            val cur = CryptoStore.loadSettings(this)
            CryptoStore.saveSettings(this, cur.copy(decoyClipboardGuard = decoyClipboardGuard))
            updateClipboardGuardBtn()
            if (decoyClipboardGuard) {
                val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(this)
                flashStatus("已开启虚假读取保护 · 系统板=$decoy", currentTheme.statusNormalText)
            } else {
                flashStatus("已关闭自动拦截伪装", currentTheme.statusWarnText)
            }
        }
        clipBackBtn = makeMiniPill("返回", currentTheme.secondaryAccentBg) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        headerRow.addView(clipHeaderTitle)
        headerRow.addView(clipGuardToggleBtn)
        headerRow.addView(clipBackBtn)
        clipboardOverlay.addView(headerRow)

        // 操作条：安全复制 / 安全剪切 / 写假占位 / 清空未置顶
        val opsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(34)
            ).apply { bottomMargin = dp(5) }
        }
        clipSafeCopyBtn = makeNumpadCell("安全复制", 12.5f, true, isVerticalWeighted = false, weight = 1f) {
            performSafeCopyOrCut(isCut = false)
        }
        clipSafeCutBtn = makeNumpadCell("安全剪切", 12.5f, true, isVerticalWeighted = false, weight = 1f) {
            performSafeCopyOrCut(isCut = true)
        }
        clipDecoyNowBtn = makeNumpadCell("写假占位", 12.5f, false, isVerticalWeighted = false, weight = 1f) {
            val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(this)
            flashStatus("系统剪贴板已伪装为: $decoy", currentTheme.statusWarnText)
        }
        clipClearUnpinnedBtn = makeNumpadCell("清未置顶", 12.5f, false, isVerticalWeighted = false, weight = 1f) {
            EncryptedClipboardManager.clearUnpinned(this)
            renderClipboardVaultList()
            flashStatus("已清空未置顶加密历史", currentTheme.statusWarnText)
        }
        opsRow.addView(clipSafeCopyBtn)
        opsRow.addView(clipSafeCutBtn)
        opsRow.addView(clipDecoyNowBtn)
        opsRow.addView(clipClearUnpinnedBtn)
        clipboardOverlay.addView(opsRow)

        // 历史列表（内部解密显示，点击直写 commitText 上屏）
        clipListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        val listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(clipListContainer)
        }
        clipboardOverlay.addView(listScroll)
    }

    private fun updateClipboardGuardBtn() {
        if (!::clipGuardToggleBtn.isInitialized) return
        clipGuardToggleBtn.text = if (decoyClipboardGuard) "伪装:开" else "伪装:关"
        clipGuardToggleBtn.background = roundedBg(
            if (decoyClipboardGuard) currentTheme.accentBg else currentTheme.funcKeyBg,
            6
        )
    }

    /**
     * 真正零系统剪贴板的安全复制/剪切：
     * 直接通过 InputConnection 读取文本 -> AES-GCM 加密存入输入法内部数据库 ->
     * 立即往 Android 系统剪贴板写入随机无意义占位文本。
     */
    private fun performSafeCopyOrCut(isCut: Boolean) {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)?.toString().orEmpty()
        val captured: String
        val hadSelection: Boolean

        if (selected.isNotEmpty()) {
            captured = selected
            hadSelection = true
        } else if (!isCut) {
            // 未选中文字点“安全复制”时，自动提取当前输入框全文直接加密入库（不碰系统剪贴板）
            val extracted = ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString().orEmpty()
            captured = if (extracted.isNotEmpty()) {
                extracted
            } else {
                ic.getTextBeforeCursor(500, 0)?.toString().orEmpty()
            }
            hadSelection = false
        } else {
            flashStatus("请先选中要安全剪切的文字", currentTheme.statusWarnText)
            return
        }

        if (captured.isEmpty()) {
            flashStatus("当前没有可复制的文字", currentTheme.statusWarnText)
            return
        }

        val decoy = EncryptedClipboardManager.saveToVault(
            context = this,
            realText = captured,
            source = if (isCut) "安全剪切" else "安全复制",
            writeDecoyToSystem = true
        )
        if (isCut && hadSelection) {
            ic.commitText("", 1)
        }
        if (activePanel == BodyPanel.CLIPBOARD) {
            renderClipboardVaultList()
        }
        val verb = if (isCut) "安全剪切" else "安全复制"
        flashStatus("已$verb(${captured.length}字)入加密库 · 系统板=$decoy", currentTheme.statusNormalText)
    }

    private fun renderClipboardVaultList() {
        if (!::clipListContainer.isInitialized) return
        updateClipboardGuardBtn()
        val t = currentTheme

        // 先顺手拦截一次外部系统板的新内容
        if (decoyClipboardGuard) {
            EncryptedClipboardManager.interceptSystemClipboardIfNeeded(this)
        }

        cachedVaultClips = EncryptedClipboardManager.loadHistory(this)
        clipHeaderTitle.text = "🔒 真实剪贴板(${cachedVaultClips.size}条) · 系统板仅假占位"
        clipListContainer.removeAllViews()

        if (cachedVaultClips.isEmpty()) {
            clipListContainer.addView(TextView(this).apply {
                text = "暂无加密剪贴记录。\n点上方“安全复制”可将文字直接加密存进这里，真实内容永不进入 Android 系统剪贴板；其他 App 读系统剪贴板只能拿到随机无意义占位文本。"
                textSize = 12f
                setTextColor(Color.parseColor(t.idleHintText))
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
            return
        }

        for (item in cachedVaultClips) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = keyBg(t.keyNormalBg, t.keyPressedBg, 7)
                setPadding(dp(8), dp(5), dp(6), dp(5))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4) }
            }

            val prefix = if (item.pinned) "📌 " else ""
            val singleLine = item.text.replace("\n", " ↵ ")
            val display = if (isPasswordLocked) {
                "${prefix}•••••• (${item.text.length}字 · 点击安全直输)"
            } else {
                val clipped = if (singleLine.length > 42) singleLine.take(42) + "…" else singleLine
                "$prefix$clipped"
            }

            val tv = TextView(this).apply {
                text = display
                textSize = 13f
                setTextColor(Color.parseColor(t.keyText))
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    // 核心：内部解密后走 commitText 直接上屏，全程不触碰系统 ClipboardManager
                    currentInputConnection?.commitText(item.text, 1)
                    flashStatus("已解密直输上屏(未走系统剪贴板)", currentTheme.statusNormalText)
                }
            }

            val pinBtn = makeMiniPill(if (item.pinned) "取消" else "置顶", if (item.pinned) t.accentBg else t.funcKeyBg) {
                EncryptedClipboardManager.togglePin(this, item.id)
                renderClipboardVaultList()
            }
            val delBtn = makeMiniPill("删", t.toolbarShredBg) {
                EncryptedClipboardManager.deleteItem(this, item.id)
                renderClipboardVaultList()
            }

            row.addView(tv)
            row.addView(pinBtn)
            row.addView(delBtn)
            clipListContainer.addView(row)
        }
    }

    // ==================== 7. 经典九宫格数字键盘 ====================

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

        val symBtn = makeNumpadCell("符", 15f, true, isVerticalWeighted = false, weight = 0.85f) {
            showBodyPanel(BodyPanel.SYMBOL)
        }
        numpadFuncBtns.add(symBtn)

        val returnBtn = makeNumpadCell("返回", 15f, true, isVerticalWeighted = false, weight = 1.05f) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        numpadFuncBtns.add(returnBtn)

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

        bottomRow.addView(symBtn)
        bottomRow.addView(returnBtn)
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

    // ==================== 8. 符号扩展面板 ====================

    private fun buildSymbolPanelOverlay() {
        symbolPanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        symbolKeyBtns.clear()
        symbolFuncBtns.clear()

        for (rowSyms in symbolPanelRows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            for (s in rowSyms) {
                val btn = makeNumpadCell(s, 17f, false, isVerticalWeighted = false, weight = 1f) {
                    currentInputConnection?.commitText(s, 1)
                }
                symbolKeyBtns.add(btn)
                row.addView(btn)
            }
            symbolPanelOverlay.addView(row)
        }

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val toNum = makeNumpadCell("123", 14f, true, isVerticalWeighted = false, weight = 1.2f) {
            showBodyPanel(BodyPanel.NUMPAD)
        }
        val toQwerty = makeNumpadCell("返回", 14f, true, isVerticalWeighted = false, weight = 1.2f) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        val sp = makeNumpadCell("空格", 14f, false, isVerticalWeighted = false, weight = 2.6f) {
            currentInputConnection?.commitText(" ", 1)
        }
        symbolDelBtn = makeNumpadCell("⌫", 17f, true, isVerticalWeighted = false, weight = 1.2f, onClick = null)
        attachRepeatDeleteTouch(symbolDelBtn)

        symbolEnterBtn = makeNumpadCell("↵", 18f, true, isVerticalWeighted = false, weight = 1.3f) {
            handleEnterKey()
        }

        symbolFuncBtns.add(toNum)
        symbolFuncBtns.add(toQwerty)
        symbolKeyBtns.add(sp)

        bottomRow.addView(toNum)
        bottomRow.addView(toQwerty)
        bottomRow.addView(sp)
        bottomRow.addView(symbolDelBtn)
        bottomRow.addView(symbolEnterBtn)
        symbolPanelOverlay.addView(bottomRow)
    }

    // ==================== 9. 功能中心面板（四格图标） ====================

    private fun buildMoreToolsOverlay() {
        moreToolsOverlay = LinearLayout(this).apply {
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
        moreToolsTileBtns.clear()

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }
        moreToolsTitle = TextView(this).apply {
            text = "听写工具箱（纯离线 · 零联网）"
            textSize = 12f
            setTextColor(Color.parseColor(currentTheme.statusPinyinText))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        moreToolsBackBtn = makeMiniPill("返回键盘", currentTheme.secondaryAccentBg) {
            showBodyPanel(BodyPanel.QWERTY)
        }
        headerRow.addView(moreToolsTitle)
        headerRow.addView(moreToolsBackBtn)
        moreToolsOverlay.addView(headerRow)

        val tilesRow1 = listOf(
            "加密剪贴板" to { showBodyPanel(BodyPanel.CLIPBOARD) },
            "离线翻译" to { openTranslatePanelWithAutoRead() },
            "7色皮肤" to { showBodyPanel(BodyPanel.SKIN) }
        )
        val tilesRow2 = listOf(
            "大屏语音" to {
                pendingVoiceForTranslate = false
                openVoicePanelAndListen(autoStart = true)
            },
            "私密直输" to { showBodyPanel(BodyPanel.PRIVATE_PHRASES) },
            "听写设置" to {
                val intent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
        )

        for (rowItems in listOf(tilesRow1, tilesRow2)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            for ((label, action) in rowItems) {
                val btn = Button(this).apply {
                    text = label
                    isAllCaps = false
                    textSize = 14f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(Color.parseColor(currentTheme.keyText))
                    background = keyBg(currentTheme.keyNormalBg, currentTheme.keyPressedBg, 10)
                    minWidth = 0
                    minimumWidth = 0
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        1f
                    ).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) }
                    setOnClickListener { action() }
                }
                moreToolsTileBtns.add(btn)
                row.addView(btn)
            }
            moreToolsOverlay.addView(row)
        }
    }

    // ==================== 10. 光标与安全编辑面板 (<I>) ====================

    private fun buildCursorEditOverlay() {
        cursorEditOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(8), dp(6), dp(8), dp(6))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        cursorActionBtns.clear()

        cursorTitle = TextView(this).apply {
            text = "光标移动与零系统板安全复制/剪切"
            textSize = 12f
            setTextColor(Color.parseColor(currentTheme.statusPinyinText))
            setPadding(dp(2), 0, dp(2), dp(4))
        }
        cursorEditOverlay.addView(cursorTitle)

        // Row 1: 全选 / 安全复制(不进系统板) / 安全剪切(不进系统板) / 加密剪贴板
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val selAllBtn = makeNumpadCell("全选", 13.5f, false, isVerticalWeighted = false, weight = 0.85f) {
            currentInputConnection?.performContextMenuAction(android.R.id.selectAll)
        }
        val safeCopyBtn = makeNumpadCell("安全复制", 13.5f, false, isVerticalWeighted = false, weight = 1.05f) {
            performSafeCopyOrCut(isCut = false)
        }
        val safeCutBtn = makeNumpadCell("安全剪切", 13.5f, false, isVerticalWeighted = false, weight = 1.05f) {
            performSafeCopyOrCut(isCut = true)
        }
        val openVaultBtn = makeNumpadCell("安全粘贴", 13.5f, false, isVerticalWeighted = false, weight = 1.05f) {
            showBodyPanel(BodyPanel.CLIPBOARD)
        }
        cursorActionBtns.addAll(listOf(selAllBtn, safeCopyBtn, safeCutBtn, openVaultBtn))
        row1.addView(selAllBtn)
        row1.addView(safeCopyBtn)
        row1.addView(safeCutBtn)
        row1.addView(openVaultBtn)
        cursorEditOverlay.addView(row1)

        // Row 2: ← 左移 / → 右移 / ⌫ 删字
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.15f)
        }
        val leftBtn = makeNumpadCell("← 左移光标", 15f, false, isVerticalWeighted = false, weight = 1.3f, onClick = null)
        attachRepeatNavTouch(leftBtn, KeyEvent.KEYCODE_DPAD_LEFT)
        cursorActionBtns.add(leftBtn)

        val rightBtn = makeNumpadCell("右移光标 →", 15f, false, isVerticalWeighted = false, weight = 1.3f, onClick = null)
        attachRepeatNavTouch(rightBtn, KeyEvent.KEYCODE_DPAD_RIGHT)
        cursorActionBtns.add(rightBtn)

        cursorDelBtn = makeNumpadCell("⌫ 删字", 15f, true, isVerticalWeighted = false, weight = 1f, onClick = null)
        attachRepeatDeleteTouch(cursorDelBtn)

        row2.addView(leftBtn)
        row2.addView(rightBtn)
        row2.addView(cursorDelBtn)
        cursorEditOverlay.addView(row2)

        // Row 3: 写假占位 / 粉碎系统板 / 返回键盘
        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val decoyBtn = makeNumpadCell("写假占位", 13.5f, true, isVerticalWeighted = false, weight = 1f) {
            val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(this)
            flashStatus("系统剪贴板已写假占位: $decoy", currentTheme.statusWarnText)
        }
        cursorActionBtns.add(decoyBtn)

        val shredEditBtn = makeNumpadCell("粉碎系统板", 13.5f, true, isVerticalWeighted = false, weight = 1f) {
            val ok = ClipboardShredder.shred(this)
            flashStatus(
                if (ok) "系统剪贴板已彻底清空" else "清空失败",
                if (ok) currentTheme.statusWarnText else currentTheme.statusDangerText
            )
        }
        cursorActionBtns.add(shredEditBtn)

        cursorBackBtn = makeNumpadCell("返回键盘", 13.5f, true, isVerticalWeighted = false, weight = 1.2f) {
            showBodyPanel(BodyPanel.QWERTY)
        }

        row3.addView(decoyBtn)
        row3.addView(shredEditBtn)
        row3.addView(cursorBackBtn)
        cursorEditOverlay.addView(row3)
    }

    private fun stopNavRepeat() {
        repeatNavKeyCode = 0
        uiHandler.removeCallbacks(navRepeatRunnable)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachRepeatNavTouch(btn: Button, keyCode: Int) {
        btn.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.isPressed = true
                    stopNavRepeat()
                    repeatNavKeyCode = keyCode
                    sendDownUpKeyEvents(keyCode)
                    uiHandler.postDelayed(navRepeatRunnable, 300L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    stopNavRepeat()
                    true
                }
                else -> false
            }
        }
    }

    // ==================== 11. 7 色皮肤原位同步换肤 ====================

    private fun applyThemeInPlace(theme: KeyboardTheme) {
        currentTheme = theme
        if (!::rootContainer.isInitialized) return

        rootContainer.setBackgroundColor(Color.parseColor(theme.rootBg))
        candidateBarFrame.setBackgroundColor(Color.parseColor(theme.candidateBarBg))

        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val chip = candidatePool[i]
            chip.tag = null
            if (chip.visibility == View.VISIBLE) {
                val hi = (isEmojiSearchMode && i == 0) || (!isEmojiSearchMode && showingPinyinMode && i == 0)
                styleCandidateChip(chip, highlight = hi)
            }
        }

        quickTransPill.background = roundedBg(theme.toolbarNeutralBg, 6)
        quickClipPill.background = roundedBg(theme.toolbarNeutralBg, 6)
        quickVoicePanelPill.background = roundedBg(theme.secondaryAccentBg, 6)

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

        if (::symbolPanelOverlay.isInitialized) {
            symbolPanelOverlay.setBackgroundColor(Color.parseColor(theme.rootBg))
            for (b in symbolKeyBtns) {
                b.setTextColor(Color.parseColor(theme.keyText))
                b.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 7)
            }
            for (b in symbolFuncBtns) {
                b.setTextColor(Color.parseColor(theme.funcKeyText))
                b.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 7)
            }
            symbolDelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            symbolDelBtn.background = keyBg(theme.funcKeyBg, "#991B1B", 7)
            symbolEnterBtn.setTextColor(Color.parseColor(theme.accentText))
            symbolEnterBtn.background = keyBg(theme.accentBg, theme.accentPressedBg, 7)
        }

        if (::moreToolsOverlay.isInitialized) {
            moreToolsOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            moreToolsTitle.setTextColor(Color.parseColor(theme.statusPinyinText))
            moreToolsBackBtn.background = roundedBg(theme.secondaryAccentBg, 6)
            for (b in moreToolsTileBtns) {
                b.setTextColor(Color.parseColor(theme.keyText))
                b.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 10)
            }
        }

        if (::emojiPanelOverlay.isInitialized) {
            emojiPanelOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            emojiTopBackBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            emojiTopBackBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 16)
            emojiSearchTriggerBtn.setTextColor(Color.parseColor(theme.keyText))
            emojiSearchTriggerBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 16)
            emojiCategoryTitleView.setTextColor(Color.parseColor(theme.idleHintText))
            emojiBottomInfoText.setTextColor(Color.parseColor(theme.idleHintText))
            emojiBottomBackBtn.setTextColor(Color.parseColor(theme.accentText))
            emojiBottomBackBtn.background = keyBg(theme.secondaryAccentBg, theme.secondaryAccentPressedBg, 7)
            emojiDelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            emojiDelBtn.background = keyBg(theme.funcKeyBg, "#991B1B", 7)
            refreshEmojiTabHighlights()
        }

        if (::translateOverlay.isInitialized) {
            translateOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            transSrcBtn.background = roundedBg(theme.funcKeyBg, 6)
            transSrcBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            transSwapBtn.background = roundedBg(theme.toolbarNeutralBg, 6)
            transDstBtn.background = roundedBg(theme.accentBg, 6)
            transReadBoxBtn.background = roundedBg(theme.toolbarNeutralBg, 6)
            transCloseBtn.background = roundedBg(theme.secondaryAccentBg, 6)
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
            clipboardOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            clipHeaderTitle.setTextColor(Color.parseColor(theme.statusPinyinText))
            updateClipboardGuardBtn()
            clipBackBtn.background = roundedBg(theme.secondaryAccentBg, 6)
            clipSafeCopyBtn.setTextColor(Color.parseColor(theme.accentText))
            clipSafeCopyBtn.background = keyBg(theme.accentBg, theme.accentPressedBg, 7)
            clipSafeCutBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            clipSafeCutBtn.background = keyBg(theme.funcKeyBg, theme.funcKeyPressedBg, 7)
            clipDecoyNowBtn.setTextColor(Color.parseColor(theme.keyText))
            clipDecoyNowBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 7)
            clipClearUnpinnedBtn.setTextColor(Color.parseColor(theme.keyText))
            clipClearUnpinnedBtn.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 7)
            if (activePanel == BodyPanel.CLIPBOARD) renderClipboardVaultList()
        }

        if (::cursorEditOverlay.isInitialized) {
            cursorEditOverlay.setBackgroundColor(Color.parseColor(theme.overlayBg))
            cursorTitle.setTextColor(Color.parseColor(theme.statusPinyinText))
            for (b in cursorActionBtns) {
                b.setTextColor(Color.parseColor(theme.keyText))
                b.background = keyBg(theme.keyNormalBg, theme.keyPressedBg, 7)
            }
            cursorDelBtn.setTextColor(Color.parseColor(theme.funcKeyText))
            cursorDelBtn.background = keyBg(theme.funcKeyBg, "#991B1B", 7)
            cursorBackBtn.setTextColor(Color.parseColor(theme.accentText))
            cursorBackBtn.background = keyBg(theme.secondaryAccentBg, theme.secondaryAccentPressedBg, 7)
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

    // ==================== 12. 主键盘固定网格 ====================

    private fun initKeyboardGridOnce() {
        gridKeyButtons.clear()
        keyboardRowsContainer.removeAllViews()

        for (rowIdx in 0 until 3) {
            val rowKeys = letterRows[rowIdx]
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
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
                        btn.setOnClickListener { handleGridCharPress(r, c) }
                    }
                }

                rowBtnList.add(btn)
                rowLayout.addView(btn)
            }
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
            commitFirstOrRaw()
            currentInputConnection?.commitText(ch, 1)
            lastCommittedWord = null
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
            commitFirstOrRaw()
            currentInputConnection?.commitText(ch, 1)
            lastCommittedWord = null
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

        langToggleBtn.text = if (isChineseMode) "中" else "EN"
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
            isChineseMode -> "空格"
            shiftState == ShiftState.CAPS_LOCK -> "SPACE (大写固定)"
            else -> "SPACE"
        }
        spaceBtn.setTextColor(Color.parseColor(t.keyText))
        spaceBtn.background = keyBg(t.keyNormalBg, t.keyPressedBg, 6)

        enterBtn.setTextColor(Color.parseColor(t.accentText))
        enterBtn.background = keyBg(t.accentBg, t.accentPressedBg, 6)
    }

    // ==================== 13. 大屏离线语音面板 ====================

    private fun buildVoicePanelOverlay() {
        voicePanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor(currentTheme.overlayBg))
            setPadding(dp(12), dp(10), dp(12), dp(10))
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
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = keyBg(currentTheme.accentBg, currentTheme.accentPressedBg, 28)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(62)
            ).apply {
                setMargins(dp(16), dp(2), dp(16), dp(12))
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
            val tip = if (voiceAutoStopOnSilence) "已开：说完停顿3.5秒自动识别" else "已关：说再长也不中途打断，手动点识别"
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
        if (isSensitiveLocked) {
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

        quickVoicePanelPill.alpha = if (isSensitiveLocked) 0.4f else 1f
        quickVoicePanelPill.background = roundedBg(t.secondaryAccentBg, 6)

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

    // ==================== 14. 私密直输面板 ====================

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

    // ==================== 15. 退格键三段加速连删 ====================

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
        if (composingPinyin.isNotEmpty()) {
            if (repeatCount >= 10) {
                composingPinyin.clear()
            } else {
                composingPinyin.deleteCharAt(composingPinyin.length - 1)
            }
            if (composingPinyin.isEmpty()) {
                ic.setComposingText("", 1)
                ic.finishComposingText()
                activePinyinCandidates = emptyList()
                refreshStatusBar()
                if (refreshPredictAfter) {
                    refreshPredictionsAsync(null)
                } else {
                    showIdleStatusView()
                }
            } else {
                updatePinyinCandidatesAsync()
            }
            return
        }

        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            val deleteCount = if (repeatCount >= 32) 2 else 1
            ic.deleteSurroundingText(deleteCount, 0)
        }
        lastCommittedWord = null
        if (refreshPredictAfter && activePanel == BodyPanel.QWERTY) {
            refreshPredictionsAsync(null)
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
                    uiHandler.postDelayed(deleteRepeatRunnable, 320L)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.isPressed = false
                    stopDeleteRepeat()
                    if (!isEmojiSearchMode && composingPinyin.isEmpty() && activePanel == BodyPanel.QWERTY) {
                        refreshPredictionsAsync(null)
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ==================== 16. 离线 SenseVoice 长句语音控制 ====================

    private fun handleQuickVoiceTap() {
        if (isSensitiveLocked) {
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
        if (isSensitiveLocked || isTranscribing) return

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
                        showIdleStatusView()
                        val icon = if (speaking) "● 说话中" else "● 聆听中"
                        val color = if (speaking) currentTheme.statusDangerText else currentTheme.statusWarnText
                        statusView.text = String.format("%s %.1fs（再点麦克风停止）", icon, sec)
                        statusView.setTextColor(Color.parseColor(color))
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
                    if (!isTranscribing) {
                        finishVoiceAndTranscribe()
                    }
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
            showIdleStatusView()
            updateVoicePanelControls()
            updateToolbarIconTints()
            statusView.text = "● 正在聆听...（可连续说长句）"
            statusView.setTextColor(Color.parseColor(currentTheme.statusDangerText))
            if (activePanel == BodyPanel.VOICE_PANEL) {
                voicePanelStatusText.text = "● 正在聆听... 放心说完整长句，说完点下方红色按钮"
                voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusDangerText))
            }
            if (!asrEngine.isLoaded()) {
                voiceExecutor.execute {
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
        showIdleStatusView()
        statusView.text = "● 离线识别中..."
        statusView.setTextColor(Color.parseColor(currentTheme.statusPinyinText))
        if (activePanel == BodyPanel.VOICE_PANEL) {
            voicePanelStatusText.text = "● 离线识别中（长句自动分段）..."
            voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusPinyinText))
        }

        voiceExecutor.execute {
            val samples = voiceRecorder.stopAndTakeSamples()
            if (samples.isEmpty()) {
                uiHandler.post {
                    isTranscribing = false
                    pendingVoiceForTranslate = false
                    updateVoicePanelControls()
                    updateToolbarIconTints()
                    flashStatus("未检测到有效人声", currentTheme.idleHintText)
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = "未检测到有效人声，请靠近麦克风重试"
                        voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.idleHintText))
                    }
                }
                return@execute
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
                    flashStatus(msg, currentTheme.statusDangerText)
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = msg
                        voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusDangerText))
                    }
                }
                return@execute
            }

            val recRes = asrEngine.transcribe(samples) { cur, total ->
                uiHandler.post {
                    val progressMsg = "离线长句识别中 ($cur/$total)..."
                    statusView.text = "● $progressMsg"
                    if (activePanel == BodyPanel.VOICE_PANEL) {
                        voicePanelStatusText.text = "● $progressMsg"
                    }
                }
            }

            uiHandler.post {
                isTranscribing = false
                val forTranslate = pendingVoiceForTranslate
                pendingVoiceForTranslate = false
                updateVoicePanelControls()
                updateToolbarIconTints()
                if (recRes.isSuccess) {
                    val text = recRes.getOrNull().orEmpty()
                    if (text.isNotEmpty() && !isSensitiveLocked) {
                        if (forTranslate && activePanel == BodyPanel.TRANSLATE) {
                            transSourceText = text
                            transSourceCharLen = 0
                            runOfflineTranslationAsync()
                            flashStatus("语音已识别并自动翻译", currentTheme.statusNormalText)
                        } else {
                            currentInputConnection?.commitText(text, 1)
                            lastCommittedWord = text.takeLast(minOf(4, text.length))
                            flashStatus("离线语音直写完成（${text.length}字）", currentTheme.statusNormalText)
                            if (activePanel == BodyPanel.VOICE_PANEL) {
                                voicePanelStatusText.text = "✓ 已上屏（${text.length}字），可直接继续点下面说下一句"
                                voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.statusNormalText))
                            } else {
                                refreshPredictionsAsync(lastCommittedWord)
                            }
                        }
                    } else {
                        flashStatus("未识别出文字", currentTheme.idleHintText)
                        if (activePanel == BodyPanel.VOICE_PANEL) {
                            voicePanelStatusText.text = "未识别出文字，请再试一次"
                            voicePanelStatusText.setTextColor(Color.parseColor(currentTheme.idleHintText))
                        }
                    }
                } else {
                    val err = recRes.exceptionOrNull()?.message ?: "识别失败"
                    flashStatus(err, currentTheme.statusDangerText)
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

    // ==================== 17. 零闪烁拼音与 40+ 下文联想 ====================

    private fun updatePinyinCandidatesAsync() {
        val py = composingPinyin.toString()
        if (py.isEmpty()) {
            activePinyinCandidates = emptyList()
            refreshStatusBar()
            refreshPredictionsAsync(lastCommittedWord)
            return
        }
        currentInputConnection?.setComposingText(py, 1)

        pinyinExecutor.execute {
            val list = pinyinEngine.query(py, CANDIDATE_POOL_SIZE)
            val err = pinyinEngine.lastError
            uiHandler.post {
                if (composingPinyin.toString() != py) return@post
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
        idleStatusRow.visibility = View.GONE
        candidateScroll.visibility = View.VISIBLE
        candidateScroll.scrollTo(0, 0)

        if (list.isEmpty()) {
            val raw = composingPinyin.toString()
            for (i in 0 until CANDIDATE_POOL_SIZE) {
                val chip = candidatePool[i]
                if (i == 0 && raw.isNotEmpty()) {
                    chip.text = raw
                    chip.textSize = 14f
                    styleCandidateChip(chip, highlight = true)
                    chip.visibility = View.VISIBLE
                } else if (chip.visibility != View.GONE) {
                    chip.visibility = View.GONE
                }
            }
            return
        }

        val count = minOf(list.size, CANDIDATE_POOL_SIZE)
        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val chip = candidatePool[i]
            if (i < count) {
                chip.text = list[i].text
                chip.textSize = 14f
                styleCandidateChip(chip, highlight = (i == 0))
                if (chip.visibility != View.VISIBLE) chip.visibility = View.VISIBLE
            } else if (chip.visibility != View.GONE) {
                chip.visibility = View.GONE
            }
        }
    }

    private fun commitPinyinCandidate(cand: PinyinCandidate) {
        val ic = currentInputConnection ?: return
        val prevWord = lastCommittedWord

        val remain = if (cand.consumedLen < composingPinyin.length) {
            composingPinyin.substring(cand.consumedLen)
        } else {
            ""
        }

        ic.commitText(cand.text, 1)

        if (!isSensitiveLocked) {
            pinyinExecutor.execute {
                CryptoStore.recordUserWord(applicationContext, cand.text)
                pinyinEngine.reloadUserFreq()
            }
            if (!prevWord.isNullOrEmpty()) {
                predictExecutor.execute {
                    CryptoStore.recordUserBigram(applicationContext, prevWord, cand.text)
                    predictEngine.reloadUserData()
                }
            }
        }

        lastCommittedWord = cand.text
        composingPinyin.clear()
        if (remain.isNotEmpty()) {
            composingPinyin.append(remain)
            updatePinyinCandidatesAsync()
        } else {
            activePinyinCandidates = emptyList()
            refreshStatusBar()
            refreshPredictionsAsync(cand.text)
        }
    }

    private fun refreshPredictionsAsync(anchorWord: String?) {
        if (isEmojiSearchMode || isSensitiveLocked || composingPinyin.isNotEmpty() || activePanel != BodyPanel.QWERTY) {
            if (!isEmojiSearchMode && isSensitiveLocked) showIdleStatusView()
            return
        }
        val before = currentInputConnection?.getTextBeforeCursor(10, 0)?.toString().orEmpty()
        if (before.isEmpty() && anchorWord.isNullOrEmpty()) {
            showIdleStatusView()
            return
        }

        predictExecutor.execute {
            val preds = predictEngine.predict(before, anchorWord, 45)
            uiHandler.post {
                if (isEmojiSearchMode || isSensitiveLocked || composingPinyin.isNotEmpty() || activePanel != BodyPanel.QWERTY) return@post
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
        idleStatusRow.visibility = View.GONE
        candidateScroll.visibility = View.VISIBLE
        candidateScroll.scrollTo(0, 0)

        val count = minOf(preds.size, CANDIDATE_POOL_SIZE)
        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val chip = candidatePool[i]
            if (i < count) {
                chip.text = preds[i]
                chip.textSize = 14f
                styleCandidateChip(chip, highlight = false)
                if (chip.visibility != View.VISIBLE) chip.visibility = View.VISIBLE
            } else if (chip.visibility != View.GONE) {
                chip.visibility = View.GONE
            }
        }
    }

    private fun showIdleStatusView() {
        if (!::idleStatusRow.isInitialized || isEmojiSearchMode) return
        showingPinyinMode = false
        activePinyinCandidates = emptyList()
        activePredictionWords = emptyList()
        candidateScroll.visibility = View.GONE
        idleStatusRow.visibility = View.VISIBLE
        refreshStatusBar()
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
        if (composingPinyin.isNotEmpty()) {
            if (commitRaw) {
                currentInputConnection?.commitText(composingPinyin.toString(), 1)
            } else {
                currentInputConnection?.finishComposingText()
            }
            composingPinyin.clear()
        }
        activePinyinCandidates = emptyList()
        if (::statusView.isInitialized && !isEmojiSearchMode) {
            refreshStatusBar()
        }
    }

    // ==================== 18. 主键盘按键处理（支持表情搜索输入 + 大小写固定 + 严格无自动纠错） ====================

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
                    if (now - lastShiftTapTime <= DOUBLE_TAP_MS) {
                        ShiftState.CAPS_LOCK
                    } else {
                        ShiftState.LOWER
                    }
                }
                ShiftState.CAPS_LOCK -> {
                    ShiftState.LOWER
                }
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

        // 表情搜索模式：直接把按键写入顶部搜索关键词并即时筛选全量表情
        if (isEmojiSearchMode) {
            if (emojiSearchQuery.length < 24) {
                emojiSearchQuery.append(key)
                updateEmojiSearchResultsAsync()
            }
            return
        }

        val ic = currentInputConnection ?: return

        if (isChineseMode && !isPasswordLocked && key.length == 1 && key[0] in 'a'..'z') {
            if (composingPinyin.length < 32) {
                composingPinyin.append(key)
                updatePinyinCandidatesAsync()
            }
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
            commitPinyinCandidate(first)
        } else {
            resetComposing(commitRaw = true)
        }
    }

    private fun handleSpaceKey() {
        if (isEmojiSearchMode) {
            if (activeEmojiSearchResults.isNotEmpty()) {
                commitEmojiAndRecord(activeEmojiSearchResults[0].emoji)
            }
            return
        }
        val ic = currentInputConnection ?: return
        if (composingPinyin.isNotEmpty()) {
            val first = activePinyinCandidates.firstOrNull()
            if (first != null) {
                commitPinyinCandidate(first)
            } else {
                resetComposing(commitRaw = true)
            }
            return
        }
        ic.commitText(" ", 1)
    }

    private fun handleEnterKey() {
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
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val isMultiLine = ((info?.inputType ?: 0) and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0

        if (!isMultiLine &&
            action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            ic.performEditorAction(action)
        } else {
            ic.commitText("\n", 1)
        }
    }

    private fun refreshStatusBar() {
        if (!::statusView.isInitialized) return
        val t = currentTheme
        val guardTag = if (decoyClipboardGuard) "·伪装护盾" else ""
        when {
            isPasswordLocked -> {
                statusView.text = "● 安全熔断(密码框) 零记录"
                statusView.setTextColor(Color.parseColor(t.statusDangerText))
            }
            isSensitiveLocked -> {
                val lang = if (isChineseMode) "中" else "EN"
                statusView.text = "● 熔断($sensitiveReason/$lang)"
                statusView.setTextColor(Color.parseColor(t.statusWarnText))
            }
            activePanel == BodyPanel.NUMPAD -> {
                statusView.text = "● 数字九宫格$guardTag"
                statusView.setTextColor(Color.parseColor(t.statusNormalText))
            }
            activePanel == BodyPanel.TRANSLATE -> {
                statusView.text = "● 离线翻译(${transSrcLang.label}→${transDstLang.label})"
                statusView.setTextColor(Color.parseColor(t.statusPinyinText))
            }
            activePanel == BodyPanel.CLIPBOARD -> {
                statusView.text = "● 内部加密真实剪贴板"
                statusView.setTextColor(Color.parseColor(t.statusPinyinText))
            }
            isChineseMode -> {
                statusView.text = "● 听写中文$guardTag"
                statusView.setTextColor(Color.parseColor(t.statusNormalText))
            }
            shiftState == ShiftState.CAPS_LOCK -> {
                statusView.text = "● 英文(大写固定)$guardTag"
                statusView.setTextColor(Color.parseColor(t.statusPinyinText))
            }
            else -> {
                statusView.text = "● 英文(小写固定)$guardTag"
                statusView.setTextColor(Color.parseColor(t.statusNormalText))
            }
        }
        updateVoicePanelControls()
    }

    private fun flashStatus(msg: String, colorHex: String) {
        if (isEmojiSearchMode) return
        uiHandler.removeCallbacks(statusRestoreRunnable)
        showIdleStatusView()
        statusView.text = "● $msg"
        statusView.setTextColor(Color.parseColor(colorHex))
        uiHandler.postDelayed(statusRestoreRunnable, 1900L)
    }

    // ==================== 19. UI 工厂方法 ====================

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
