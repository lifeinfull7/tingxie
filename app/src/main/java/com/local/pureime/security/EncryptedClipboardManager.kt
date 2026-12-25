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
    private val diskWriteLock = Any()
    @Volatile
    private var cachedHistory: List<VaultClipItem>? = null
    private var lastAssignedId = 0L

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
            val clip = ClipData.newPlainText("placeholder", decoy)
            clip.description.extras = PersistableBundle().apply {
                putBoolean(EXTRA_IS_SENSITIVE, true)
            }
            cm.setPrimaryClip(clip)
        } catch (_: Exception) {
        }
        return decoy
    }

    private fun nextUniqueIdLocked(existing: List<VaultClipItem>): Long {
        var maxId = lastAssignedId
        for (it in existing) {
            if (it.id > maxId) maxId = it.id
        }
        val now = System.currentTimeMillis()
        val next = if (now > maxId) now else maxId + 1L
        lastAssignedId = next
        return next
    }

    private fun repairDuplicateIdsLocked(items: List<VaultClipItem>): Pair<List<VaultClipItem>, Boolean> {
        var maxId = maxOf(lastAssignedId, items.maxOfOrNull { it.id } ?: 0L)
        val seenIds = HashSet<Long>(items.size)
        var repaired = false
        val out = ArrayList<VaultClipItem>(items.size)
        for (item in items) {
            if (item.id <= 0L || !seenIds.add(item.id)) {
                maxId++
                seenIds.add(maxId)
                out.add(item.copy(id = maxId))
                repaired = true
            } else {
                out.add(item)
            }
        }
        lastAssignedId = maxId
        return out to repaired
    }

    private fun normalizeHistory(items: List<VaultClipItem>): List<VaultClipItem> {
        val pinned = items.filter { it.pinned }.sortedByDescending { it.timestamp }
        val normal = items.filterNot { it.pinned }.sortedByDescending { it.timestamp }
            .take(maxOf(0, MAX_HISTORY - pinned.size))
        return (pinned + normal).take(MAX_HISTORY)
    }

    /**
     * 立即在内存中插入剪贴板条目并返回最新快照（<0.1ms，供主线程复制/剪切零卡顿响应）。
     * 使用严格递增唯一 ID，避免同毫秒或旧数据 ID 冲突导致置顶联动两条记录。
     */
    fun saveToVaultMemoryImmediate(
        context: Context,
        realText: String,
        source: String
    ): List<VaultClipItem> {
        if (realText.isEmpty()) return loadHistory(context)
        synchronized(this) {
            val list = loadHistoryLocked(context).first.toMutableList()
            val existing = list.firstOrNull { it.text == realText }
            val keepPinned = existing?.pinned ?: false
            list.removeAll { it.text == realText }
            val now = System.currentTimeMillis()
            val uniqueId = nextUniqueIdLocked(list)
            list.add(
                0,
                VaultClipItem(
                    id = uniqueId,
                    text = realText,
                    timestamp = now,
                    pinned = keepPinned,
                    source = source
                )
            )
            return normalizeHistory(list).also { cachedHistory = it }
        }
    }

    /**
     * 始终写入锁内的最新内存快照 cachedHistory，避免清空与新复制并发时旧的空快照覆盖新内容。
     */
    fun persistHistoryToDisk(context: Context, snapshot: List<VaultClipItem>? = null) {
        synchronized(diskWriteLock) {
            val latest = synchronized(this) { cachedHistory ?: snapshot } ?: return
            writeListToDisk(context, latest)
        }
    }

    fun saveToVault(
        context: Context,
        realText: String,
        source: String,
        writeDecoyToSystem: Boolean = true
    ): String {
        if (realText.isNotEmpty()) {
            val updated = saveToVaultMemoryImmediate(context, realText, source)
            persistHistoryToDisk(context, updated)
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

    private fun loadHistoryLocked(context: Context): Pair<List<VaultClipItem>, Boolean> {
        cachedHistory?.let { return it to false }
        val json = CryptoStore.readAndDecryptBlob(context, FILE_REAL_CLIPBOARD)
            ?: return emptyList<VaultClipItem>().also { cachedHistory = it } to false
        var repairedOnDisk = false
        val parsed = try {
            val arr = JSONArray(json)
            val result = ArrayList<VaultClipItem>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val text = obj.optString("text", "")
                if (text.isEmpty()) continue
                result.add(
                    VaultClipItem(
                        id = obj.optLong("id", 0L),
                        text = text,
                        timestamp = obj.optLong("ts", 0L),
                        pinned = obj.optBoolean("pinned", false),
                        source = obj.optString("src", "安全复制")
                    )
                )
            }
            val (uniqueItems, repaired) = repairDuplicateIdsLocked(result)
            repairedOnDisk = repaired
            normalizeHistory(uniqueItems)
        } catch (_: Exception) {
            emptyList()
        }
        cachedHistory = parsed
        return parsed to repairedOnDisk
    }

    fun loadHistory(context: Context): List<VaultClipItem> {
        cachedHistory?.let { return it }
        val (loaded, repairedOnDisk) = synchronized(this) {
            loadHistoryLocked(context)
        }
        if (repairedOnDisk) {
            persistHistoryToDisk(context, loaded)
        }
        return loaded
    }

    fun togglePinMemoryImmediate(
        context: Context,
        id: Long,
        targetText: String? = null
    ): List<VaultClipItem> {
        synchronized(this) {
            var toggled = false
            val updated = normalizeHistory(loadHistoryLocked(context).first.map { item ->
                val matched = !toggled && item.id == id && (targetText == null || item.text == targetText)
                if (matched) {
                    toggled = true
                    item.copy(pinned = !item.pinned)
                } else {
                    item
                }
            })
            cachedHistory = updated
            return updated
        }
    }

    fun deleteItemMemoryImmediate(context: Context, id: Long): List<VaultClipItem> {
        synchronized(this) {
            val updated = normalizeHistory(loadHistoryLocked(context).first.filterNot { it.id == id })
            cachedHistory = updated
            return updated
        }
    }

    fun clearUnpinnedMemoryImmediate(context: Context): List<VaultClipItem> {
        synchronized(this) {
            val kept = normalizeHistory(loadHistoryLocked(context).first.filter { it.pinned })
            cachedHistory = kept
            return kept
        }
    }

    fun togglePin(context: Context, id: Long, targetText: String? = null) {
        persistHistoryToDisk(context, togglePinMemoryImmediate(context, id, targetText))
    }

    fun deleteItem(context: Context, id: Long) {
        persistHistoryToDisk(context, deleteItemMemoryImmediate(context, id))
    }

    fun clearUnpinned(context: Context) {
        persistHistoryToDisk(context, clearUnpinnedMemoryImmediate(context))
    }

    fun clearAll(context: Context) {
        synchronized(this) {
            cachedHistory = emptyList()
        }
        synchronized(diskWriteLock) {
            CryptoStore.deleteBlob(context, FILE_REAL_CLIPBOARD)
        }
    }

    fun countItems(context: Context): Int = loadHistory(context).size

    private fun writeListToDisk(context: Context, combined: List<VaultClipItem>) {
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
