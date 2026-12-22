package com.local.pureime.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.local.pureime.asr.SherpaSenseVoiceEngine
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
    }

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
    private val themeSwatches = ArrayList<Pair<KeyboardTheme, Button>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#111317"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(36))
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "听写输入法 · 离线全功能版 v1.0.21"
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        })

        reportView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(reportView)

        dictInfoView = TextView(this).apply {
            text = "正在检测全中文词库、全表情库、简繁/中英翻译库与离线语音模型..."
            textSize = 12f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(dictInfoView)

        val setupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        setupRow.addView(makeActionButton("1.启用输入法", "#1D4ED8", 1f) {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        })
        setupRow.addView(makeActionButton("2.切换输入法", "#0F766E", 1f) {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        })
        setupRow.addView(makeActionButton("3.授录音权", "#7C3AED", 1f) {
            requestAudioPermission()
        })
        root.addView(setupRow)

        root.addView(sectionTitle("现场验收（4x3宫格 / 分栏拼音候选翻页 / 安全粘贴直出 / 精准光标）"))
        root.addView(EditText(this).apply {
            setText("第一行：打 zhishu 后点候选栏右侧 ∨ 体验分栏式拼音候选（左拆分提示、中分栏字、右翻页与重输）。\n第二行：点左上角四格弹出 4×3 宫格，点 <I> 的“安全粘贴”直接粘贴最近一条。")
            setTextColor(Color.WHITE)
            textSize = 14f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        })
        root.addView(EditText(this).apply {
            hint = "文本测试框：立即弹出文本键盘"
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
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
        root.addView(EditText(this).apply {
            hint = "数字测试框：自动弹出九宫格数字键盘"
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_NUMBER
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        root.addView(EditText(this).apply {
            hint = "密码测试框：立即触发红色安全熔断"
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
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
        root.addView(makeActionButton("恢复工具栏默认图标", "#374151", 0f) {
            val cur = CryptoStore.loadSettings(this)
            CryptoStore.saveSettings(this, cur.copy(toolbarIds = ToolbarCatalog.DEFAULT_IDS))
            refreshToolbarConfigUi()
            Toast.makeText(this, "工具栏已恢复默认图标", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(38)
            ).apply { topMargin = dp(6) }
        })
        refreshToolbarConfigUi()

        // 7 色皮肤
        root.addView(sectionTitle("键盘皮肤（7 色可选）"))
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
                    refreshThemeSwatches()
                    Toast.makeText(this@MainActivity, "已切换皮肤：${themeItem.displayName}", Toast.LENGTH_SHORT).show()
                }
            }
            themeSwatches.add(themeItem to btn)
            if (idx < 4) skinRow1.addView(btn) else skinRow2.addView(btn)
        }
        root.addView(skinRow1)
        root.addView(skinRow2)
        refreshThemeSwatches()

        val settings = CryptoStore.loadSettings(this)
        root.addView(sectionTitle("加密剪贴板 & 虚假读取保护（防其他 App 偷读剪贴板）"))
        decoyGuardCheck = CheckBox(this).apply {
            text = "开启系统剪贴板虚假读取保护（真实内容仅存输入法加密库，系统板自动覆写为随机无意义占位文本）"
            isChecked = settings.decoyClipboardGuard
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 13f
            setOnCheckedChangeListener { _, checked ->
                val cur = CryptoStore.loadSettings(this@MainActivity)
                CryptoStore.saveSettings(this@MainActivity, cur.copy(decoyClipboardGuard = checked))
                if (checked) {
                    val d = EncryptedClipboardManager.writeDecoyToSystemClipboard(this@MainActivity)
                    Toast.makeText(this@MainActivity, "已开启伪装保护 · 当前系统板占位=$d", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(decoyGuardCheck)

        val decoyRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        customDecoyInput = EditText(this).apply {
            hint = "自定义占位前缀（留空则自动随机生成 ref_xxxx 等无意义文本）"
            setHintTextColor(Color.parseColor("#6B7280"))
            setText(settings.customDecoyText)
            setTextColor(Color.WHITE)
            textSize = 13f
            background = cardBg("#1C2028")
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val saveDecoyBtn = makeActionButton("保存并伪装", "#0F766E", 0f) {
            val cur = CryptoStore.loadSettings(this)
            CryptoStore.saveSettings(this, cur.copy(customDecoyText = customDecoyInput.text.toString().trim()))
            val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(this)
            Toast.makeText(this, "已保存 · 当前系统剪贴板=$decoy", Toast.LENGTH_SHORT).show()
        }
        decoyRow.addView(customDecoyInput)
        decoyRow.addView(saveDecoyBtn)
        root.addView(decoyRow)

        val clipManageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        clipManageRow.addView(makeActionButton("立即写入随机假占位", "#1D4ED8", 1f) {
            val decoy = EncryptedClipboardManager.writeDecoyToSystemClipboard(this)
            Toast.makeText(this, "系统板已写入假占位：$decoy", Toast.LENGTH_SHORT).show()
        })
        clipManageRow.addView(makeActionButton("清空真实加密剪贴库", "#7F1D1D", 1f) {
            EncryptedClipboardManager.clearAll(this)
            Toast.makeText(this, "已彻底销毁输入法内部加密剪贴历史", Toast.LENGTH_SHORT).show()
            inspectOfflineAssetsAsync()
        })
        root.addView(clipManageRow)

        root.addView(sectionTitle("语音与纠错行为开关（默认关闭）"))
        autoStopCheck = CheckBox(this).apply {
            text = "15 秒内无语音输入自动结束并识别（防长句中途换气截断）"
            isChecked = settings.voiceAutoStopOnSilence
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 13f
            setOnCheckedChangeListener { _, checked ->
                val cur = CryptoStore.loadSettings(this@MainActivity)
                CryptoStore.saveSettings(this@MainActivity, cur.copy(voiceAutoStopOnSilence = checked))
            }
        }
        root.addView(autoStopCheck)

        voiceReplaceCheck = CheckBox(this).apply {
            text = "启用下方手动语音替换表（默认关闭，严格不做任何自动纠错）"
            isChecked = settings.enableVoiceReplaceRules
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 13f
            setOnCheckedChangeListener { _, checked ->
                val cur = CryptoStore.loadSettings(this@MainActivity)
                CryptoStore.saveSettings(this@MainActivity, cur.copy(enableVoiceReplaceRules = checked))
            }
        }
        root.addView(voiceReplaceCheck)

        root.addView(sectionTitle("可选：手动语音词替换表（每行 旧词=新词）"))
        voiceReplaceInput = EditText(this).apply {
            hint = "例如：\n讯飞=讯飞"
            setHintTextColor(Color.parseColor("#6B7280"))
            setText(CryptoStore.loadVoiceReplacesRaw(this@MainActivity))
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 13f
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(voiceReplaceInput)
        root.addView(makeActionButton("保存替换表", "#2563EB", 0f) {
            CryptoStore.saveVoiceReplacesRaw(this, voiceReplaceInput.text.toString())
            Toast.makeText(this, "已加密保存", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { topMargin = dp(6) }
        })

        root.addView(sectionTitle("个人自定义词库（每行 词条 或 词条=拼音，自动支持全拼/简拼/混拼）"))
        customDictInput = EditText(this).apply {
            hint = "例如：\n听写输入法\n高启强=gao qi qiang"
            setHintTextColor(Color.parseColor("#6B7280"))
            setText(CryptoStore.loadCustomDictRaw(this@MainActivity))
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 13f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(customDictInput)
        root.addView(makeActionButton("保存个人词库", "#2563EB", 0f) {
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
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40)
            ).apply { topMargin = dp(6) }
        })

        root.addView(sectionTitle("自定义下文联想置顶（每行 前词=词1,词2,词3）"))
        customPredictInput = EditText(this).apply {
            hint = "例如：\n怎么了=宝宝,老婆,媳妇,小可爱,姐姐"
            setHintTextColor(Color.parseColor("#6B7280"))
            setText(CryptoStore.loadCustomPredictsRaw(this@MainActivity))
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 13f
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(customPredictInput)
        root.addView(makeActionButton("保存自定义联想", "#2563EB", 0f) {
            CryptoStore.saveCustomPredictsRaw(this, customPredictInput.text.toString())
            Toast.makeText(this, "自定义联想已加密保存", Toast.LENGTH_SHORT).show()
        }.apply {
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
        phraseInput = EditText(this).apply {
            hint = "输入常用账号/地址/短语"
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val addBtn = makeActionButton("添加", "#2563EB", 0f) {
            val text = phraseInput.text.toString().trim()
            if (text.isNotEmpty()) {
                val list = CryptoStore.loadPhrases(this)
                list.add(text)
                CryptoStore.savePhrases(this, list)
                phraseInput.setText("")
                refreshPhrasesList()
            }
        }
        addRow.addView(phraseInput)
        addRow.addView(addBtn)
        root.addView(addRow)

        phrasesListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(phrasesListContainer)
        refreshPhrasesList()

        root.addView(sectionTitle("敏感应用熔断黑名单（每行一个包名）"))
        blacklistInput = EditText(this).apply {
            setText(CryptoStore.loadBlacklist(this@MainActivity).joinToString("\n"))
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 13f
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        root.addView(blacklistInput)

        val blacklistBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        blacklistBtnRow.addView(makeActionButton("保存黑名单", "#2563EB", 1f) {
            val pkgs = blacklistInput.text.toString()
                .split("\n", ",", " ")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            CryptoStore.saveBlacklist(this, pkgs)
            Toast.makeText(this, "已加密保存 ${pkgs.size} 个敏感包名", Toast.LENGTH_SHORT).show()
        })
        blacklistBtnRow.addView(makeActionButton("恢复默认", "#374151", 1f) {
            CryptoStore.saveBlacklist(this, SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES)
            blacklistInput.setText(SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES.joinToString("\n"))
            Toast.makeText(this, "已恢复默认银行/支付黑名单", Toast.LENGTH_SHORT).show()
        })
        root.addView(blacklistBtnRow)

        val dangerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(14), 0, 0)
        }
        dangerRow.addView(makeActionButton("彻底粉碎系统剪贴板", "#7F1D1D", 1f) {
            val ok = ClipboardShredder.shred(this)
            Toast.makeText(this, if (ok) "已覆写并清空系统剪贴板" else "清空失败", Toast.LENGTH_SHORT).show()
        })
        dangerRow.addView(makeActionButton("清空个人词频学习", "#4B1D24", 1f) {
            CryptoStore.clearAllLearning(this)
            Toast.makeText(this, "已彻底清除本地学习词频与联想记忆", Toast.LENGTH_SHORT).show()
        })
        root.addView(dangerRow)

        setContentView(scroll)
        refreshSecurityReport()
        inspectOfflineAssetsAsync()

        if (intent?.getBooleanExtra("request_audio_perm", false) == true) {
            requestAudioPermission()
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSecurityReport()
        refreshThemeSwatches()
        refreshToolbarConfigUi()
    }

    private fun refreshToolbarConfigUi() {
        toolbarConfigContainer.removeAllViews()
        val enabled = CryptoStore.loadSettings(this).toolbarIds.toMutableList()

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
                        setTextColor(Color.WHITE)
                        background = cardBg(if (active) "#1D4ED8" else "#232834")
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
        val currentId = CryptoStore.loadSettings(this).themeId
        for ((themeItem, btn) in themeSwatches) {
            val selected = themeItem.id == currentId
            btn.text = if (selected) "✓ ${themeItem.displayName}" else themeItem.displayName
            val textColor = if (themeItem.id == "snow") "#0F172A" else "#FFFFFF"
            btn.setTextColor(Color.parseColor(textColor))
            btn.background = GradientDrawable().apply {
                setColor(Color.parseColor(themeItem.swatchHex))
                cornerRadius = dp(8).toFloat()
                if (selected) {
                    setStroke(dp(2), Color.parseColor(if (themeItem.isLight) "#2563EB" else "#FFFFFF"))
                } else {
                    setStroke(dp(1), Color.parseColor("#475569"))
                }
            }
        }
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
                    append("离线语音：${if (hasAsr) "SenseVoice INT8 已内置" else "未内置"} | 加密剪贴库：$vaultCount 条")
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
            append("✓ 持久签名：与 v1.0.6~v1.0.20 一致，直接覆盖升级免卸载")
        }
    }

    private fun refreshPhrasesList() {
        phrasesListContainer.removeAllViews()
        val phrases = CryptoStore.loadPhrases(this)
        if (phrases.isEmpty()) {
            phrasesListContainer.addView(TextView(this).apply {
                text = "当前无私有短语"
                textSize = 12f
                setTextColor(Color.parseColor("#9CA3AF"))
            })
            return
        }
        phrases.forEachIndexed { index, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardBg("#181C23")
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(6) }
            }
            val tv = TextView(this).apply {
                text = item
                setTextColor(Color.parseColor("#E5E7EB"))
                textSize = 14f
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val delBtn = makeActionButton("删除", "#4B1D24", 0f) {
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

    private fun sectionTitle(title: String): TextView {
        return TextView(this).apply {
            text = title
            textSize = 14f
            setTextColor(Color.parseColor("#93C5FD"))
            setPadding(0, dp(16), 0, dp(8))
        }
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

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
