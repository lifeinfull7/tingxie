package com.local.pureime.ime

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
import com.local.pureime.security.ClipboardShredder
import com.local.pureime.security.CryptoStore
import com.local.pureime.security.SensitiveDetector

class PureInputMethodService : InputMethodService() {

    private val uiHandler = Handler(Looper.getMainLooper())

    private lateinit var rootContainer: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var voiceBtn: Button
    private lateinit var privatePanelToggleBtn: Button
    private lateinit var shredBtn: Button
    private lateinit var privatePanelScroll: HorizontalScrollView
    private lateinit var privatePanelContainer: LinearLayout
    private lateinit var keyboardRowsContainer: LinearLayout

    private var isShiftOn = false
    private var isSymbolMode = false
    private var isPrivatePanelVisible = false
    private var isSensitiveLocked = false
    private var sensitiveReason = ""

    private var cachedPhrases: List<String> = emptyList()
    private var cachedBlacklist: Set<String> = SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES

    private val letterRows = listOf(
        listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
        listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
        listOf("SHIFT", "z", "x", "c", "v", "b", "n", "m", "DEL")
    )

    private val symbolRows = listOf(
        listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
        listOf("@", "#", "_", "-", "/", ":", ";", "(", ")"),
        listOf("ABC", ".", ",", "?", "!", "'", "\"", "+", "DEL")
    )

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
            setPadding(dp(4), dp(2), dp(4), dp(6))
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

        voiceBtn = makeToolbarButton("语音(待接)", "#2A2F3A") {
            if (isSensitiveLocked) {
                flashStatus("安全熔断中：已禁用语音", "#F87171")
            } else {
                flashStatus("第2阶段接入离线语音引擎", "#60A5FA")
            }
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

        // 2. 私有直输面板（完全绕开系统剪贴板，走 commitText）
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

        // 3. 键盘主区域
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
        hideAndClearPrivatePanel()
        applySecurityState()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        hideAndClearPrivatePanel()
        uiHandler.removeCallbacksAndMessages(null)
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        cachedPhrases = emptyList()
        super.onDestroy()
    }

    private fun applySecurityState() {
        if (!::statusView.isInitialized) return
        if (isSensitiveLocked) {
            statusView.text = "● 安全熔断($sensitiveReason) 零记录"
            statusView.setTextColor(Color.parseColor("#F87171"))
            voiceBtn.text = "禁语音"
            voiceBtn.alpha = 0.45f
        } else {
            statusView.text = "● 离线就绪"
            statusView.setTextColor(Color.parseColor("#4ADE80"))
            voiceBtn.text = "语音(待接)"
            voiceBtn.alpha = 1.0f
        }
    }

    private fun flashStatus(msg: String, colorHex: String) {
        uiHandler.removeCallbacksAndMessages(null)
        statusView.text = "● $msg"
        statusView.setTextColor(Color.parseColor(colorHex))
        uiHandler.postDelayed({ applySecurityState() }, 1600L)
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
                text = "暂无私有短语，请打开“净音输入法”主界面添加（直写上屏，不走剪贴板）"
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

    private fun renderKeyboard() {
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
                    !isSymbolMode && isShiftOn && key.length == 1 -> key.uppercase()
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
        bottomRow.addView(makeKeyButton(if (isSymbolMode) "ABC" else "123", "#2B313B", 1.6f) {
            isSymbolMode = !isSymbolMode
            renderKeyboard()
        })
        bottomRow.addView(makeKeyButton(",", "#20242C", 1f) {
            currentInputConnection?.commitText(",", 1)
        })
        bottomRow.addView(makeKeyButton("空格", "#20242C", 4.2f) {
            currentInputConnection?.commitText(" ", 1)
        })
        bottomRow.addView(makeKeyButton(".", "#20242C", 1f) {
            currentInputConnection?.commitText(".", 1)
        })
        bottomRow.addView(makeKeyButton("回车", "#1D4ED8", 1.8f) {
            handleEnterKey()
        })
        keyboardRowsContainer.addView(bottomRow)
    }

    private fun handleKeyPress(key: String) {
        val ic = currentInputConnection ?: return
        when (key) {
            "SHIFT" -> {
                isShiftOn = !isShiftOn
                renderKeyboard()
            }
            "ABC" -> {
                isSymbolMode = false
                renderKeyboard()
            }
            "DEL" -> {
                val selected = ic.getSelectedText(0)
                if (!selected.isNullOrEmpty()) {
                    ic.commitText("", 1)
                } else {
                    ic.deleteSurroundingText(1, 0)
                }
            }
            else -> {
                val out = if (!isSymbolMode && isShiftOn && key.length == 1) key.uppercase() else key
                ic.commitText(out, 1)
                if (isShiftOn) {
                    isShiftOn = false
                    renderKeyboard()
                }
            }
        }
    }

    private fun handleEnterKey() {
        val ic = currentInputConnection ?: return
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
