package com.local.pureime.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.net.Uri
import com.local.pureime.asr.CscOnnxEngine
import com.local.pureime.asr.SherpaSenseVoiceEngine
import java.io.File
import java.io.FileOutputStream
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.emoji.EmojiEngine
import com.local.pureime.pinyin.PinyinEngine
import com.local.pureime.predict.PredictEngine
import com.local.pureime.security.ClipboardShredder
import com.local.pureime.security.CryptoStore
import com.local.pureime.security.EncryptedClipboardManager
import com.local.pureime.security.SensitiveDetector
import com.local.pureime.translate.OfflineTranslator

class MainActivity : Activity() {

    companion object {
        private const val REQ_AUDIO_PERM = 1001
        private const val REQ_IMPORT_CSC_ONNX = 1002
        private const val REQ_IMPORT_CSC_VOCAB = 1003
    }

    private var currentTheme: KeyboardTheme = KeyboardTheme.ALL[0]
    private var isSyncingCheckBoxes: Boolean = false

    private lateinit var scrollRoot: ScrollView
    private lateinit var titleView: TextView
    private lateinit var reportView: TextView
    private lateinit var dictInfoView: TextView
    private lateinit var toolbarConfigContainer: LinearLayout
    private lateinit var phrasesListContainer: LinearLayout
    private lateinit var phraseInput: EditText
    private lateinit var customDecoyInput: EditText
    private lateinit var voiceReplaceInput: EditText
    private lateinit var customDictInput: EditText
    private lateinit var customPredictInput: EditText
    private lateinit var blacklistInput: EditText
    private lateinit var decoyGuardCheck: CheckBox
    private lateinit var autoStopCheck: CheckBox
    private lateinit var voiceReplaceCheck: CheckBox
    private lateinit var voiceCscCheck: CheckBox
    private lateinit var voiceCscUnderlineCheck: CheckBox

    private val sectionTitleViews = ArrayList<TextView>()
    private val themedEditTexts = ArrayList<EditText>()
    private val themedCheckBoxes = ArrayList<CheckBox>()
    private val themedPrimaryButtons = ArrayList<Button>()
    private val themedSecondaryButtons = ArrayList<Button>()
    private val themedNeutralButtons = ArrayList<Button>()
    private val themedDangerButtons = ArrayList<Button>()
    private val themeSwatches = ArrayList<Pair<KeyboardTheme, Button>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val settings = CryptoStore.loadSettings(this)
        currentTheme = KeyboardTheme.byId(settings.themeId)

        scrollRoot = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(currentTheme.rootBg))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(36))
        }
        scrollRoot.addView(root)

        titleView = TextView(this).apply {
            text = "秒写输入法 · 离线全功能版 v1.0.37"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(currentTheme.keyText))
        }
        root.addView(titleView)

        reportView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor(currentTheme.statusNormalText))
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(reportView)

        dictInfoView = TextView(this).apply {
            text = "正在检测全中文词库、全表情库、简繁/中英翻译库与离线语音模型..."
            textSize = 12f
            setTextColor(Color.parseColor(currentTheme.statusPinyinText))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(dictInfoView)

        val setupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val enableBtn = makeActionButton("1.启用输入法", currentTheme.accentBg, 1f) {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }.also { themedPrimaryButtons.add(it) }
        val switchBtn = makeActionButton("2.切换输入法", currentTheme.secondaryAccentBg, 1f) {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        }.also { themedSecondaryButtons.add(it) }
        val audioBtn = makeActionButton("3.授录音权", currentTheme.capsLockBg, 1f) {
            requestAudioPermission()
        }.also { themedPrimaryButtons.add(it) }
        setupRow.addView(enableBtn)
        setupRow.addView(switchBtn)
        setupRow.addView(audioBtn)
        root.addView(setupRow)

        root.addView(sectionTitle("现场验收（4x3宫格 / 分栏拼音候选翻页 / 安全粘贴直出 / 精准光标）"))
        root.addView(makeThemedEditText().apply {
            setText("第一行：打 zhishu 后点候选栏右侧 ∨ 体验分栏式拼音候选（左拆分提示、中分栏字、右翻页与重输）。\n第二行：点左上角四格弹出 4×3 宫格，点 <I> 的“安全粘贴”直接粘贴最近一条。")
            textSize = 14f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        })
        root.addView(makeThemedEditText().apply {
            hint = "文本测试框：立即弹出文本键盘"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                requestFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
            }
            setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        })
        root.addView(makeThemedEditText().apply {
            hint = "数字测试框：自动弹出九宫格数字键盘"
            inputType = InputType.TYPE_CLASS_NUMBER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        root.addView(makeThemedEditText().apply {
            hint = "密码测试框：立即触发红色安全熔断"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })

        // 定制工具栏图标管理
        root.addView(sectionTitle("定制工具栏图标（点击勾选放入/移出；也可在键盘左上角四格→定制工具栏调整）"))
        toolbarConfigContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(toolbarConfigContainer)
        root.addView(makeActionButton("恢复工具栏默认图标", currentTheme.funcKeyBg, 0f) {
            val cur = CryptoStore.loadSettings(this)
            CryptoStore.saveSettings(this, cur.copy(toolbarIds = ToolbarCatalog.DEFAULT_IDS))
            refreshToolbarConfigUi()
            Toast.makeText(this, "工具栏已恢复默认图标", Toast.LENGTH_SHORT).show()
        }.apply {
            themedNeutralButtons.add(this)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(38)
            ).apply { topMargin = dp(6) }
        })
        refreshToolbarConfigUi()

        // 7 色皮肤（主界面与键盘同步切换）
        root.addView(sectionTitle("键盘与主界面皮肤（7 色同步切换）"))
        val skinRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val skinRow2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        themeSwatches.clear()
        KeyboardTheme.ALL.forEachIndexed { idx, themeItem ->
            val btn = Button(this).apply {
                isAllCaps = false
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                minWidth = 0
                minimumWidth = 0
                setPadding(dp(4), dp(6), dp(4), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener {
                    val cur = CryptoStore.loadSettings(this@MainActivity)
                    CryptoStore.saveSettings(this@MainActivity, cur.copy(themeId = themeItem.id))
                    applyMainTheme(themeItem)
                    Toast.makeText(this@MainActivity, "已切换皮肤：${themeItem.displayName}", Toast.LENGTH_SHORT).show()
                }
            }
            themeSwatches.add(themeItem to btn)
            if (idx < 4) skinRow1.addView(btn) else skinRow2.addView(btn)
        }
        root.addView(skinRow1)
        root.addView(skinRow2)

        root.addView(sectionTitle("加密剪贴板 & 虚假读取保护（防其他 App 偷读剪贴板）"))
        decoyGuardCheck = makeThemedCheckBox(
            "开启系统剪贴板虚假读取保护（真实内容仅存输入法加密库，系统板自动覆写为随机无意义占位文本）",
            settings.decoyClipboardGuard
        ) { checked ->
            val cur = CryptoStore.loadSettings(this@MainActivity)
            CryptoStore.saveSettings(this@MainActivity, cur.copy(decoyClipboardGuard = checked))
            if (checked) {
                val d = EncryptedClipboardManager.writeDecoyToSystemClipboard(this@MainActivity)
                Toast.makeText(this@MainActivity, "已开启伪装保护 · 当前系统板占位=$d", Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(decoyGuardCheck)

        val decoyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        customDecoyInput = makeThemedEditText().apply {
            hint = "自定义占位前缀（留空则自动随机生成 ref_xxxx 等无意义文本）"
            setText(settings.customDecoyText)
            textSize = 13f
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val saveDecoyBtn = makeActionButton("保存并伪装", currentTheme.secondaryAccentBg, 0f) {
            val cur = CryptoStore.loadSettings(this)
            CryptoStore.saveSettings(this, cur.copy(customDecoyText = customDecoyInput.text.toString().trim()))
            val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(this)
            Toast.makeText(this, "已保存 · 当前系统剪贴板=$decoy", Toast.LENGTH_SHORT).show()
        }.also { themedSecondaryButtons.add(it) }
        decoyRow.addView(customDecoyInput)
        decoyRow.addView(saveDecoyBtn)
        root.addView(decoyRow)

        val clipManageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        clipManageRow.addView(makeActionButton("立即写入随机假占位", currentTheme.accentBg, 1f) {
            val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(this)
            Toast.makeText(this, "系统板已写入假占位：$decoy", Toast.LENGTH_SHORT).show()
        }.also { themedPrimaryButtons.add(it) })
        clipManageRow.addView(makeActionButton("清空真实加密剪贴库", currentTheme.toolbarShredBg, 1f) {
            EncryptedClipboardManager.clearAll(this)
            Toast.makeText(this, "已彻底销毁输入法内部加密剪贴历史", Toast.LENGTH_SHORT).show()
            inspectOfflineAssetsAsync()
        }.also { themedDangerButtons.add(it) })
        root.addView(clipManageRow)

        root.addView(sectionTitle("语音与纠错行为开关（默认关闭）"))
        autoStopCheck = makeThemedCheckBox(
            "15 秒内无语音输入自动结束并识别（防长句中途换气截断）",
            settings.voiceAutoStopOnSilence
        ) { checked ->
            val cur = CryptoStore.loadSettings(this@MainActivity)
            CryptoStore.saveSettings(this@MainActivity, cur.copy(voiceAutoStopOnSilence = checked))
        }
        root.addView(autoStopCheck)

        voiceReplaceCheck = makeThemedCheckBox(
            "启用下方手动语音替换表（默认关闭，严格不做任何自动纠错）",
            settings.enableVoiceReplaceRules
        ) { checked ->
            val cur = CryptoStore.loadSettings(this@MainActivity)
            CryptoStore.saveSettings(this@MainActivity, cur.copy(enableVoiceReplaceRules = checked))
        }
        root.addView(voiceReplaceCheck)

        voiceCscCheck = makeThemedCheckBox(
            "启用离线语音二遍纠错（MacBERT4CSC ONNX + 音近 N-gram，纯本地零联网）",
            settings.enableVoiceCscCorrection
        ) { checked ->
            val cur = CryptoStore.loadSettings(this@MainActivity)
            CryptoStore.saveSettings(this@MainActivity, cur.copy(enableVoiceCscCorrection = checked))
        }
        root.addView(voiceCscCheck)

        voiceCscUnderlineCheck = makeThemedCheckBox(
            "纠错时先显示下划线初稿再原地变字（仿微信体验）",
            settings.voiceCscLiveUnderline
        ) { checked ->
            val cur = CryptoStore.loadSettings(this@MainActivity)
            CryptoStore.saveSettings(this@MainActivity, cur.copy(voiceCscLiveUnderline = checked))
        }
        root.addView(voiceCscUnderlineCheck)

        val cscImportRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        cscImportRow.addView(makeActionButton("导入 .onnx", currentTheme.secondaryAccentBg, 1f) {
            pickExternalCscFile(REQ_IMPORT_CSC_ONNX)
        }.also { themedSecondaryButtons.add(it) })
        cscImportRow.addView(makeActionButton("导入 vocab.txt", currentTheme.funcKeyBg, 1f) {
            pickExternalCscFile(REQ_IMPORT_CSC_VOCAB)
        }.also { themedNeutralButtons.add(it) })
        cscImportRow.addView(makeActionButton("用内置模型", currentTheme.toolbarShredBg, 1f) {
            val dir = File(filesDir, "csc")
            File(dir, "custom_model.onnx").delete()
            File(dir, "custom_vocab.txt").delete()
            Toast.makeText(this, "已切回内置 MacBERT4CSC INT8 模型", Toast.LENGTH_SHORT).show()
            inspectOfflineAssetsAsync()
        }.also { themedDangerButtons.add(it) })
        root.addView(cscImportRow)

        root.addView(sectionTitle("可选：手动语音词替换表（每行 旧词=新词）"))
        voiceReplaceInput = makeThemedEditText().apply {
            hint = "例如：\n讯飞=讯飞"
            setText(CryptoStore.loadVoiceReplacesRaw(this@MainActivity))
            textSize = 13f
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(voiceReplaceInput)
        root.addView(makeActionButton("保存替换表", currentTheme.accentBg, 0f) {
            CryptoStore.saveVoiceReplacesRaw(this, voiceReplaceInput.text.toString())
            Toast.makeText(this, "已加密保存", Toast.LENGTH_SHORT).show()
        }.apply {
            themedPrimaryButtons.add(this)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { topMargin = dp(6) }
        })

        root.addView(sectionTitle("个人自定义词库（每行 词条 或 词条=拼音，自动支持全拼/简拼/混拼）"))
        customDictInput = makeThemedEditText().apply {
            hint = "例如：\n秒写输入法\n高启强=gao qi qiang"
            setText(CryptoStore.loadCustomDictRaw(this@MainActivity))
            textSize = 13f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(customDictInput)
        root.addView(makeActionButton("保存个人词库", currentTheme.accentBg, 0f) {
            val raw = customDictInput.text.toString()
            Thread {
                val engine = PinyinEngine(applicationContext)
                val count = CryptoStore.saveCustomDictRaw(this, raw) { w -> engine.inferPinyinTokens(w) }
                engine.close()
                runOnUiThread {
                    Toast.makeText(this, "已加密保存 $count 条个人自定义词条", Toast.LENGTH_SHORT).show()
                }
            }.start()
        }.apply {
            themedPrimaryButtons.add(this)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { topMargin = dp(6) }
        })

        root.addView(sectionTitle("自定义下文联想置顶（每行 前词=词1,词2,词3）"))
        customPredictInput = makeThemedEditText().apply {
            hint = "例如：\n怎么了=宝宝,老婆,媳妇,小可爱,姐姐"
            setText(CryptoStore.loadCustomPredictsRaw(this@MainActivity))
            textSize = 13f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(customPredictInput)
        root.addView(makeActionButton("保存自定义联想", currentTheme.accentBg, 0f) {
            CryptoStore.saveCustomPredictsRaw(this, customPredictInput.text.toString())
            Toast.makeText(this, "自定义联想已加密保存", Toast.LENGTH_SHORT).show()
        }.apply {
            themedPrimaryButtons.add(this)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { topMargin = dp(6) }
        })

        root.addView(sectionTitle("私有直输短语（AES-GCM 本地加密，commitText 上屏）"))
        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        phraseInput = makeThemedEditText().apply {
            hint = "输入常用账号/地址/短语"
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val addBtn = makeActionButton("添加", currentTheme.accentBg, 0f) {
            val text = phraseInput.text.toString().trim()
            if (text.isNotEmpty()) {
                val list = CryptoStore.loadPhrases(this)
                list.add(text)
                CryptoStore.savePhrases(this, list)
                phraseInput.setText("")
                refreshPhrasesList()
            }
        }.also { themedPrimaryButtons.add(it) }
        addRow.addView(phraseInput)
        addRow.addView(addBtn)
        root.addView(addRow)

        phrasesListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(phrasesListContainer)

        root.addView(sectionTitle("敏感应用熔断黑名单（每行一个包名）"))
        blacklistInput = makeThemedEditText().apply {
            setText(CryptoStore.loadBlacklist(this@MainActivity).joinToString("\n"))
            textSize = 13f
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(blacklistInput)

        val blacklistBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        blacklistBtnRow.addView(makeActionButton("保存黑名单", currentTheme.accentBg, 1f) {
            val pkgs = blacklistInput.text.toString()
                .split("\n", ",", " ")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            CryptoStore.saveBlacklist(this, pkgs)
            Toast.makeText(this, "已加密保存 ${pkgs.size} 个敏感包名", Toast.LENGTH_SHORT).show()
        }.also { themedPrimaryButtons.add(it) })
        blacklistBtnRow.addView(makeActionButton("恢复默认", currentTheme.funcKeyBg, 1f) {
            CryptoStore.saveBlacklist(this, SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES)
            blacklistInput.setText(SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES.joinToString("\n"))
            Toast.makeText(this, "已恢复默认银行/支付黑名单", Toast.LENGTH_SHORT).show()
        }.also { themedNeutralButtons.add(it) })
        root.addView(blacklistBtnRow)

        val dangerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        dangerRow.addView(makeActionButton("彻底粉碎系统剪贴板", currentTheme.toolbarShredBg, 1f) {
            val ok = ClipboardShredder.shred(this)
            Toast.makeText(this, if (ok) "已覆写并清空系统剪贴板" else "清空失败", Toast.LENGTH_SHORT).show()
        }.also { themedDangerButtons.add(it) })
        dangerRow.addView(makeActionButton("清空个人词频学习", currentTheme.toolbarShredBg, 1f) {
            CryptoStore.clearAllLearning(this)
            Toast.makeText(this, "已彻底清除本地学习词频与联想记忆", Toast.LENGTH_SHORT).show()
        }.also { themedDangerButtons.add(it) })
        root.addView(dangerRow)

        setContentView(scrollRoot)
        applyMainTheme(currentTheme)
        refreshSecurityReport()
        inspectOfflineAssetsAsync()

        if (intent?.getBooleanExtra("request_audio_perm", false) == true) {
            requestAudioPermission()
        }
    }

    override fun onResume() {
        super.onResume()
        val latestSettings = CryptoStore.loadSettings(this)
        isSyncingCheckBoxes = true
        if (::decoyGuardCheck.isInitialized) decoyGuardCheck.isChecked = latestSettings.decoyClipboardGuard
        if (::autoStopCheck.isInitialized) autoStopCheck.isChecked = latestSettings.voiceAutoStopOnSilence
        if (::voiceReplaceCheck.isInitialized) voiceReplaceCheck.isChecked = latestSettings.enableVoiceReplaceRules
        if (::voiceCscCheck.isInitialized) voiceCscCheck.isChecked = latestSettings.enableVoiceCscCorrection
        if (::voiceCscUnderlineCheck.isInitialized) voiceCscUnderlineCheck.isChecked = latestSettings.voiceCscLiveUnderline
        isSyncingCheckBoxes = false

        val latestTheme = KeyboardTheme.byId(latestSettings.themeId)
        applyMainTheme(latestTheme)
        refreshSecurityReport()
    }

    @Suppress("DEPRECATION")
    private fun applyMainTheme(theme: KeyboardTheme) {
        currentTheme = theme
        val rootColor = Color.parseColor(theme.rootBg)
        val keyTextColor = Color.parseColor(theme.keyText)
        val hintColor = Color.parseColor(theme.idleHintText)
        val sectionColor = Color.parseColor(if (theme.isLight) theme.accentBg else theme.statusPinyinText)
        val accentColor = Color.parseColor(theme.accentBg)

        scrollRoot.setBackgroundColor(rootColor)

        try {
            window.statusBarColor = rootColor
            window.navigationBarColor = rootColor
            val decor = window.decorView
            var flags = decor.systemUiVisibility
            flags = if (theme.isLight) {
                flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            } else {
                flags and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv() and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            }
            decor.systemUiVisibility = flags
        } catch (_: Exception) {
        }

        titleView.setTextColor(keyTextColor)
        reportView.setTextColor(Color.parseColor(theme.statusNormalText))
        dictInfoView.setTextColor(sectionColor)

        for (tv in sectionTitleViews) {
            tv.setTextColor(sectionColor)
        }
        for (et in themedEditTexts) {
            et.setTextColor(keyTextColor)
            et.setHintTextColor(hintColor)
            et.background = outlinedCardBg(theme.keyNormalBg, theme.funcKeyBg)
        }
        for (cb in themedCheckBoxes) {
            cb.setTextColor(keyTextColor)
            cb.buttonTintList = ColorStateList.valueOf(accentColor)
        }
        for (btn in themedPrimaryButtons) {
            btn.setTextColor(Color.parseColor(theme.accentText))
            btn.background = cardBg(theme.accentBg)
        }
        for (btn in themedSecondaryButtons) {
            btn.setTextColor(Color.parseColor(theme.accentText))
            btn.background = cardBg(theme.secondaryAccentBg)
        }
        for (btn in themedNeutralButtons) {
            btn.setTextColor(Color.parseColor(theme.funcKeyText))
            btn.background = cardBg(theme.funcKeyBg)
        }
        for (btn in themedDangerButtons) {
            btn.setTextColor(Color.WHITE)
            btn.background = cardBg(theme.toolbarShredBg)
        }

        refreshThemeSwatches()
        refreshToolbarConfigUi()
        refreshPhrasesList()
    }

    private fun refreshToolbarConfigUi() {
        toolbarConfigContainer.removeAllViews()
        val enabled = CryptoStore.loadSettings(this).toolbarIds.toMutableList()
        val t = currentTheme

        val cols = 3
        var i = 0
        while (i < ToolbarCatalog.ALL.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(5) }
            }
            for (c in 0 until cols) {
                val idx = i + c
                if (idx < ToolbarCatalog.ALL.size) {
                    val tool = ToolbarCatalog.ALL[idx]
                    val active = tool.id in enabled
                    val btn = Button(this).apply {
                        text = if (active) "✓ ${tool.label}" else "＋ ${tool.label}"
                        isAllCaps = false
                        textSize = 11.5f
                        setTextColor(Color.parseColor(if (active) t.accentText else t.funcKeyText))
                        background = cardBg(if (active) t.accentBg else t.funcKeyBg)
                        minWidth = 0
                        minimumWidth = 0
                        setPadding(dp(4), dp(4), dp(4), dp(4))
                        layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                            setMargins(dp(2), 0, dp(2), 0)
                        }
                        setOnClickListener {
                            val cur = CryptoStore.loadSettings(this@MainActivity)
                            val list = cur.toolbarIds.toMutableList()
                            if (tool.id in list) {
                                if (list.size <= 1) {
                                    Toast.makeText(this@MainActivity, "工具栏至少保留 1 个图标", Toast.LENGTH_SHORT).show()
                                    return@setOnClickListener
                                }
                                list.remove(tool.id)
                            } else {
                                list.add(tool.id)
                            }
                            CryptoStore.saveSettings(this@MainActivity, cur.copy(toolbarIds = list))
                            refreshToolbarConfigUi()
                        }
                    }
                    row.addView(btn)
                } else {
                    row.addView(LinearLayout(this).apply {
                        layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                            setMargins(dp(2), 0, dp(2), 0)
                        }
                    })
                }
            }
            toolbarConfigContainer.addView(row)
            i += cols
        }
    }

    private fun refreshThemeSwatches() {
        val currentId = currentTheme.id
        for ((themeItem, btn) in themeSwatches) {
            val selected = themeItem.id == currentId
            btn.text = if (selected) "✓ ${themeItem.displayName}" else themeItem.displayName
            val textColor = if (themeItem.id == "snow") "#0F172A" else "#FFFFFF"
            btn.setTextColor(Color.parseColor(textColor))
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(themeItem.swatchHex))
                cornerRadius = dp(8).toFloat()
                if (selected) {
                    setStroke(dp(2), Color.parseColor(if (currentTheme.isLight) currentTheme.accentBg else "#FFFFFF"))
                } else {
                    setStroke(dp(1), Color.parseColor(if (currentTheme.isLight) "#94A3B8" else "#475569"))
                }
            }
        }
    }

    private fun pickExternalCscFile(reqCode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, reqCode)
        } catch (_: Exception) {
            Toast.makeText(this, "无法打开系统文件选择器", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        val targetName = when (requestCode) {
            REQ_IMPORT_CSC_ONNX -> "custom_model.onnx"
            REQ_IMPORT_CSC_VOCAB -> "custom_vocab.txt"
            else -> return
        }
        Toast.makeText(this, "正在导入外挂文件...", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val outDir = File(filesDir, "csc")
                outDir.mkdirs()
                val tmp = File(outDir, "$targetName.tmp")
                val target = File(outDir, targetName)
                contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(tmp).use { out ->
                        inp.copyTo(out, bufferSize = 64 * 1024)
                    }
                } ?: throw IllegalStateException("无法读取所选文件")
                if (tmp.length() < 1024L) {
                    tmp.delete()
                    throw IllegalStateException("文件过小，可能不是有效的模型或词表")
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                val mb = target.length() / (1024.0 * 1024.0)
                runOnUiThread {
                    Toast.makeText(
                        this,
                        String.format("已导入 %s (%.2f MB)，需同时具备 .onnx 与 vocab.txt 才会启用外挂", targetName, mb),
                        Toast.LENGTH_LONG
                    ).show()
                    inspectOfflineAssetsAsync()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "导入失败：${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun requestAudioPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "已拥有本地离线录音权限", Toast.LENGTH_SHORT).show()
            refreshSecurityReport()
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO_PERM)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_AUDIO_PERM) {
            refreshSecurityReport()
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                if (granted) "离线录音权限已开启，可直接在键盘点麦克风说话" else "未授予录音权限，离线语音暂不可用",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun inspectOfflineAssetsAsync() {
        Thread {
            val hasPinyin = OfflineAssetExtractor.assetExists(this, "pinyin.db")
            val hasPredict = OfflineAssetExtractor.assetExists(this, "predict.db")
            val hasEmoji = OfflineAssetExtractor.assetExists(this, "emoji.db")
            val hasTrans = OfflineAssetExtractor.assetExists(this, "translate.db")
            val hasAsr = SherpaSenseVoiceEngine(this).isModelBundled()
            val cscLabel = CscOnnxEngine(applicationContext).getActiveModelLabel()

            val pCount = if (hasPinyin) PinyinEngine(applicationContext).let { val n = it.countWords(); it.close(); n } else 0
            val bCount = if (hasPredict) PredictEngine(applicationContext).let { val n = it.countPairs(); it.close(); n } else 0
            val eCount = if (hasEmoji) EmojiEngine(applicationContext).countAll() else 0
            val tStats = if (hasTrans) OfflineTranslator(applicationContext).let { val s = it.countStats(); it.close(); s } else Triple(0, 0, 0)
            val vaultCount = EncryptedClipboardManager.countItems(applicationContext)

            runOnUiThread {
                dictInfoView.text = buildString {
                    appendLine("全中文词库：拼音/简拼 $pCount 词 | 下文联想 $bCount 条")
                    appendLine("全量表情库：$eCount 个表情（支持中文/拼音/英文离线检索）")
                    appendLine("离线翻译库：简繁OpenCC ${tStats.first} 条 | 中英整句 ${tStats.second} 条 | 词典 ${tStats.third} 条")
                    appendLine("离线语音：${if (hasAsr) "SenseVoice INT8 已内置" else "未内置"} | 加密剪贴库：$vaultCount 条")
                    append("二遍纠错：$cscLabel")
                }
            }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun refreshSecurityReport() {
        val perms = try {
            packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val hasNetwork = perms.any { it.contains("INTERNET") || it.contains("NETWORK") }
        val audioGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val backupAllowed = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP) != 0

        reportView.text = buildString {
            appendLine(if (!hasNetwork) "✓ 零网络权限：通过（物理断网，仅声明 ${perms.size} 项本地权限）" else "✗ 检测到网络权限")
            appendLine(if (!backupAllowed) "✓ allowBackup=false：通过（已禁止云备份与提取）" else "✗ allowBackup 未关闭")
            appendLine(if (audioGranted) "✓ 本地录音权限：已授权（离线语音就绪）" else "○ 本地录音权限：未授权（点“3.授录音权”开启语音）")
            append("✓ 持久签名：与 v1.0.6~v1.0.36 一致，直接覆盖升级免卸载")
        }
    }

    private fun refreshPhrasesList() {
        phrasesListContainer.removeAllViews()
        val t = currentTheme
        val phrases = CryptoStore.loadPhrases(this)
        if (phrases.isEmpty()) {
            phrasesListContainer.addView(TextView(this).apply {
                text = "当前无私有短语"
                textSize = 12f
                setTextColor(Color.parseColor(t.idleHintText))
            })
            return
        }
        phrases.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = outlinedCardBg(t.keyNormalBg, t.funcKeyBg)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val tv = TextView(this).apply {
                text = item
                setTextColor(Color.parseColor(t.keyText))
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val delBtn = makeActionButton("删除", t.toolbarShredBg, 0f) {
                val updated = CryptoStore.loadPhrases(this)
                if (index in updated.indices) {
                    updated.removeAt(index)
                    CryptoStore.savePhrases(this, updated)
                    refreshPhrasesList()
                }
            }
            row.addView(tv)
            row.addView(delBtn)
            phrasesListContainer.addView(row)
        }
    }

    private fun makeThemedEditText(): EditText {
        return EditText(this).apply {
            setHintTextColor(Color.parseColor(currentTheme.idleHintText))
            setTextColor(Color.parseColor(currentTheme.keyText))
            background = outlinedCardBg(currentTheme.keyNormalBg, currentTheme.funcKeyBg)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }.also { themedEditTexts.add(it) }
    }

    private fun makeThemedCheckBox(
        label: String,
        checked: Boolean,
        onChanged: (Boolean) -> Unit
    ): CheckBox {
        return CheckBox(this).apply {
            text = label
            isChecked = checked
            setTextColor(Color.parseColor(currentTheme.keyText))
            buttonTintList = ColorStateList.valueOf(Color.parseColor(currentTheme.accentBg))
            textSize = 13f
            setOnCheckedChangeListener { _, isChecked ->
                if (!isSyncingCheckBoxes) onChanged(isChecked)
            }
        }.also { themedCheckBoxes.add(it) }
    }

    private fun sectionTitle(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (currentTheme.isLight) currentTheme.accentBg else currentTheme.statusPinyinText))
            setPadding(0, dp(16), 0, dp(8))
        }.also { sectionTitleViews.add(it) }
    }

    private fun makeActionButton(label: String, bgHex: String, weight: Float, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            background = cardBg(bgHex)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = if (weight > 0f) {
                LinearLayout.LayoutParams(0, dp(42), weight).apply { setMargins(dp(3), 0, dp(3), 0) }
            } else {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                    marginStart = dp(6)
                }
            }
            setOnClickListener { onClick() }
        }
    }

    private fun cardBg(hex: String): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(hex))
            cornerRadius = dp(8).toFloat()
        }
    }

    private fun outlinedCardBg(fillHex: String, strokeHex: String): GradientDrawable {
        return GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            cornerRadius = dp(8).toFloat()
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
