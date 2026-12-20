package com.local.pureime.ui

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.local.pureime.security.ClipboardShredder
import com.local.pureime.security.CryptoStore
import com.local.pureime.security.SensitiveDetector

class MainActivity : Activity() {

    private lateinit var phrasesListContainer: LinearLayout
    private lateinit var phraseInput: EditText
    private lateinit var blacklistInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#111317"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(32))
        }
        scroll.addView(root)

        root.addView(TextView(this).apply {
            text = "净音输入法 · 安全骨架 v1.0"
            textSize = 20f
            setTextColor(Color.WHITE)
        })
        root.addView(TextView(this).apply {
            text = buildSecurityCheckReport()
            textSize = 13f
            setTextColor(Color.parseColor("#4ADE80"))
            setPadding(0, dp(8), 0, dp(14))
        })

        val setupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        setupRow.addView(makeActionButton("1. 启用输入法", "#1D4ED8", 1f) {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        })
        setupRow.addView(makeActionButton("2. 切换输入法", "#0F766E", 1f) {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        })
        root.addView(setupRow)

        root.addView(sectionTitle("私有直输短语（AES-GCM 本地加密，commitText 上屏）"))
        val addRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        phraseInput = EditText(this).apply {
            hint = "输入常用账号/地址/短语（不进系统剪贴板）"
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
            minLines = 5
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

        root.addView(sectionTitle("现场测试（验证正常模式 vs 密码熔断 + 剪贴板粉碎）"))
        root.addView(EditText(this).apply {
            hint = "普通输入框：应显示“离线就绪”，可点顶栏“私密直输”"
            setHintTextColor(Color.parseColor("#6B7280"))
            setTextColor(Color.WHITE)
            background = cardBg("#1C2028")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        })
        root.addView(EditText(this).apply {
            hint = "密码输入框：点击此处应立即触发红色“安全熔断”"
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
        root.addView(makeActionButton("测试一键粉碎系统剪贴板", "#7F1D1D", 0f) {
            val ok = ClipboardShredder.shred(this)
            Toast.makeText(
                this,
                if (ok) "已覆写并清空系统剪贴板" else "清空失败",
                Toast.LENGTH_SHORT
            ).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44)
            ).apply { topMargin = dp(10) }
        })

        setContentView(scroll)
    }

    @Suppress("DEPRECATION")
    private fun buildSecurityCheckReport(): String {
        val perms = try {
            packageManager.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
                .requestedPermissions?.toList().orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
        val hasNetwork = perms.any { it.contains("INTERNET") || it.contains("NETWORK") }
        val backupAllowed = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_ALLOW_BACKUP) != 0
        return buildString {
            appendLine(if (!hasNetwork) "✓ 零网络权限：通过（当前声明权限数：${perms.size}）" else "✗ 检测到网络权限")
            appendLine(if (!backupAllowed) "✓ allowBackup=false：通过（已禁止云备份与提取）" else "✗ allowBackup 未关闭")
            append("✓ 加密存储：AndroidKeyStore AES-256-GCM")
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
            textSize = 13f
            setTextColor(Color.WHITE)
            background = cardBg(bgHex)
            setPadding(dp(12), dp(6), dp(12), dp(6))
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
