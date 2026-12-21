package com.local.pureime.ime

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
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

    private val uiHandler = Handler(Looper.getMainLooper())
    // 拼音查询与下文联想使用独立线程池，防止 predict.db 解压阻塞打字出字
    private val pinyinExecutor = Executors.newSingleThreadExecutor()
    private val predictExecutor = Executors.newSingleThreadExecutor()
    private val voiceExecutor = Executors.newSingleThreadExecutor()

    private lateinit var pinyinEngine: PinyinEngine
    private lateinit var predictEngine: PredictEngine
    private lateinit var asrEngine: SherpaSenseVoiceEngine
    private val voiceRecorder = VoiceRecorder()

    private lateinit var rootContainer: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var voiceBtn: Button
    private lateinit var privatePanelToggleBtn: Button
    private lateinit var shredBtn: Button

    private lateinit var composingBar: TextView
    private lateinit var candidateScroll: HorizontalScrollView
    private lateinit var candidateContainer: LinearLayout

    private lateinit var privatePanelScroll: HorizontalScrollView
    private lateinit var privatePanelContainer: LinearLayout
    private lateinit var keyboardRowsContainer: LinearLayout

    private var isChineseMode = true
    private var wasForcedAsciiByPassword = false
    private var isShiftOn = false
    private var isSymbolMode = false
    private var isPrivatePanelVisible = false
    private var isSensitiveLocked = false
    private var isPasswordLocked = false
    private var sensitiveReason = ""
    private var isTranscribing = false

    private val composingPinyin = StringBuilder()
    private var currentPinyinCandidates: List<PinyinCandidate> = emptyList()
    private var lastCommittedWord: String? = null

    private var cachedPhrases: List<String> = emptyList()
    private var cachedBlacklist: Set<String> = SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES

    // 退格键长按加速连删状态
    private var isDeleteHeld = false
    private var deleteRepeatCount = 0
    private val deleteRepeatRunnable = object : Runnable {
        override fun run() {
            if (!isDeleteHeld) return
            deleteRepeatCount++
            performDeleteTick(repeatCount = deleteRepeatCount, refreshPredictAfter = false)
            // 越按越快：前 10 次每 68ms 删 1 字，之后每 32ms 连续疾速删字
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
        // 独立后台线程分别预热拼音库与联想库，打字不被阻塞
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

        // 1. 顶部安全状态与功能栏
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }

        statusView = TextView(this).apply {
            text = "● 离线中文 · 零联网"
            textSize = 12f
            setTextColor(Color.parseColor("#4ADE80"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        privatePanelToggleBtn = makeToolbarButton("私密直输", "#263042") {
            isPrivatePanelVisible = !isPrivatePanelVisible
            if (isPrivatePanelVisible) {
                cachedPhrases = CryptoStore.loadPhrases(this)
                renderPrivatePanel()
                privatePanelScroll.visibility = View.VISIBLE
            } else {
                hideAndClearPrivatePanel()
            }
        }

        voiceBtn = makeToolbarButton("语音", "#1E40AF") {
            handleVoiceButtonTap()
        }

        shredBtn = makeToolbarButton("粉碎剪贴板", "#5C1E24") {
            val ok = ClipboardShredder.shred(this)
            if (ok) {
                flashStatus("剪贴板已覆写清空", "#FBBF24")
            } else {
                flashStatus("剪贴板清空失败", "#F87171")
            }
        }

        toolbar.addView(statusView)
        toolbar.addView(privatePanelToggleBtn)
        toolbar.addView(voiceBtn)
        toolbar.addView(shredBtn)
        rootContainer.addView(toolbar)

        // 2. 拼音组合提示条
        composingBar = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(dp(8), dp(1), dp(8), dp(2))
            visibility = View.GONE
        }
        rootContainer.addView(composingBar)

        // 3. 横滑中文候选词 / 40+ 下文联想栏
        candidateContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        candidateScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(Color.parseColor("#181C24"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { bottomMargin = dp(3) }
            addView(candidateContainer)
        }
        rootContainer.addView(candidateScroll)

        // 4. 私有直输面板（完全绕开系统剪贴板，走 commitText）
        privatePanelContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(6))
        }
        privatePanelScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(privatePanelContainer)
        }
        rootContainer.addView(privatePanelScroll)

        // 5. 键盘主区域
        keyboardRowsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        rootContainer.addView(keyboardRowsContainer)

        renderKeyboard()
        applySecurityState()
        showIdleCandidateHint()
        return rootContainer
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        stopDeleteRepeat()
        cachedBlacklist = CryptoStore.loadBlacklist(this)
        val result = SensitiveDetector.evaluate(info, cachedBlacklist)
        isSensitiveLocked = result.isSensitive
        isPasswordLocked = result.isPassword
        sensitiveReason = result.reason

        resetComposing(commitRaw = false)
        lastCommittedWord = null
        hideAndClearPrivatePanel()

        if (isPasswordLocked) {
            // 仅密码框强制直出字符，避免中文上屏影响输密码
            voiceRecorder.cancelAndWipe()
            if (isChineseMode) wasForcedAsciiByPassword = true
            isChineseMode = false
            clearCandidatesUi()
        } else {
            if (wasForcedAsciiByPassword) {
                isChineseMode = true
                wasForcedAsciiByPassword = false
            }
            if (isSensitiveLocked) {
                // 敏感应用或无痕框：保持离线中文打字可用，但彻底关闭语音、学习记录与联想
                voiceRecorder.cancelAndWipe()
                clearCandidatesUi()
            } else {
                pinyinExecutor.execute { pinyinEngine.reloadUserFreq() }
                predictExecutor.execute { predictEngine.reloadUserData() }
                refreshPredictionsAsync(null)
            }
        }
        renderKeyboard()
        applySecurityState()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        stopDeleteRepeat()
        voiceRecorder.cancelAndWipe()
        resetComposing(commitRaw = false)
        hideAndClearPrivatePanel()
        clearCandidatesUi()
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

    // ==================== 退格键长按加速连删 ====================

    private fun stopDeleteRepeat() {
        isDeleteHeld = false
        deleteRepeatCount = 0
        uiHandler.removeCallbacks(deleteRepeatRunnable)
    }

    private fun performDeleteTick(repeatCount: Int, refreshPredictAfter: Boolean) {
        val ic = currentInputConnection ?: return
        if (composingPinyin.isNotEmpty()) {
            // 连续长按超过 10 次直接整段清掉拼音缓冲，体验更跟手
            if (repeatCount >= 10) {
                composingPinyin.clear()
            } else {
                composingPinyin.deleteCharAt(composingPinyin.length - 1)
            }
            if (composingPinyin.isEmpty()) {
                ic.setComposingText("", 1)
                ic.finishComposingText()
                composingBar.visibility = View.GONE
                currentPinyinCandidates = emptyList()
                if (refreshPredictAfter) {
                    refreshPredictionsAsync(null)
                } else {
                    clearCandidatesUi()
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
            // 连续长按超过 32 次进入 2 字/帧高速清除模式，长段文字一秒清空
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
                    // 按住超过 320ms 启动自动加速连删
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

    // ==================== 离线 SenseVoice 语音控制 ====================

    private fun handleVoiceButtonTap() {
        if (isSensitiveLocked) {
            flashStatus("安全熔断中：已禁用语音", "#F87171")
            return
        }
        if (isTranscribing) return

        if (voiceRecorder.isActive()) {
            finishVoiceAndTranscribe()
            return
        }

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
        updateVoiceButtonUi(listening = true, busy = false)
        statusView.text = "● 正在聆听...（说完停顿或再点识别）"
        statusView.setTextColor(Color.parseColor("#F87171"))

        val started = voiceRecorder.start(
            onProgress = { sec, speaking ->
                uiHandler.post {
                    if (voiceRecorder.isActive()) {
                        val icon = if (speaking) "● 说话中" else "● 聆听中"
                        statusView.text = String.format("%s %.1fs（点击结束）", icon, sec)
                        statusView.setTextColor(Color.parseColor(if (speaking) "#F87171" else "#FBBF24"))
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
                    updateVoiceButtonUi(listening = false, busy = false)
                    flashStatus(err, "#F87171")
                }
            }
        )

        if (started && !asrEngine.isLoaded()) {
            voiceExecutor.execute {
                asrEngine.ensureLoaded { msg ->
                    uiHandler.post {
                        if (!voiceRecorder.isActive() && isTranscribing) {
                            statusView.text = "● $msg"
                            statusView.setTextColor(Color.parseColor("#60A5FA"))
                        }
                    }
                }
            }
        }
    }

    private fun finishVoiceAndTranscribe() {
        if (isTranscribing) return
        isTranscribing = true
        updateVoiceButtonUi(listening = false, busy = true)
        statusView.text = "● 离线识别中..."
        statusView.setTextColor(Color.parseColor("#60A5FA"))

        voiceExecutor.execute {
            val samples = voiceRecorder.stopAndTakeSamples()
            if (samples.isEmpty()) {
                uiHandler.post {
                    isTranscribing = false
                    updateVoiceButtonUi(listening = false, busy = false)
                    flashStatus("未检测到有效人声", "#9CA3AF")
                }
                return@execute
            }

            val loadRes = asrEngine.ensureLoaded { msg ->
                uiHandler.post {
                    statusView.text = "● $msg"
                    statusView.setTextColor(Color.parseColor("#60A5FA"))
                }
            }
            if (loadRes.isFailure) {
                samples.fill(0f)
                val msg = loadRes.exceptionOrNull()?.message ?: "模型加载失败"
                uiHandler.post {
                    isTranscribing = false
                    updateVoiceButtonUi(listening = false, busy = false)
                    flashStatus(msg, "#F87171")
                }
                return@execute
            }

            val recRes = asrEngine.transcribe(samples)
            uiHandler.post {
                isTranscribing = false
                updateVoiceButtonUi(listening = false, busy = false)
                if (recRes.isSuccess) {
                    val text = recRes.getOrNull().orEmpty()
                    if (text.isNotEmpty() && !isSensitiveLocked) {
                        currentInputConnection?.commitText(text, 1)
                        lastCommittedWord = text.takeLast(minOf(4, text.length))
                        flashStatus("离线语音直写完成", "#4ADE80")
                        refreshPredictionsAsync(lastCommittedWord)
                    } else {
                        flashStatus("未识别出文字", "#9CA3AF")
                    }
                } else {
                    flashStatus(recRes.exceptionOrNull()?.message ?: "识别失败", "#F87171")
                }
                uiHandler.removeCallbacks(idleReleaseRunnable)
                uiHandler.postDelayed(idleReleaseRunnable, 180_000L)
            }
        }
    }

    private fun updateVoiceButtonUi(listening: Boolean, busy: Boolean) {
        if (!::voiceBtn.isInitialized) return
        when {
            isSensitiveLocked -> {
                voiceBtn.text = "禁语音"
                voiceBtn.background = roundedBg("#2A2F3A", 6)
                voiceBtn.alpha = 0.45f
            }
            listening -> {
                voiceBtn.text = "停止识别"
                voiceBtn.background = roundedBg("#DC2626", 6)
                voiceBtn.alpha = 1.0f
            }
            busy -> {
                voiceBtn.text = "识别中"
                voiceBtn.background = roundedBg("#2563EB", 6)
                voiceBtn.alpha = 0.85f
            }
            else -> {
                voiceBtn.text = "语音"
                voiceBtn.background = roundedBg("#1E40AF", 6)
                voiceBtn.alpha = 1.0f
            }
        }
    }

    // ==================== 离线中文拼音与 40+ 下文联想 ====================

    private fun updatePinyinCandidatesAsync() {
        val py = composingPinyin.toString()
        if (py.isEmpty()) {
            composingBar.visibility = View.GONE
            currentPinyinCandidates = emptyList()
            refreshPredictionsAsync(lastCommittedWord)
            return
        }
        composingBar.text = py
        composingBar.visibility = View.VISIBLE
        currentInputConnection?.setComposingText(py, 1)

        pinyinExecutor.execute {
            val list = pinyinEngine.query(py, 60)
            val err = pinyinEngine.lastError
            uiHandler.post {
                if (composingPinyin.toString() != py) return@post
                currentPinyinCandidates = list
                if (list.isEmpty() && !err.isNullOrEmpty()) {
                    flashStatus("拼音词库加载异常: $err", "#F87171")
                }
                renderPinyinCandidates(list)
            }
        }
    }

    private fun renderPinyinCandidates(list: List<PinyinCandidate>) {
        candidateContainer.removeAllViews()
        candidateScroll.scrollTo(0, 0)
        if (list.isEmpty()) {
            val rawChip = makeCandidateChip(composingPinyin.toString(), true) {
                resetComposing(commitRaw = true)
            }
            candidateContainer.addView(rawChip)
            return
        }
        list.forEachIndexed { idx, cand ->
            val chip = makeCandidateChip(cand.text, idx == 0) {
                commitPinyinCandidate(cand)
            }
            candidateContainer.addView(chip)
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
            composingBar.visibility = View.GONE
            currentPinyinCandidates = emptyList()
            refreshPredictionsAsync(cand.text)
        }
    }

    private fun refreshPredictionsAsync(anchorWord: String?) {
        if (isSensitiveLocked || composingPinyin.isNotEmpty()) {
            if (isSensitiveLocked) clearCandidatesUi()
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
                    renderPredictions(preds)
                }
            }
        }
    }

    private fun renderPredictions(preds: List<String>) {
        candidateContainer.removeAllViews()
        candidateScroll.scrollTo(0, 0)
        if (preds.isEmpty()) return

        for (word in preds) {
            val chip = makeCandidateChip(word, false) {
                val ic = currentInputConnection ?: return@makeCandidateChip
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
            candidateContainer.addView(chip)
        }
    }

    private fun showIdleCandidateHint() {
        if (!::candidateContainer.isInitialized) return
        candidateContainer.removeAllViews()
        val hintText = when {
            isPasswordLocked -> "安全密码模式 · 零记录直输"
            isSensitiveLocked -> "隐私熔断($sensitiveReason) · 零记录可打中文"
            isChineseMode -> "离线中文就绪 · 支持全拼与简拼（如 zml / zh / zd）"
            else -> "英文模式 · 点左下“EN”切回中文"
        }
        candidateContainer.addView(TextView(this).apply {
            text = hintText
            textSize = 12f
            setTextColor(Color.parseColor("#6B7280"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
        })
    }

    private fun clearCandidatesUi() {
        currentPinyinCandidates = emptyList()
        if (::composingBar.isInitialized) {
            composingBar.visibility = View.GONE
        }
        showIdleCandidateHint()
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
        currentPinyinCandidates = emptyList()
        if (::composingBar.isInitialized) {
            composingBar.visibility = View.GONE
        }
    }

    // ==================== 安全状态与私有直输面板 ====================

    private fun applySecurityState() {
        if (!::statusView.isInitialized) return
        when {
            isPasswordLocked -> {
                statusView.text = "● 安全熔断(密码框) 零记录"
                statusView.setTextColor(Color.parseColor("#F87171"))
            }
            isSensitiveLocked -> {
                val lang = if (isChineseMode) "中" else "EN"
                statusView.text = "● 安全熔断($sensitiveReason/$lang) 零记录"
                statusView.setTextColor(Color.parseColor("#FB923C"))
            }
            else -> {
                val modeText = if (isChineseMode) "离线中文" else "离线英文"
                statusView.text = "● $modeText · 零联网"
                statusView.setTextColor(Color.parseColor("#4ADE80"))
            }
        }
        updateVoiceButtonUi(listening = voiceRecorder.isActive(), busy = isTranscribing)
    }

    private fun flashStatus(msg: String, colorHex: String) {
        statusView.text = "● $msg"
        statusView.setTextColor(Color.parseColor(colorHex))
        uiHandler.postDelayed({
            if (!voiceRecorder.isActive() && !isTranscribing) {
                applySecurityState()
            }
        }, 1800L)
    }

    private fun hideAndClearPrivatePanel() {
        isPrivatePanelVisible = false
        cachedPhrases = emptyList()
        if (::privatePanelContainer.isInitialized) {
            privatePanelContainer.removeAllViews()
        }
        if (::privatePanelScroll.isInitialized) {
            privatePanelScroll.visibility = View.GONE
        }
    }

    private fun renderPrivatePanel() {
        privatePanelContainer.removeAllViews()
        if (cachedPhrases.isEmpty()) {
            val emptyHint = TextView(this).apply {
                text = "暂无私有短语，请在主界面添加（直写上屏，不走剪贴板）"
                textSize = 12f
                setTextColor(Color.parseColor("#9CA3AF"))
                setPadding(dp(6), dp(6), dp(6), dp(6))
            }
            privatePanelContainer.addView(emptyHint)
            return
        }

        for (phrase in cachedPhrases) {
            val preview = if (phrase.length > 14) phrase.take(14) + "…" else phrase
            val chip = Button(this).apply {
                text = preview
                isAllCaps = false
                textSize = 13f
                setTextColor(Color.parseColor("#E5E7EB"))
                background = keyBg("#1F2937", "#374151", 8)
                minWidth = 0
                minimumWidth = 0
                minHeight = dp(34)
                minimumHeight = dp(34)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(34)
                ).apply { setMargins(dp(3), 0, dp(3), 0) }
                setOnClickListener {
                    currentInputConnection?.commitText(phrase, 1)
                    flashStatus("已直写上屏(未走剪贴板)", "#34D399")
                }
            }
            privatePanelContainer.addView(chip)
        }
    }

    // ==================== 键盘渲染与按键处理 ====================

    private fun renderKeyboard() {
        if (!::keyboardRowsContainer.isInitialized) return
        keyboardRowsContainer.removeAllViews()
        val rows = if (isSymbolMode) symbolRows else letterRows

        rows.forEachIndexed { rowIndex, keys ->
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                val horizontalPad = if (!isSymbolMode && rowIndex == 1) dp(14) else 0
                setPadding(horizontalPad, dp(2), horizontalPad, dp(2))
            }

            for (key in keys) {
                val weight = when (key) {
                    "SHIFT", "DEL", "ABC" -> 1.45f
                    else -> 1f
                }
                val label = when {
                    key == "SHIFT" -> if (isShiftOn) "⇧*" else "⇧"
                    key == "DEL" -> "⌫"
                    !isSymbolMode && !isChineseMode && isShiftOn && key.length == 1 -> key.uppercase()
                    else -> key
                }
                val normalColor = when (key) {
                    "SHIFT" -> if (isShiftOn) "#2563EB" else "#2B313B"
                    "DEL", "ABC" -> "#2B313B"
                    else -> "#20242C"
                }
                val pressedColor = when (key) {
                    "DEL" -> "#991B1B"
                    else -> "#3B4252"
                }

                if (key == "DEL") {
                    val delBtn = makeKeyButton(label, normalColor, pressedColor, weight, null)
                    attachRepeatDeleteTouch(delBtn)
                    rowLayout.addView(delBtn)
                } else {
                    val btn = makeKeyButton(label, normalColor, pressedColor, weight) {
                        handleKeyPress(key)
                    }
                    rowLayout.addView(btn)
                }
            }
            keyboardRowsContainer.addView(rowLayout)
        }

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(2))
        }
        bottomRow.addView(makeKeyButton(if (isSymbolMode) "ABC" else "123", "#2B313B", "#4B5563", 1.35f) {
            resetComposing(commitRaw = true)
            isSymbolMode = !isSymbolMode
            renderKeyboard()
        })
        bottomRow.addView(makeKeyButton(
            if (isChineseMode) "中" else "EN",
            if (isChineseMode) "#0F766E" else "#2B313B",
            "#115E59",
            1.15f
        ) {
            if (isPasswordLocked) {
                flashStatus("密码框锁定直输字符", "#F87171")
                return@makeKeyButton
            }
            resetComposing(commitRaw = true)
            isChineseMode = !isChineseMode
            isSymbolMode = false
            renderKeyboard()
            applySecurityState()
            showIdleCandidateHint()
        })
        val comma = if (isChineseMode && !isSymbolMode) "，" else ","
        bottomRow.addView(makeKeyButton(comma, "#20242C", "#3B4252", 0.9f) {
            commitFirstOrRaw()
            currentInputConnection?.commitText(comma, 1)
            lastCommittedWord = null
            clearCandidatesUi()
        })
        bottomRow.addView(makeKeyButton("空格", "#20242C", "#3B4252", 3.4f) {
            handleSpaceKey()
        })
        val period = if (isChineseMode && !isSymbolMode) "。" else "."
        bottomRow.addView(makeKeyButton(period, "#20242C", "#3B4252", 0.9f) {
            commitFirstOrRaw()
            currentInputConnection?.commitText(period, 1)
            lastCommittedWord = null
            clearCandidatesUi()
        })
        bottomRow.addView(makeKeyButton("回车", "#1D4ED8", "#2563EB", 1.6f) {
            handleEnterKey()
        })
        keyboardRowsContainer.addView(bottomRow)
    }

    private fun commitFirstOrRaw() {
        if (composingPinyin.isEmpty()) return
        val first = currentPinyinCandidates.firstOrNull()
        if (first != null) {
            commitPinyinCandidate(first)
        } else {
            resetComposing(commitRaw = true)
        }
    }

    private fun handleSpaceKey() {
        val ic = currentInputConnection ?: return
        if (composingPinyin.isNotEmpty()) {
            val first = currentPinyinCandidates.firstOrNull()
            if (first != null) {
                commitPinyinCandidate(first)
            } else {
                resetComposing(commitRaw = true)
            }
            return
        }
        ic.commitText(" ", 1)
    }

    private fun handleKeyPress(key: String) {
        val ic = currentInputConnection ?: return
        when (key) {
            "SHIFT" -> {
                if (isChineseMode && !isSymbolMode) {
                    resetComposing(commitRaw = true)
                    isChineseMode = false
                    isShiftOn = true
                } else {
                    isShiftOn = !isShiftOn
                }
                renderKeyboard()
                applySecurityState()
                showIdleCandidateHint()
            }
            "ABC" -> {
                isSymbolMode = false
                renderKeyboard()
            }
            "DEL" -> {
                performDeleteTick(repeatCount = 0, refreshPredictAfter = true)
            }
            else -> {
                if (!isSymbolMode && isChineseMode && !isPasswordLocked && key.length == 1 && key[0] in 'a'..'z') {
                    if (composingPinyin.length < 32) {
                        composingPinyin.append(key)
                        updatePinyinCandidatesAsync()
                    }
                } else {
                    val out = if (!isSymbolMode && isShiftOn && key.length == 1) key.uppercase() else key
                    ic.commitText(out, 1)
                    if (isShiftOn) {
                        isShiftOn = false
                        renderKeyboard()
                    }
                }
            }
        }
    }

    private fun handleEnterKey() {
        val ic = currentInputConnection ?: return
        if (composingPinyin.isNotEmpty()) {
            resetComposing(commitRaw = true)
            clearCandidatesUi()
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

    // ==================== UI 工厂方法 ====================

    private fun makeCandidateChip(label: String, highlight: Boolean, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.parseColor(if (highlight) "#FFFFFF" else "#E5E7EB"))
            background = keyBg(if (highlight) "#1D4ED8" else "#232A38", "#3B82F6", 8)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(32)
            minimumHeight = dp(32)
            setPadding(dp(11), dp(2), dp(11), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply { setMargins(dp(3), 0, dp(3), 0) }
            setOnClickListener { onClick() }
        }
    }

    private fun makeToolbarButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 11f
            setTextColor(Color.WHITE)
            background = roundedBg(bgHex, 6)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(30)
            minimumHeight = dp(30)
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(30)
            ).apply { setMargins(dp(4), 0, 0, 0) }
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
            textSize = if (label.length == 1) 17f else 13f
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
