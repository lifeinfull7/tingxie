package com.local.pureime.security

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Collections

data class VaultClipItem(
    val id: Long,
    val text: String,
    val timestamp: Long,
    val pinned: Boolean,
    val source: String
)

/**
 * 输入法内部真实加密剪贴板 + 系统剪贴板虚假读取保护
 */
object EncryptedClipboardManager {

    private const val FILE_REAL_CLIPBOARD = "real_clipboard.enc"
    private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
    private const val MAX_HISTORY = 100

    private val secureRandom = SecureRandom()
    private val decoyPrefixes = listOf(
        "ref_", "sync_id_", "cache_ok_", "buf_0x", "tmp_ver_", "noop_id_", "cfg_tag_"
    )
    private val hexChars = "0123456789abcdef"

    private val recentDecoys: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())
    @Volatile
    private var lastWriteTimestamp = 0L

    fun generateRandomDecoy(context: Context): String {
        val custom = CryptoStore.loadSettings(context).customDecoyText.trim()
        if (custom.isNotEmpty()) {
            val suffix = randomHex(4)
            return "${custom}_$suffix"
        }
        val prefix = decoyPrefixes[secureRandom.nextInt(decoyPrefixes.size)]
        return prefix + randomHex(8)
    }

    private fun randomHex(len: Int): String {
        val sb = StringBuilder(len)
        for (i in 0 until len) {
            sb.append(hexChars[secureRandom.nextInt(hexChars.length)])
        }
        return sb.toString()
    }

    fun isKnownDecoy(context: Context, text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return true
        if (trimmed in recentDecoys) return true
        for (p in decoyPrefixes) {
            if (trimmed.startsWith(p) && trimmed.length <= p.length + 12) return true
        }
        val custom = CryptoStore.loadSettings(context).customDecoyText.trim()
        if (custom.isNotEmpty() && trimmed.startsWith("${custom}_")) return true
        return false
    }

    fun writeDecoyToSystemClipboard(context: Context): String {
        val decoy = generateRandomDecoy(context)
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return decoy
        try {
            recentDecoys.add(decoy)
            if (recentDecoys.size > 30) {
                val first = recentDecoys.firstOrNull()
                if (first != null) recentDecoys.remove(first)
            }
            lastWriteTimestamp = System.currentTimeMillis()
            val clip = ClipData.newPlainText("placeholder", decoy)
            clip.description.extras = PersistableBundle().apply {
                putBoolean(EXTRA_IS_SENSITIVE, true)
            }
            cm.setPrimaryClip(clip)
        } catch (_: Exception) {
        }
        return decoy
    }

    fun saveToVault(
        context: Context,
        realText: String,
        source: String,
        writeDecoyToSystem: Boolean = true
    ): String {
        val cleaned = realText
        if (cleaned.isNotEmpty()) {
            synchronized(this) {
                val list = loadHistory(context).toMutableList()
                val existing = list.firstOrNull { it.text == cleaned }
                val keepPinned = existing?.pinned ?: false
                list.removeAll { it.text == cleaned }
                val now = System.currentTimeMillis()
                list.add(
                    0,
                    VaultClipItem(
                        id = now,
                        text = cleaned,
                        timestamp = now,
                        pinned = keepPinned,
                        source = source
                    )
                )
                saveListLocked(context, list)
            }
        }
        return if (writeDecoyToSystem) writeDecoyToSystemClipboard(context) else ""
    }

    /**
     * 检查系统剪贴板条目是否带有 Android 敏感内容标记（如密码管理器 Bitwarden/KeePass、银行 App、系统密码复制）。
     */
    fun isSensitiveClip(clip: ClipData?): Boolean {
        val extras = clip?.description?.extras ?: return false
        return extras.getBoolean(EXTRA_IS_SENSITIVE, false)
    }

    fun interceptSystemClipboardIfNeeded(context: Context, skipCapture: Boolean = false): Boolean {
        if (skipCapture) return false
        val settings = CryptoStore.loadSettings(context)
        if (!settings.decoyClipboardGuard) return false
        if (System.currentTimeMillis() - lastWriteTimestamp < 300L) return false

        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        return try {
            if (!cm.hasPrimaryClip()) return false
            val clip = cm.primaryClip ?: return false
            if (clip.itemCount <= 0) return false
            // 严格屏蔽带有系统 IS_SENSITIVE 标记的敏感剪贴内容（密码管理器/密码框等），绝不存入剪贴板历史
            if (isSensitiveClip(clip)) {
                return false
            }
            val text = clip.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
            if (text.isBlank() || isKnownDecoy(context, text)) {
                return false
            }
            saveToVault(context, text, source = "系统拦截", writeDecoyToSystem = true)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 严格按最近复制时间戳返回最新一条真实复制内容（供“安全粘贴”直出，不弹窗）。
     */
    fun loadLatest(context: Context): VaultClipItem? {
        return loadHistory(context).maxByOrNull { it.timestamp }
    }

    fun loadHistory(context: Context): List<VaultClipItem> {
        val json = CryptoStore.readAndDecryptBlob(context, FILE_REAL_CLIPBOARD) ?: return emptyList()
        return try {
            val arr = JSONArray(json)
            val result = ArrayList<VaultClipItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text", "")
                if (text.isEmpty()) continue
                result.add(
                    VaultClipItem(
                        id = obj.optLong("id", i.toLong()),
                        text = text,
                        timestamp = obj.optLong("ts", 0L),
                        pinned = obj.optBoolean("pinned", false),
                        source = obj.optString("src", "安全复制")
                    )
                )
            }
            result.sortedWith(compareByDescending<VaultClipItem> { it.pinned }.thenByDescending { it.timestamp })
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun togglePin(context: Context, id: Long) {
        synchronized(this) {
            val updated = loadHistory(context).map { item ->
                if (item.id == id) item.copy(pinned = !item.pinned) else item
            }
            saveListLocked(context, updated)
        }
    }

    fun deleteItem(context: Context, id: Long) {
        synchronized(this) {
            val updated = loadHistory(context).filterNot { it.id == id }
            saveListLocked(context, updated)
        }
    }

    fun clearUnpinned(context: Context) {
        synchronized(this) {
            val kept = loadHistory(context).filter { it.pinned }
            saveListLocked(context, kept)
        }
    }

    fun clearAll(context: Context) {
        synchronized(this) {
            CryptoStore.deleteBlob(context, FILE_REAL_CLIPBOARD)
        }
    }

    fun countItems(context: Context): Int = loadHistory(context).size

    private fun saveListLocked(context: Context, items: List<VaultClipItem>) {
        val pinned = items.filter { it.pinned }
        val normal = items.filterNot { it.pinned }.take(maxOf(0, MAX_HISTORY - pinned.size))
        val combined = (pinned + normal).take(MAX_HISTORY)
        val arr = JSONArray()
        for (it in combined) {
            val obj = JSONObject().apply {
                put("id", it.id)
                put("text", it.text)
                put("ts", it.timestamp)
                put("pinned", it.pinned)
                put("src", it.source)
            }
            arr.put(obj)
        }
        CryptoStore.encryptAndWriteBlob(context, FILE_REAL_CLIPBOARD, arr.toString())
    }
}
