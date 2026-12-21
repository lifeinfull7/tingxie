package com.local.pureime.ime

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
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
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.local.pureime.asr.SherpaSenseVoiceEngine
import com.local.pureime.asr.VoiceRecorder
import com.local.pureime.pinyin.PinyinCandidate
import com.local.pureime.pinyin.PinyinEngine
import com.local.pureime.predict.PredictEngine
import com.local.pureime.security.ClipboardShredder
import com.local.pureime.security.CryptoStore
import com.local.pureime.security.SensitiveDetector
import com.local.pureime.ui.MainActivity
import java.util.concurrent.Executors

class PureInputMethodService : InputMethodService() {

    private enum class ShiftState {
        LOWER,      // 小写固定
        SHIFT_ONCE, // 单次大写
        CAPS_LOCK   // 大写固定 (Caps Lock)
    }

    companion object {
        private const val CANDIDATE_POOL_SIZE = 60
        private const val DOUBLE_TAP_MS = 450L
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val pinyinExecutor = Executors.newSingleThreadExecutor()
    private val predictExecutor = Executors.newSingleThreadExecutor()
    private val voiceExecutor = Executors.newSingleThreadExecutor()

    private lateinit var pinyinEngine: PinyinEngine
    private lateinit var predictEngine: PredictEngine
    private lateinit var asrEngine: SherpaSenseVoiceEngine
    private val voiceRecorder = VoiceRecorder()

    // 固定结构视图引用（创建一次，永不 removeAllViews 重建，彻底消除打字闪烁）
    private lateinit var rootContainer: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var voiceQuickBtn: Button
    private lateinit var voicePanelBtn: Button
    private lateinit var privatePanelToggleBtn: Button
    private lateinit var shredBtn: Button

    private lateinit var candidateScroll: HorizontalScrollView
    private lateinit var candidateContainer: LinearLayout
    private lateinit var idleHintView: TextView
    private val candidatePool = ArrayList<TextView>(CANDIDATE_POOL_SIZE)
    private var activePinyinCandidates: List<PinyinCandidate> = emptyList()
    private var activePredictionWords: List<String> = emptyList()
    private var showingPinyinMode = false

    private lateinit var bodyStack: FrameLayout
    private lateinit var keyboardRowsContainer: LinearLayout
    private lateinit var privatePanelOverlay: LinearLayout
    private lateinit var privatePanelList: LinearLayout

    // 弹出式大屏语音输入面板（等高覆盖键盘区，零跳动零闪烁）
    private lateinit var voicePanelOverlay: LinearLayout
    private lateinit var voicePanelStatusText: TextView
    private lateinit var voiceVolumeBarFill: View
    private lateinit var voiceMainActionBtn: Button
    private lateinit var voiceAutoStopToggleBtn: Button

    // 34 个固定按键引用
    private val gridKeyButtons = ArrayList<ArrayList<Button>>()
    private lateinit var symbolToggleBtn: Button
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
    private var isSymbolMode = false
    private var isPrivatePanelVisible = false
    private var isVoicePanelVisible = false
    private var isSensitiveLocked = false
    private var isPasswordLocked = false
    private var sensitiveReason = ""
    private var isTranscribing = false
    private var voiceAutoStopOnSilence = false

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

    private val idleReleaseRunnable = Runnable {
        voiceExecutor.execute {
            if (!voiceRecorder.isActive() && !isTranscribing) {
                asrEngine.release()
            }
        }
    }

    private val statusRestoreRunnable = Runnable {
        if (!voiceRecorder.isActive() && !isTranscribing) {
            refreshStatusBar()
        }
    }

    private val letterRows = listOf(
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
        listOf("SHIFT", "z", "x", "c", "v", "b", "n", "m", "DEL")
    )

    private val symbolRows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("，", "。", "？", "！", "、", "：", "；", "（", "）"),
        listOf("ABC", "@", "#", "_", "-", "/", "\"", "+", "DEL")
    )

    override fun onCreate() {
        super.onCreate()
        pinyinEngine = PinyinEngine(applicationContext)
        predictEngine = PredictEngine(applicationContext)
        asrEngine = SherpaSenseVoiceEngine(applicationContext)
        voiceAutoStopOnSilence = CryptoStore.loadSettings(applicationContext).voiceAutoStopOnSilence
        pinyinExecutor.execute { pinyinEngine.ensureOpen() }
        predictExecutor.execute { predictEngine.ensureOpen() }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onCreateInputView(): View {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#14161A"))
            setPadding(dp(4), dp(6), dp(4), dp(8))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        // 1. 固定高度顶部状态与功能栏（拼音缓冲直接原位显示在此，窗口高度永不跳变）
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(36)
            )
        }

        statusView = TextView(this).apply {
            text = "● 离线中文 · 零联网"
            textSize = 12f
            setTextColor(Color.parseColor("#4ADE80"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        privatePanelToggleBtn = makeToolbarButton("私密", "#263042") {
            togglePrivatePanel()
        }

        voiceQuickBtn = makeToolbarButton("语音", "#1E40AF") {
            handleQuickVoiceTap()
        }

        voicePanelBtn = makeToolbarButton("语音面板", "#0F766E") {
            openVoicePanelAndListen(autoStart = true)
        }

        shredBtn = makeToolbarButton("粉碎", "#5C1E24") {
            val ok = ClipboardShredder.shred(this)
            flashStatus(if (ok) "剪贴板已覆写清空" else "剪贴板清空失败", if (ok) "#FBBF24" else "#F87171")
        }

        toolbar.addView(statusView)
        toolbar.addView(privatePanelToggleBtn)
        toolbar.addView(voiceQuickBtn)
        toolbar.addView(voicePanelBtn)
        toolbar.addView(shredBtn)
        rootContainer.addView(toolbar)

        // 2. 固定高度横滑候选词/40+下文联想栏（使用 60 个预分配复用视图，零重建零闪烁）
        candidateContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        initCandidatePool()

        candidateScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor("#181C24"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { bottomMargin = dp(4) }
            addView(candidateContainer)
        }
        rootContainer.addView(candidateScroll)

        // 3. 固定高度主体区 FrameLayout：底层标准键盘 + 顶层大屏语音面板 + 私有直输面板（完全等高覆盖，切换零闪烁）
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

        buildPrivatePanelOverlay()
        bodyStack.addView(privatePanelOverlay)

        buildVoicePanelOverlay()
        bodyStack.addView(voicePanelOverlay)

        rootContainer.addView(bodyStack)

        updateKeyboardVisuals()
        refreshStatusBar()
        showIdleCandidateHint()
        return rootContainer
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        stopDeleteRepeat()

        // 宿主 App 仅刷新光标触发 restarting=true 时，避免重置当前面板或引起闪烁
        if (restarting && ::keyboardRowsContainer.isInitialized) {
            return
        }

        cachedBlacklist = CryptoStore.loadBlacklist(this)
        voiceAutoStopOnSilence = CryptoStore.loadSettings(this).voiceAutoStopOnSilence
        val result = SensitiveDetector.evaluate(info, cachedBlacklist)
        isSensitiveLocked = result.isSensitive
        isPasswordLocked = result.isPassword
        sensitiveReason = result.reason

        resetComposing(commitRaw = false)
        lastCommittedWord = null
        hidePrivatePanel()
        if (isSensitiveLocked) {
            closeVoicePanel(cancelRecording = true)
        }

        if (isPasswordLocked) {
            voiceRecorder.cancelAndWipe()
            if (isChineseMode) wasForcedAsciiByPassword = true
            isChineseMode = false
            showIdleCandidateHint()
        } else {
            if (wasForcedAsciiByPassword) {
                isChineseMode = true
                wasForcedAsciiByPassword = false
            }
            if (isSensitiveLocked) {
                voiceRecorder.cancelAndWipe()
                showIdleCandidateHint()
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
        voiceRecorder.cancelAndWipe()
        resetComposing(commitRaw = false)
        hidePrivatePanel()
        closeVoicePanel(cancelRecording = true)
        showIdleCandidateHint()
        uiHandler.removeCallbacks(idleReleaseRunnable)
        uiHandler.postDelayed(idleReleaseRunnable, 180_000L)
    }

    override fun onDestroy() {
        stopDeleteRepeat()
        voiceRecorder.cancelAndWipe()
        uiHandler.removeCallbacksAndMessages(null)
        pinyinExecutor.execute { pinyinEngine.close() }
        predictExecutor.execute { predictEngine.close() }
        voiceExecutor.execute { asrEngine.release() }
        pinyinExecutor.shutdown()
        predictExecutor.shutdown()
        voiceExecutor.shutdown()
        cachedPhrases = emptyList()
        super.onDestroy()
    }

    // ==================== 零闪烁预分配：键盘网格 + 候选池 ====================

    private fun initCandidatePool() {
        candidateContainer.removeAllViews()
        candidatePool.clear()

        idleHintView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
            maxLines = 1
        }
        candidateContainer.addView(idleHintView)

        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val idx = i
            val chip = TextView(this).apply {
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#E5E7EB"))
                background = keyBg("#232A38", "#3B82F6", 8)
                setPadding(dp(11), dp(4), dp(11), dp(4))
                minHeight = dp(32)
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32)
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
        if (showingPinyinMode) {
            if (activePinyinCandidates.isEmpty()) {
                if (index == 0 && composingPinyin.isNotEmpty()) {
                    resetComposing(commitRaw = true)
                    showIdleCandidateHint()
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
                val btn = makeKeyButton(keyCode, "#20242C", "#3B4252", weight, null)

                when {
                    r == 2 && c == rowKeys.lastIndex -> {
                        attachRepeatDeleteTouch(btn)
                    }
                    r == 2 && c == 0 -> {
                        btn.setOnClickListener { handleShiftOrAbcClick() }
                        btn.setOnLongClickListener {
                            if (!isSymbolMode) {
                                lockCapsDirectly()
                                true
                            } else {
                                false
                            }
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

        // 底部功能行（固定创建一次）
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(2))
        }
        symbolToggleBtn = makeKeyButton("123", "#2B313B", "#4B5563", 1.35f) {
            resetComposing(commitRaw = true)
            isSymbolMode = !isSymbolMode
            updateKeyboardVisuals()
            refreshStatusBar()
        }
        langToggleBtn = makeKeyButton("中", "#0F766E", "#115E59", 1.15f) {
            if (isPasswordLocked) {
                flashStatus("密码框锁定直输字符", "#F87171")
                return@makeKeyButton
            }
            resetComposing(commitRaw = true)
            isChineseMode = !isChineseMode
            isSymbolMode = false
            updateKeyboardVisuals()
            refreshStatusBar()
            if (composingPinyin.isEmpty()) showIdleCandidateHint()
        }
        commaBtn = makeKeyButton("，", "#20242C", "#3B4252", 0.9f) {
            val ch = if (isChineseMode && !isSymbolMode) "，" else ","
            commitFirstOrRaw()
            currentInputConnection?.commitText(ch, 1)
            lastCommittedWord = null
            showIdleCandidateHint()
        }
        spaceBtn = makeKeyButton("空格", "#20242C", "#3B4252", 3.4f) {
            handleSpaceKey()
        }
        periodBtn = makeKeyButton("。", "#20242C", "#3B4252", 0.9f) {
            val ch = if (isChineseMode && !isSymbolMode) "。" else "."
            commitFirstOrRaw()
            currentInputConnection?.commitText(ch, 1)
            lastCommittedWord = null
            showIdleCandidateHint()
        }
        enterBtn = makeKeyButton("回车", "#1D4ED8", "#2563EB", 1.6f) {
            handleEnterKey()
        }

        bottomRow.addView(symbolToggleBtn)
        bottomRow.addView(langToggleBtn)
        bottomRow.addView(commaBtn)
        bottomRow.addView(spaceBtn)
        bottomRow.addView(periodBtn)
        bottomRow.addView(enterBtn)
        keyboardRowsContainer.addView(bottomRow)
    }

    /**
     * 仅原位刷新按钮文案和背景色，彻底杜绝删除/重建 View 导致的键盘闪烁。
     */
    private fun updateKeyboardVisuals() {
        if (gridKeyButtons.isEmpty()) return
        val sourceRows = if (isSymbolMode) symbolRows else letterRows
        val showUpper = !isSymbolMode && !isChineseMode && (shiftState != ShiftState.LOWER)

        for (r in 0 until 3) {
            val rowBtns = gridKeyButtons[r]
            val keys = sourceRows[r]
            for (c in rowBtns.indices) {
                val btn = rowBtns[c]
                val rawKey = keys[c]
                when {
                    r == 2 && c == 0 -> {
                        if (isSymbolMode) {
                            btn.text = "ABC"
                            btn.textSize = 13f
                            btn.typeface = Typeface.DEFAULT
                            btn.background = keyBg("#2B313B", "#4B5563", 6)
                        } else {
                            when (shiftState) {
                                ShiftState.LOWER -> {
                                    btn.text = "⇧"
                                    btn.textSize = 16f
                                    btn.typeface = Typeface.DEFAULT
                                    btn.background = keyBg("#2B313B", "#4B5563", 6)
                                }
                                ShiftState.SHIFT_ONCE -> {
                                    btn.text = "⇧"
                                    btn.textSize = 16f
                                    btn.typeface = Typeface.DEFAULT_BOLD
                                    btn.background = keyBg("#2563EB", "#3B82F6", 6)
                                }
                                ShiftState.CAPS_LOCK -> {
                                    btn.text = "⇪锁定"
                                    btn.textSize = 12f
                                    btn.typeface = Typeface.DEFAULT_BOLD
                                    btn.background = keyBg("#0284C7", "#0369A1", 6)
                                }
                            }
                        }
                    }
                    r == 2 && c == rowBtns.lastIndex -> {
                        btn.text = "⌫"
                        btn.textSize = 16f
                        btn.background = keyBg("#2B313B", "#991B1B", 6)
                    }
                    else -> {
                        val display = if (showUpper && rawKey.length == 1) rawKey.uppercase() else rawKey
                        if (btn.text.toString() != display) {
                            btn.text = display
                        }
                        btn.textSize = 17f
                    }
                }
            }
        }

        symbolToggleBtn.text = if (isSymbolMode) "ABC" else "123"
        langToggleBtn.text = if (isChineseMode) "中" else "EN"
        langToggleBtn.background = keyBg(
            if (isChineseMode) "#0F766E" else "#2B313B",
            "#115E59",
            6
        )
        commaBtn.text = if (isChineseMode && !isSymbolMode) "，" else ","
        periodBtn.text = if (isChineseMode && !isSymbolMode) "。" else "."
        spaceBtn.text = when {
            isChineseMode -> "空格"
            shiftState == ShiftState.CAPS_LOCK -> "SPACE (大写固定)"
            else -> "SPACE"
        }
    }

    // ==================== 弹出式大屏离线语音输入面板 ====================

    private fun buildVoicePanelOverlay() {
        voicePanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.parseColor("#121722"))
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
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, dp(2), 0, dp(8))
        }
        voicePanelOverlay.addView(voicePanelStatusText)

        // 实时音量能量条容器
        val meterTrack = FrameLayout(this).apply {
            background = roundedBg("#1E293B", 6)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(10)
            ).apply { bottomMargin = dp(12) }
        }
        voiceVolumeBarFill = View(this).apply {
            background = roundedBg("#38BDF8", 6)
            layoutParams = FrameLayout.LayoutParams(dp(8), FrameLayout.LayoutParams.MATCH_PARENT)
        }
        meterTrack.addView(voiceVolumeBarFill)
        voicePanelOverlay.addView(meterTrack)

        // 中央超大语音触发/结束按钮
        voiceMainActionBtn = Button(this).apply {
            text = "🎙 点此开始说话"
            isAllCaps = false
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = keyBg("#1D4ED8", "#2563EB", 28)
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
                    startVoiceCapture(keepVoicePanelOpen = true)
                }
            }
        }
        voicePanelOverlay.addView(voiceMainActionBtn)

        // 底部快捷操作栏：取消重录 + 长按连删 + 自动断句开关 + 返回键盘
        val bottomTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val cancelBtn = makeKeyButton("取消重录", "#374151", "#4B5563", 1f) {
            voiceRecorder.cancelAndWipe()
            updateVoiceVolumeBar(0f)
            updateVoicePanelControls()
            refreshStatusBar()
            voicePanelStatusText.text = "已清空录音缓存，可随时重新说话"
            voicePanelStatusText.setTextColor(Color.parseColor("#9CA3AF"))
        }

        val voiceDelBtn = makeKeyButton("⌫ 删字", "#4B1D24", "#991B1B", 0.9f, null)
        attachRepeatDeleteTouch(voiceDelBtn)

        voiceAutoStopToggleBtn = makeKeyButton("自动停:关", "#1F2937", "#374151", 1.15f) {
            voiceAutoStopOnSilence = !voiceAutoStopOnSilence
            val old = CryptoStore.loadSettings(this)
            CryptoStore.saveSettings(this, old.copy(voiceAutoStopOnSilence = voiceAutoStopOnSilence))
            updateVoicePanelControls()
            val tip = if (voiceAutoStopOnSilence) "已开：说完停顿3.5秒自动识别" else "已关：说再长也不中途打断，手动点识别"
            voicePanelStatusText.text = tip
            voicePanelStatusText.setTextColor(Color.parseColor("#FBBF24"))
        }

        val backBtn = makeKeyButton("返回键盘", "#0F766E", "#115E59", 1f) {
            closeVoicePanel(cancelRecording = false)
        }

        bottomTools.addView(cancelBtn)
        bottomTools.addView(voiceDelBtn)
        bottomTools.addView(voiceAutoStopToggleBtn)
        bottomTools.addView(backBtn)
        voicePanelOverlay.addView(bottomTools)
    }

    private fun openVoicePanelAndListen(autoStart: Boolean) {
        if (isSensitiveLocked) {
            flashStatus("安全熔断中：已禁用语音", "#F87171")
            return
        }
        hidePrivatePanel()
        isVoicePanelVisible = true
        voicePanelOverlay.visibility = View.VISIBLE
        updateVoicePanelControls()
        if (autoStart && !voiceRecorder.isActive() && !isTranscribing) {
            startVoiceCapture(keepVoicePanelOpen = true)
        }
    }

    private fun closeVoicePanel(cancelRecording: Boolean) {
        if (cancelRecording) {
            voiceRecorder.cancelAndWipe()
        }
        isVoicePanelVisible = false
        if (::voicePanelOverlay.isInitialized) {
            voicePanelOverlay.visibility = View.GONE
        }
        updateVoiceVolumeBar(0f)
        updateVoicePanelControls()
        refreshStatusBar()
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
        voiceAutoStopToggleBtn.text = if (voiceAutoStopOnSilence) "自动停:开" else "自动停:关"
        voiceAutoStopToggleBtn.background = keyBg(
            if (voiceAutoStopOnSilence) "#1D4ED8" else "#1F2937",
            "#374151",
            6
        )

        when {
            isSensitiveLocked -> {
                voiceQuickBtn.text = "禁语音"
                voiceQuickBtn.alpha = 0.45f
                voicePanelBtn.alpha = 0.45f
            }
            voiceRecorder.isActive() -> {
                voiceQuickBtn.text = "停止"
                voiceQuickBtn.background = roundedBg("#DC2626", 6)
                voiceQuickBtn.alpha = 1.0f
                voicePanelBtn.alpha = 1.0f

                voiceMainActionBtn.text = "⏹ 说完了 · 点此识别上屏"
                voiceMainActionBtn.background = keyBg("#DC2626", "#B91C1C", 28)
            }
            isTranscribing -> {
                voiceQuickBtn.text = "识别中"
                voiceQuickBtn.background = roundedBg("#2563EB", 6)
                voiceQuickBtn.alpha = 0.85f
                voicePanelBtn.alpha = 0.85f

                voiceMainActionBtn.text = "⏳ 离线分段识别中..."
                voiceMainActionBtn.background = keyBg("#2563EB", "#1D4ED8", 28)
            }
            else -> {
                voiceQuickBtn.text = "语音"
                voiceQuickBtn.background = roundedBg("#1E40AF", 6)
                voiceQuickBtn.alpha = 1.0f
                voicePanelBtn.alpha = 1.0f

                voiceMainActionBtn.text = "🎙 点此开始说话"
                voiceMainActionBtn.background = keyBg("#1D4ED8", "#2563EB", 28)
            }
        }
    }

    // ==================== 私有直输面板（等高覆盖，不引起窗口高度跳动） ====================

    private fun buildPrivatePanelOverlay() {
        privatePanelOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#131823"))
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
        val title = TextView(this).apply {
            text = "私密直输（AES 本地加密，直接上屏不走剪贴板）"
            textSize = 12f
            setTextColor(Color.parseColor("#93C5FD"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = makeToolbarButton("返回键盘", "#0F766E") {
            hidePrivatePanel()
        }
        headerRow.addView(title)
        headerRow.addView(closeBtn)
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

    private fun togglePrivatePanel() {
        if (isPrivatePanelVisible) {
            hidePrivatePanel()
        } else {
            closeVoicePanel(cancelRecording = false)
            cachedPhrases = CryptoStore.loadPhrases(this)
            renderPrivatePanelItems()
            isPrivatePanelVisible = true
            privatePanelOverlay.visibility = View.VISIBLE
        }
    }

    private fun hidePrivatePanel() {
        isPrivatePanelVisible = false
        cachedPhrases = emptyList()
        if (::privatePanelList.isInitialized) {
            privatePanelList.removeAllViews()
        }
        if (::privatePanelOverlay.isInitialized) {
            privatePanelOverlay.visibility = View.GONE
        }
    }

    private fun renderPrivatePanelItems() {
        privatePanelList.removeAllViews()
        if (cachedPhrases.isEmpty()) {
            privatePanelList.addView(TextView(this).apply {
                text = "暂无私有短语，请在主界面添加"
                textSize = 13f
                setTextColor(Color.parseColor("#9CA3AF"))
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
                setTextColor(Color.parseColor("#E5E7EB"))
                background = keyBg("#1F2937", "#374151", 8)
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(12), dp(6), dp(12), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(40)
                ).apply { setMargins(dp(4), 0, dp(4), 0) }
                setOnClickListener {
                    currentInputConnection?.commitText(phrase, 1)
                    flashStatus("已直写上屏(未走剪贴板)", "#34D399")
                }
            }
            privatePanelList.addView(chip)
        }
    }

    // ==================== 退格键三段加速连删 ====================

    private fun stopDeleteRepeat() {
        isDeleteHeld = false
        deleteRepeatCount = 0
        uiHandler.removeCallbacks(deleteRepeatRunnable)
    }

    private fun performDeleteTick(repeatCount: Int, refreshPredictAfter: Boolean) {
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
                    showIdleCandidateHint()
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
        if (refreshPredictAfter) {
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
                    if (composingPinyin.isEmpty()) {
                        refreshPredictionsAsync(null)
                    }
                    true
                }
                else -> false
            }
        }
    }

    // ==================== 离线 SenseVoice 长句语音控制 ====================

    private fun handleQuickVoiceTap() {
        if (isSensitiveLocked) {
            flashStatus("安全熔断中：已禁用语音", "#F87171")
            return
        }
        if (isTranscribing) return
        if (voiceRecorder.isActive()) {
            finishVoiceAndTranscribe()
        } else {
            startVoiceCapture(keepVoicePanelOpen = isVoicePanelVisible)
        }
    }

    private fun startVoiceCapture(keepVoicePanelOpen: Boolean) {
        if (isSensitiveLocked || isTranscribing) return

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            flashStatus("请先在主界面授予本地录音权限", "#FBBF24")
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("request_audio_perm", true)
            }
            startActivity(intent)
            return
        }

        if (!asrEngine.isModelBundled()) {
            flashStatus("未检测到内置语音模型", "#F87171")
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
                        val icon = if (speaking) "● 说话中" else "● 聆听中"
                        val tip = String.format("%s %.1fs（说完点停止）", icon, sec)
                        statusView.text = tip
                        statusView.setTextColor(Color.parseColor(if (speaking) "#F87171" else "#FBBF24"))
                        if (isVoicePanelVisible) {
                            voicePanelStatusText.text = String.format("%s %.1fs / 最长90秒", icon, sec)
                            voicePanelStatusText.setTextColor(Color.parseColor(if (speaking) "#F87171" else "#FBBF24"))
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
                    flashStatus(err, "#F87171")
                    if (isVoicePanelVisible) {
                        voicePanelStatusText.text = err
                        voicePanelStatusText.setTextColor(Color.parseColor("#F87171"))
                    }
                }
            }
        )

        if (started) {
            if (keepVoicePanelOpen) {
                isVoicePanelVisible = true
                voicePanelOverlay.visibility = View.VISIBLE
            }
            updateVoicePanelControls()
            statusView.text = "● 正在聆听...（可连续说长句）"
            statusView.setTextColor(Color.parseColor("#F87171"))
            if (isVoicePanelVisible) {
                voicePanelStatusText.text = "● 正在聆听... 放心说完整长句，说完点下方红色按钮"
                voicePanelStatusText.setTextColor(Color.parseColor("#F87171"))
            }
            if (!asrEngine.isLoaded()) {
                voiceExecutor.execute {
                    asrEngine.ensureLoaded { msg ->
                        uiHandler.post {
                            if (!voiceRecorder.isActive() && isTranscribing) {
                                statusView.text = "● $msg"
                                if (isVoicePanelVisible) voicePanelStatusText.text = msg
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
        statusView.text = "● 离线识别中..."
        statusView.setTextColor(Color.parseColor("#60A5FA"))
        if (isVoicePanelVisible) {
            voicePanelStatusText.text = "● 离线识别中（长句自动分段）..."
            voicePanelStatusText.setTextColor(Color.parseColor("#60A5FA"))
        }

        voiceExecutor.execute {
            val samples = voiceRecorder.stopAndTakeSamples()
            if (samples.isEmpty()) {
                uiHandler.post {
                    isTranscribing = false
                    updateVoicePanelControls()
                    flashStatus("未检测到有效人声", "#9CA3AF")
                    if (isVoicePanelVisible) {
                        voicePanelStatusText.text = "未检测到有效人声，请靠近麦克风重试"
                        voicePanelStatusText.setTextColor(Color.parseColor("#9CA3AF"))
                    }
                }
                return@execute
            }

            val loadRes = asrEngine.ensureLoaded { msg ->
                uiHandler.post {
                    statusView.text = "● $msg"
                    if (isVoicePanelVisible) voicePanelStatusText.text = msg
                }
            }
            if (loadRes.isFailure) {
                samples.fill(0f)
                val msg = loadRes.exceptionOrNull()?.message ?: "模型加载失败"
                uiHandler.post {
                    isTranscribing = false
                    updateVoicePanelControls()
                    flashStatus(msg, "#F87171")
                    if (isVoicePanelVisible) {
                        voicePanelStatusText.text = msg
                        voicePanelStatusText.setTextColor(Color.parseColor("#F87171"))
                    }
                }
                return@execute
            }

            val recRes = asrEngine.transcribe(samples) { cur, total ->
                uiHandler.post {
                    val progressMsg = "离线长句识别中 ($cur/$total)..."
                    statusView.text = "● $progressMsg"
                    if (isVoicePanelVisible) {
                        voicePanelStatusText.text = "● $progressMsg"
                    }
                }
            }

            uiHandler.post {
                isTranscribing = false
                updateVoicePanelControls()
                if (recRes.isSuccess) {
                    val text = recRes.getOrNull().orEmpty()
                    if (text.isNotEmpty() && !isSensitiveLocked) {
                        currentInputConnection?.commitText(text, 1)
                        lastCommittedWord = text.takeLast(minOf(4, text.length))
                        flashStatus("离线语音直写完成（${text.length}字）", "#4ADE80")
                        if (isVoicePanelVisible) {
                            voicePanelStatusText.text = "✓ 已上屏（${text.length}字），可直接继续点下面说下一句"
                            voicePanelStatusText.setTextColor(Color.parseColor("#4ADE80"))
                        }
                        refreshPredictionsAsync(lastCommittedWord)
                    } else {
                        flashStatus("未识别出文字", "#9CA3AF")
                        if (isVoicePanelVisible) {
                            voicePanelStatusText.text = "未识别出文字，请再试一次"
                            voicePanelStatusText.setTextColor(Color.parseColor("#9CA3AF"))
                        }
                    }
                } else {
                    val err = recRes.exceptionOrNull()?.message ?: "识别失败"
                    flashStatus(err, "#F87171")
                    if (isVoicePanelVisible) {
                        voicePanelStatusText.text = err
                        voicePanelStatusText.setTextColor(Color.parseColor("#F87171"))
                    }
                }
                uiHandler.removeCallbacks(idleReleaseRunnable)
                uiHandler.postDelayed(idleReleaseRunnable, 180_000L)
            }
        }
    }

    // ==================== 零闪烁拼音与 40+ 联想渲染 ====================

    private fun updatePinyinCandidatesAsync() {
        val py = composingPinyin.toString()
        if (py.isEmpty()) {
            activePinyinCandidates = emptyList()
            refreshStatusBar()
            refreshPredictionsAsync(lastCommittedWord)
            return
        }
        // 拼音缓冲原位显示在状态栏，不改变任何视图高度 -> 彻底零闪烁
        uiHandler.removeCallbacks(statusRestoreRunnable)
        statusView.text = "拼音: $py"
        statusView.setTextColor(Color.parseColor("#93C5FD"))
        currentInputConnection?.setComposingText(py, 1)

        pinyinExecutor.execute {
            val list = pinyinEngine.query(py, CANDIDATE_POOL_SIZE)
            val err = pinyinEngine.lastError
            uiHandler.post {
                if (composingPinyin.toString() != py) return@post
                activePinyinCandidates = list
                if (list.isEmpty() && !err.isNullOrEmpty()) {
                    flashStatus("词库异常: $err", "#F87171")
                }
                renderPinyinCandidatesInPlace(list)
            }
        }
    }

    private fun renderPinyinCandidatesInPlace(list: List<PinyinCandidate>) {
        showingPinyinMode = true
        idleHintView.visibility = View.GONE
        candidateScroll.scrollTo(0, 0)

        if (list.isEmpty()) {
            val raw = composingPinyin.toString()
            for (i in 0 until CANDIDATE_POOL_SIZE) {
                val chip = candidatePool[i]
                if (i == 0 && raw.isNotEmpty()) {
                    chip.text = raw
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
        if (isSensitiveLocked || composingPinyin.isNotEmpty()) {
            if (isSensitiveLocked) showIdleCandidateHint()
            return
        }
        val before = currentInputConnection?.getTextBeforeCursor(10, 0)?.toString().orEmpty()
        if (before.isEmpty() && anchorWord.isNullOrEmpty()) {
            showIdleCandidateHint()
            return
        }

        predictExecutor.execute {
            val preds = predictEngine.predict(before, anchorWord, 45)
            uiHandler.post {
                if (isSensitiveLocked || composingPinyin.isNotEmpty()) return@post
                if (preds.isEmpty()) {
                    showIdleCandidateHint()
                } else {
                    renderPredictionsInPlace(preds)
                }
            }
        }
    }

    private fun renderPredictionsInPlace(preds: List<String>) {
        showingPinyinMode = false
        activePredictionWords = preds
        idleHintView.visibility = View.GONE
        candidateScroll.scrollTo(0, 0)

        val count = minOf(preds.size, CANDIDATE_POOL_SIZE)
        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val chip = candidatePool[i]
            if (i < count) {
                chip.text = preds[i]
                styleCandidateChip(chip, highlight = false)
                if (chip.visibility != View.VISIBLE) chip.visibility = View.VISIBLE
            } else if (chip.visibility != View.GONE) {
                chip.visibility = View.GONE
            }
        }
    }

    private fun showIdleCandidateHint() {
        if (!::idleHintView.isInitialized) return
        showingPinyinMode = false
        activePinyinCandidates = emptyList()
        activePredictionWords = emptyList()
        for (i in 0 until CANDIDATE_POOL_SIZE) {
            val chip = candidatePool[i]
            if (chip.visibility != View.GONE) chip.visibility = View.GONE
        }
        idleHintView.text = when {
            isPasswordLocked -> "安全密码模式 · 零记录直输"
            isSensitiveLocked -> "隐私熔断($sensitiveReason) · 零记录可打中文"
            isChineseMode -> "离线中文 · 无自动纠错 · 支持全拼与简拼"
            shiftState == ShiftState.CAPS_LOCK -> "英文大写固定（点 ⇪锁定 解锁）· 无自动纠错"
            else -> "英文小写固定（双击/长按 ⇧ 锁定大写）· 无自动纠错"
        }
        idleHintView.visibility = View.VISIBLE
    }

    private fun styleCandidateChip(chip: TextView, highlight: Boolean) {
        val desiredTag = if (highlight) 1 else 0
        if (chip.tag == desiredTag) return
        chip.tag = desiredTag
        chip.setTextColor(Color.parseColor(if (highlight) "#FFFFFF" else "#E5E7EB"))
        chip.background = keyBg(if (highlight) "#1D4ED8" else "#232A38", "#3B82F6", 8)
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
        if (::statusView.isInitialized) {
            refreshStatusBar()
        }
    }

    // ==================== 按键处理（大小写固定 + 严格无自动纠错） ====================

    private fun handleShiftOrAbcClick() {
        if (isSymbolMode) {
            isSymbolMode = false
            updateKeyboardVisuals()
            refreshStatusBar()
            return
        }

        val now = SystemClock.uptimeMillis()
        if (isChineseMode) {
            // 中文模式下点 Shift 切到英文单次大写，双击/长按直接锁定大写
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
        if (composingPinyin.isEmpty()) showIdleCandidateHint()
    }

    private fun lockCapsDirectly() {
        resetComposing(commitRaw = true)
        isChineseMode = false
        shiftState = if (shiftState == ShiftState.CAPS_LOCK) ShiftState.LOWER else ShiftState.CAPS_LOCK
        updateKeyboardVisuals()
        refreshStatusBar()
        if (composingPinyin.isEmpty()) showIdleCandidateHint()
    }

    private fun handleGridCharPress(row: Int, col: Int) {
        val ic = currentInputConnection ?: return
        val sourceRows = if (isSymbolMode) symbolRows else letterRows
        val key = sourceRows[row][col]

        if (!isSymbolMode && isChineseMode && !isPasswordLocked && key.length == 1 && key[0] in 'a'..'z') {
            if (composingPinyin.length < 32) {
                composingPinyin.append(key)
                updatePinyinCandidatesAsync()
            }
            return
        }

        // 英文/符号/密码框：严格原样输出，绝不做自动纠错或自动改大小写
        val out = if (!isSymbolMode && shiftState != ShiftState.LOWER && key.length == 1) {
            key.uppercase()
        } else {
            key
        }
        ic.commitText(out, 1)

        // 仅 SHIFT_ONCE 会打完一字回小写；CAPS_LOCK（大写固定）和 LOWER（小写固定）均保持不变
        if (!isSymbolMode && shiftState == ShiftState.SHIFT_ONCE) {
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
        val ic = currentInputConnection ?: return
        if (composingPinyin.isNotEmpty()) {
            resetComposing(commitRaw = true)
            showIdleCandidateHint()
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
        if (composingPinyin.isNotEmpty()) {
            statusView.text = "拼音: $composingPinyin"
            statusView.setTextColor(Color.parseColor("#93C5FD"))
            return
        }
        when {
            isPasswordLocked -> {
                statusView.text = "● 安全熔断(密码框) 零记录"
                statusView.setTextColor(Color.parseColor("#F87171"))
            }
            isSensitiveLocked -> {
                val lang = if (isChineseMode) "中" else "EN"
                statusView.text = "● 安全熔断($sensitiveReason/$lang)"
                statusView.setTextColor(Color.parseColor("#FB923C"))
            }
            isChineseMode -> {
                statusView.text = "● 离线中文 · 零联网"
                statusView.setTextColor(Color.parseColor("#4ADE80"))
            }
            shiftState == ShiftState.CAPS_LOCK -> {
                statusView.text = "● 离线英文(大写固定)"
                statusView.setTextColor(Color.parseColor("#38BDF8"))
            }
            else -> {
                statusView.text = "● 离线英文(小写固定)"
                statusView.setTextColor(Color.parseColor("#4ADE80"))
            }
        }
        updateVoicePanelControls()
    }

    private fun flashStatus(msg: String, colorHex: String) {
        uiHandler.removeCallbacks(statusRestoreRunnable)
        statusView.text = "● $msg"
        statusView.setTextColor(Color.parseColor(colorHex))
        uiHandler.postDelayed(statusRestoreRunnable, 1800L)
    }

    // ==================== UI 工厂方法 ====================

    private fun makeToolbarButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.WHITE)
            background = roundedBg(bgHex, 6)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(28)
            minimumHeight = dp(28)
            setPadding(dp(7), 0, dp(7), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(28)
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
            setTextColor(Color.parseColor("#F3F4F6"))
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
