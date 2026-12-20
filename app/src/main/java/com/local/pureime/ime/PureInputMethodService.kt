package com.local.pureime.ime

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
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
    private val bgExecutor = Executors.newSingleThreadExecutor()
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
    private var isShiftOn = false
    private var isSymbolMode = false
    private var isPrivatePanelVisible = false
    private var isSensitiveLocked = false
    private var sensitiveReason = ""
    private var isTranscribing = false

    private val composingPinyin = StringBuilder()
    private var currentPinyinCandidates: List<PinyinCandidate> = emptyList()
    private var lastCommittedWord: String? = null

    private var cachedPhrases: List<String> = emptyList()
    private var cachedBlacklist: Set<String> = SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES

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
        // 后台预热轻量 SQLite 词库与联想库（不加载 230MB 语音模型，保证秒弹键盘）
        bgExecutor.execute {
            pinyinEngine.ensureOpen()
            predictEngine.ensureOpen()
        }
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
            text = "● 离线就绪"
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

        // 3. 横滑候选词 / 30+ 下文联想栏
        candidateContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(4))
        }
        candidateScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(38)
            )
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
        return rootContainer
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        cachedBlacklist = CryptoStore.loadBlacklist(this)
        val result = SensitiveDetector.evaluate(info, cachedBlacklist)
        isSensitiveLocked = result.isSensitive
        sensitiveReason = result.reason

        resetComposing(commitRaw = false)
        lastCommittedWord = null
        hideAndClearPrivatePanel()

        if (isSensitiveLocked) {
            voiceRecorder.cancelAndWipe()
            isChineseMode = false
            clearCandidatesUi()
        } else {
            if (!isChineseMode && !isSymbolMode) {
                isChineseMode = true
            }
            bgExecutor.execute {
                pinyinEngine.reloadUserFreq()
                predictEngine.reloadUserData()
            }
            refreshPredictionsAsync(null)
        }
        renderKeyboard()
        applySecurityState()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        voiceRecorder.cancelAndWipe()
        resetComposing(commitRaw = false)
        hideAndClearPrivatePanel()
        clearCandidatesUi()
        uiHandler.removeCallbacks(idleReleaseRunnable)
        uiHandler.postDelayed(idleReleaseRunnable, 180_000L)
    }

    override fun onDestroy() {
        voiceRecorder.cancelAndWipe()
        uiHandler.removeCallbacksAndMessages(null)
        bgExecutor.execute {
            pinyinEngine.close()
            predictEngine.close()
        }
        voiceExecutor.execute {
            asrEngine.release()
        }
        bgExecutor.shutdown()
        voiceExecutor.shutdown()
        cachedPhrases = emptyList()
        super.onDestroy()
    }

    // ==================== 离线 SenseVoice 语音控制 ====================

    private fun handleVoiceButtonTap() {
        if (isSensitiveLocked) {
            flashStatus("安全熔断中：已禁用语音", "#F87171")
            return
        }
        if (isTranscribing) return

        // 正在录音 -> 立即停止并识别
        if (voiceRecorder.isActive()) {
            finishVoiceAndTranscribe()
            return
        }

        // 检查录音权限（InputMethodService 不能直接弹权限窗，自动跳到主界面授权）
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

        // 先提交未上屏的拼音缓冲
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
            // 边录边在后台把 SenseVoice 引擎预热起来，松手零等待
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

    // ==================== 拼音输入与 30+ 下文联想 ====================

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

        bgExecutor.execute {
            val list = pinyinEngine.query(py, 40)
            uiHandler.post {
                if (composingPinyin.toString() != py) return@post
                currentPinyinCandidates = list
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

        // 非敏感模式下本地 AES 加密学习词频与上下文搭配
        if (!isSensitiveLocked) {
            bgExecutor.execute {
                CryptoStore.recordUserWord(applicationContext, cand.text)
                if (!prevWord.isNullOrEmpty()) {
                    CryptoStore.recordUserBigram(applicationContext, prevWord, cand.text)
                }
                pinyinEngine.reloadUserFreq()
                predictEngine.reloadUserData()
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
            clearCandidatesUi()
            return
        }

        bgExecutor.execute {
            val preds = predictEngine.predict(before, anchorWord, 38)
            uiHandler.post {
                if (isSensitiveLocked || composingPinyin.isNotEmpty()) return@post
                renderPredictions(preds)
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
                    bgExecutor.execute {
                        CryptoStore.recordUserWord(applicationContext, word)
                        if (!prev.isNullOrEmpty()) {
                            CryptoStore.recordUserBigram(applicationContext, prev, word)
                        }
                        predictEngine.reloadUserData()
                    }
                }
                lastCommittedWord = word
                refreshPredictionsAsync(word)
            }
            candidateContainer.addView(chip)
        }
    }

    private fun clearCandidatesUi() {
        currentPinyinCandidates = emptyList()
        if (::composingBar.isInitialized) {
            composingBar.visibility = View.GONE
        }
        if (::candidateContainer.isInitialized) {
            candidateContainer.removeAllViews()
        }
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
        if (isSensitiveLocked) {
            statusView.text = "● 安全熔断($sensitiveReason) 零记录"
            statusView.setTextColor(Color.parseColor("#F87171"))
        } else {
            val modeText = if (isChineseMode) "离线中文" else "离线英文"
            statusView.text = "● $modeText · 零联网"
            statusView.setTextColor(Color.parseColor("#4ADE80"))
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
                background = roundedBg("#1F2937", 8)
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
                val bgColor = when (key) {
                    "SHIFT" -> if (isShiftOn) "#2563EB" else "#2B313B"
                    "DEL", "ABC" -> "#2B313B"
                    else -> "#20242C"
                }

                val btn = makeKeyButton(label, bgColor, weight) {
                    handleKeyPress(key)
                }
                rowLayout.addView(btn)
            }
            keyboardRowsContainer.addView(rowLayout)
        }

        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(2))
        }
        bottomRow.addView(makeKeyButton(if (isSymbolMode) "ABC" else "123", "#2B313B", 1.35f) {
            resetComposing(commitRaw = true)
            isSymbolMode = !isSymbolMode
            renderKeyboard()
        })
        bottomRow.addView(makeKeyButton(if (isChineseMode) "中" else "EN", if (isChineseMode) "#0F766E" else "#2B313B", 1.15f) {
            if (isSensitiveLocked) {
                flashStatus("敏感框锁定纯字符模式", "#F87171")
                return@makeKeyButton
            }
            resetComposing(commitRaw = true)
            isChineseMode = !isChineseMode
            isSymbolMode = false
            renderKeyboard()
            applySecurityState()
        })
        val comma = if (isChineseMode && !isSymbolMode) "，" else ","
        bottomRow.addView(makeKeyButton(comma, "#20242C", 0.9f) {
            commitFirstOrRaw()
            currentInputConnection?.commitText(comma, 1)
            lastCommittedWord = null
            clearCandidatesUi()
        })
        bottomRow.addView(makeKeyButton("空格", "#20242C", 3.4f) {
            handleSpaceKey()
        })
        val period = if (isChineseMode && !isSymbolMode) "。" else "."
        bottomRow.addView(makeKeyButton(period, "#20242C", 0.9f) {
            commitFirstOrRaw()
            currentInputConnection?.commitText(period, 1)
            lastCommittedWord = null
            clearCandidatesUi()
        })
        bottomRow.addView(makeKeyButton("回车", "#1D4ED8", 1.6f) {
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
            }
            "ABC" -> {
                isSymbolMode = false
                renderKeyboard()
            }
            "DEL" -> {
                if (composingPinyin.isNotEmpty()) {
                    composingPinyin.deleteCharAt(composingPinyin.length - 1)
                    if (composingPinyin.isEmpty()) {
                        ic.setComposingText("", 1)
                        ic.finishComposingText()
                        composingBar.visibility = View.GONE
                        currentPinyinCandidates = emptyList()
                        refreshPredictionsAsync(null)
                    } else {
                        updatePinyinCandidatesAsync()
                    }
                } else {
                    val selected = ic.getSelectedText(0)
                    if (!selected.isNullOrEmpty()) {
                        ic.commitText("", 1)
                    } else {
                        ic.deleteSurroundingText(1, 0)
                    }
                    lastCommittedWord = null
                    refreshPredictionsAsync(null)
                }
            }
            else -> {
                if (!isSymbolMode && isChineseMode && !isSensitiveLocked && key.length == 1 && key[0] in 'a'..'z') {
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
            // 正在打拼音时按回车直接把原始英文串上屏（符合主流中文输入法习惯）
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
            background = roundedBg(if (highlight) "#1D4ED8" else "#202632", 8)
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

    private fun makeKeyButton(label: String, bgHex: String, weight: Float, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = if (label.length == 1) 17f else 13f
            setTextColor(Color.parseColor("#F3F4F6"))
            background = roundedBg(bgHex, 6)
            minWidth = 0
            minimumWidth = 0
            minHeight = dp(44)
            minimumHeight = dp(44)
            setPadding(0, 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), weight).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            setOnClickListener { onClick() }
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
