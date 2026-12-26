package com.local.pureime.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.local.pureime.ui.ToolbarCatalog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class UserDictEntry(
    val word: String,
    val fullPy: String,
    val initials: String,
    val pySpaced: String,
    val freq: Int,
    val isCustom: Boolean
)

object CryptoStore {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "pure_ime_aes256_gcm_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private const val FILE_PHRASES = "private_phrases.enc"
    private const val FILE_BLACKLIST = "sensitive_blacklist.enc"
    private const val FILE_REPLACES = "voice_replaces.enc"
    private const val FILE_CUSTOM_PREDICTS = "custom_predicts.enc"
    private const val FILE_USER_FREQ = "user_word_freq.enc"
    private const val FILE_USER_BIGRAM = "user_bigram_freq.enc"
    private const val FILE_SETTINGS = "ime_settings.enc"
    private const val FILE_RECENT_EMOJIS = "recent_emojis.enc"
    private const val FILE_RECENT_SYMBOLS = "recent_symbols.enc"
    private const val FILE_USER_DICT = "user_custom_dict.enc"
    private const val FILE_CUSTOM_DICT_RAW = "user_custom_dict_raw.enc"

    // 内存缓存 + 批量加密落盘（彻底消除每次按键写磁盘导致的卡顿与耗电）
    private var cachedWordFreq: MutableMap<String, Int>? = null
    private var cachedBigrams: MutableMap<String, MutableMap<String, Int>>? = null
    private var cachedUserDict: MutableList<UserDictEntry>? = null
    @Volatile
    private var cachedSecretKey: SecretKey? = null
    @Volatile
    private var cachedSettings: ImeSettings? = null
    private var dirtyWordCount = 0
    private var dirtyBigramCount = 0
    private var dirtyUserDictCount = 0

    private fun getOrCreateKey(): SecretKey {
        cachedSecretKey?.let { return it }
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) {
            cachedSecretKey = existing
            return existing
        }

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey().also { cachedSecretKey = it }
    }

    fun encryptAndWriteBlob(context: Context, fileName: String, plainText: String) {
        synchronized(this) {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

            val payload = ByteArray(1 + iv.size + encrypted.size)
            payload[0] = iv.size.toByte()
            System.arraycopy(iv, 0, payload, 1, iv.size)
            System.arraycopy(encrypted, 0, payload, 1 + iv.size, encrypted.size)

            val target = File(context.filesDir, fileName)
            val tmp = File(context.filesDir, "$fileName.tmp")
            tmp.writeBytes(payload)
            if (!tmp.renameTo(target)) {
                target.writeBytes(payload)
                tmp.delete()
            }
        }
    }

    fun readAndDecryptBlob(context: Context, fileName: String): String? {
        synchronized(this) {
            val file = File(context.filesDir, fileName)
            if (!file.exists()) return null
            return try {
                val payload = file.readBytes()
                if (payload.size < 3) return null
                val ivLen = payload[0].toInt() and 0xFF
                if (payload.size <= 1 + ivLen) return null
                val iv = payload.copyOfRange(1, 1 + ivLen)
                val cipherText = payload.copyOfRange(1 + ivLen, payload.size)

                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
                String(cipher.doFinal(cipherText), Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }
    }

    fun deleteBlob(context: Context, fileName: String) {
        synchronized(this) {
            File(context.filesDir, fileName).delete()
            if (fileName == FILE_SETTINGS) cachedSettings = null
        }
    }

    data class ImeSettings(
        val voiceAutoStopOnSilence: Boolean = false,
        val enableVoiceReplaceRules: Boolean = false,
        val themeId: String = "obsidian",
        val decoyClipboardGuard: Boolean = true,
        val customDecoyText: String = "",
        val transSrcLang: String = "zh-CN",
        val transDstLang: String = "en",
        val toolbarIds: List<String> = ToolbarCatalog.DEFAULT_IDS,
        val traditionalInput: Boolean = false,
        val enableVoiceCscCorrection: Boolean = true,
        val voiceCscLiveUnderline: Boolean = true
    )

    fun loadSettings(context: Context): ImeSettings {
        cachedSettings?.let { return it }
        val json = readAndDecryptBlob(context, FILE_SETTINGS) ?: return ImeSettings().also { cachedSettings = it }
        return try {
            val obj = JSONObject(json)
            val tbArr = obj.optJSONArray("toolbarIds")
            val parsedToolbar = if (tbArr != null && tbArr.length() > 0) {
                val list = ArrayList<String>(tbArr.length())
                for (i in 0 until tbArr.length()) {
                    val item = tbArr.optString(i, "")
                    if (item.isNotEmpty()) list.add(item)
                }
                ToolbarCatalog.sanitize(list)
            } else {
                ToolbarCatalog.DEFAULT_IDS
            }
            ImeSettings(
                voiceAutoStopOnSilence = obj.optBoolean("voiceAutoStopOnSilence", false),
                enableVoiceReplaceRules = obj.optBoolean("enableVoiceReplaceRules", false),
                themeId = obj.optString("themeId", "obsidian"),
                decoyClipboardGuard = obj.optBoolean("decoyClipboardGuard", true),
                customDecoyText = obj.optString("customDecoyText", ""),
                transSrcLang = obj.optString("transSrcLang", "zh-CN"),
                transDstLang = obj.optString("transDstLang", "en"),
                toolbarIds = parsedToolbar,
                traditionalInput = obj.optBoolean("traditionalInput", false),
                enableVoiceCscCorrection = obj.optBoolean("enableVoiceCscCorrection", true),
                voiceCscLiveUnderline = obj.optBoolean("voiceCscLiveUnderline", true)
            ).also { cachedSettings = it }
        } catch (_: Exception) {
            ImeSettings().also { cachedSettings = it }
        }
    }

    fun updateSettingsCache(settings: ImeSettings) {
        cachedSettings = settings
    }

    fun saveSettings(context: Context, settings: ImeSettings) {
        cachedSettings = settings
        val tbArr = JSONArray()
        ToolbarCatalog.sanitize(settings.toolbarIds).forEach { tbArr.put(it) }
        val obj = JSONObject().apply {
            put("voiceAutoStopOnSilence", settings.voiceAutoStopOnSilence)
            put("enableVoiceReplaceRules", settings.enableVoiceReplaceRules)
            put("themeId", settings.themeId)
            put("decoyClipboardGuard", settings.decoyClipboardGuard)
            put("customDecoyText", settings.customDecoyText)
            put("transSrcLang", settings.transSrcLang)
            put("transDstLang", settings.transDstLang)
            put("toolbarIds", tbArr)
            put("traditionalInput", settings.traditionalInput)
            put("enableVoiceCscCorrection", settings.enableVoiceCscCorrection)
            put("voiceCscLiveUnderline", settings.voiceCscLiveUnderline)
        }
        encryptAndWriteBlob(context, FILE_SETTINGS, obj.toString())
    }

    fun loadRecentEmojis(context: Context): MutableList<String> {
        val json = readAndDecryptBlob(context, FILE_RECENT_EMOJIS) ?: return mutableListOf()
        return try {
            val arr = JSONArray(json)
            MutableList(arr.length()) { i -> arr.optString(i, "") }
                .filter { it.isNotEmpty() }
                .toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun recordRecentEmoji(context: Context, emoji: String) {
        if (emoji.isEmpty()) return
        val list = loadRecentEmojis(context)
        list.remove(emoji)
        list.add(0, emoji)
        val trimmed = if (list.size > 40) list.subList(0, 40) else list
        val arr = JSONArray()
        trimmed.forEach { arr.put(it) }
        encryptAndWriteBlob(context, FILE_RECENT_EMOJIS, arr.toString())
    }

    fun loadRecentSymbols(context: Context): MutableList<String> {
        val json = readAndDecryptBlob(context, FILE_RECENT_SYMBOLS) ?: return mutableListOf()
        return try {
            val arr = JSONArray(json)
            MutableList(arr.length()) { i -> arr.optString(i, "") }
                .filter { it.isNotEmpty() }
                .toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun recordRecentSymbol(context: Context, sym: String) {
        if (sym.isEmpty()) return
        val list = loadRecentSymbols(context)
        list.remove(sym)
        list.add(0, sym)
        val trimmed = if (list.size > 40) list.subList(0, 40) else list
        val arr = JSONArray()
        trimmed.forEach { arr.put(it) }
        encryptAndWriteBlob(context, FILE_RECENT_SYMBOLS, arr.toString())
    }

    fun loadPhrases(context: Context): MutableList<String> {
        val json = readAndDecryptBlob(context, FILE_PHRASES) ?: return mutableListOf()
        return try {
            val arr = JSONArray(json)
            MutableList(arr.length()) { i -> arr.optString(i, "") }
                .filter { it.isNotEmpty() }
                .toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun savePhrases(context: Context, phrases: List<String>) {
        val arr = JSONArray()
        phrases.filter { it.isNotEmpty() }.forEach { arr.put(it) }
        encryptAndWriteBlob(context, FILE_PHRASES, arr.toString())
    }

    fun loadBlacklist(context: Context): Set<String> {
        val json = readAndDecryptBlob(context, FILE_BLACKLIST)
            ?: return SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES
        return try {
            val arr = JSONArray(json)
            val result = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val pkg = arr.optString(i, "").trim()
                if (pkg.isNotEmpty()) result.add(pkg)
            }
            result
        } catch (_: Exception) {
            SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES
        }
    }

    fun saveBlacklist(context: Context, packages: Collection<String>) {
        val arr = JSONArray()
        packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { arr.put(it) }
        encryptAndWriteBlob(context, FILE_BLACKLIST, arr.toString())
    }

    fun loadVoiceReplacesRaw(context: Context): String {
        return readAndDecryptBlob(context, FILE_REPLACES) ?: ""
    }

    fun saveVoiceReplacesRaw(context: Context, rawText: String) {
        encryptAndWriteBlob(context, FILE_REPLACES, rawText.trim())
    }

    fun loadVoiceReplacePairs(context: Context): List<Pair<String, String>> {
        if (!loadSettings(context).enableVoiceReplaceRules) return emptyList()
        val raw = loadVoiceReplacesRaw(context)
        if (raw.isEmpty()) return emptyList()
        val list = ArrayList<Pair<String, String>>()
        for (line in raw.split("\n")) {
            val idx = line.indexOf('=')
            if (idx > 0 && idx < line.length - 1) {
                val from = line.substring(0, idx).trim()
                val to = line.substring(idx + 1).trim()
                if (from.isNotEmpty() && to.isNotEmpty()) {
                    list.add(from to to)
                }
            }
        }
        return list.sortedByDescending { it.first.length }
    }

    fun loadCustomPredictsRaw(context: Context): String {
        return readAndDecryptBlob(context, FILE_CUSTOM_PREDICTS) ?: ""
    }

    fun saveCustomPredictsRaw(context: Context, rawText: String) {
        encryptAndWriteBlob(context, FILE_CUSTOM_PREDICTS, rawText.trim())
    }

    fun loadCustomPredictMap(context: Context): Map<String, List<String>> {
        val raw = loadCustomPredictsRaw(context)
        if (raw.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, List<String>>()
        for (line in raw.split("\n")) {
            val idx = line.indexOf('=')
            if (idx > 0 && idx < line.length - 1) {
                val prev = line.substring(0, idx).trim()
                val nexts = line.substring(idx + 1)
                    .split(",", "，", " ")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (prev.isNotEmpty() && nexts.isNotEmpty()) {
                    map[prev] = nexts
                }
            }
        }
        return map
    }

    fun loadUserWordFreq(context: Context): MutableMap<String, Int> {
        synchronized(this) {
            cachedWordFreq?.let { return HashMap(it) }
            val json = readAndDecryptBlob(context, FILE_USER_FREQ)
            val map = HashMap<String, Int>()
            if (json != null) {
                try {
                    val obj = JSONObject(json)
                    val keys = obj.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        map[k] = obj.optInt(k, 1)
                    }
                } catch (_: Exception) {
                }
            }
            cachedWordFreq = map
            return HashMap(map)
        }
    }

    fun recordUserWord(context: Context, word: String) {
        if (word.isEmpty() || word.length > 12) return
        synchronized(this) {
            val map = cachedWordFreq ?: loadUserWordFreq(context).also { cachedWordFreq = it }
            map[word] = (map[word] ?: 0) + 1
            if (map.size > 3000) {
                val kept = map.entries.sortedByDescending { it.value }.take(2200)
                map.clear()
                kept.forEach { map[it.key] = it.value }
            }
            dirtyWordCount++
            if (dirtyWordCount >= 8) {
                flushWordFreqLocked(context)
            }
        }
    }

    private fun flushWordFreqLocked(context: Context) {
        val map = cachedWordFreq ?: return
        if (dirtyWordCount <= 0) return
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        encryptAndWriteBlob(context, FILE_USER_FREQ, obj.toString())
        dirtyWordCount = 0
    }

    fun loadUserBigrams(context: Context): MutableMap<String, MutableMap<String, Int>> {
        synchronized(this) {
            cachedBigrams?.let { cached ->
                val copy = HashMap<String, MutableMap<String, Int>>(cached.size)
                cached.forEach { (k, v) -> copy[k] = HashMap(v) }
                return copy
            }
            val json = readAndDecryptBlob(context, FILE_USER_BIGRAM)
            val map = HashMap<String, MutableMap<String, Int>>()
            if (json != null) {
                try {
                    val root = JSONObject(json)
                    val keys = root.keys()
                    while (keys.hasNext()) {
                        val prev = keys.next()
                        val inner = root.optJSONObject(prev)
                        if (inner != null) {
                            val innerMap = HashMap<String, Int>()
                            val nKeys = inner.keys()
                            while (nKeys.hasNext()) {
                                val nxt = nKeys.next()
                                innerMap[nxt] = inner.optInt(nxt, 1)
                            }
                            map[prev] = innerMap
                        }
                    }
                } catch (_: Exception) {
                }
            }
            cachedBigrams = map
            val copy = HashMap<String, MutableMap<String, Int>>(map.size)
            map.forEach { (k, v) -> copy[k] = HashMap(v) }
            return copy
        }
    }

    fun recordUserBigram(context: Context, prev: String, next: String) {
        if (prev.isEmpty() || next.isEmpty() || prev.length > 8 || next.length > 10) return
        synchronized(this) {
            val map = cachedBigrams ?: loadUserBigrams(context).also { cachedBigrams = it }
            val inner = map.getOrPut(prev) { HashMap() }
            inner[next] = (inner[next] ?: 0) + 1
            if (inner.size > 40) {
                val kept = inner.entries.sortedByDescending { it.value }.take(30)
                inner.clear()
                kept.forEach { inner[it.key] = it.value }
            }
            if (map.size > 1200) {
                val kept = map.entries.sortedByDescending { e -> e.value.values.maxOrNull() ?: 0 }.take(900)
                map.clear()
                kept.forEach { map[it.key] = it.value }
            }
            dirtyBigramCount++
            if (dirtyBigramCount >= 8) {
                flushBigramsLocked(context)
            }
        }
    }

    private fun flushBigramsLocked(context: Context) {
        val map = cachedBigrams ?: return
        if (dirtyBigramCount <= 0) return
        val root = JSONObject()
        for ((p, m) in map.entries) {
            val obj = JSONObject()
            m.forEach { (n, c) -> obj.put(n, c) }
            root.put(p, obj)
        }
        encryptAndWriteBlob(context, FILE_USER_BIGRAM, root.toString())
        dirtyBigramCount = 0
    }

    // ==================== 个人词库 + 自动组词/造词（AES-256-GCM 加密存储） ====================

    fun loadUserDictEntries(context: Context): List<UserDictEntry> {
        synchronized(this) {
            cachedUserDict?.let { return ArrayList(it) }
            val json = readAndDecryptBlob(context, FILE_USER_DICT)
            val list = ArrayList<UserDictEntry>()
            if (json != null) {
                try {
                    val arr = JSONArray(json)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i)
                        if (o != null) {
                            val word = o.optString("w", "")
                            val fullPy = o.optString("fp", "")
                            val initials = o.optString("in", "")
                            val pySpaced = o.optString("ps", "")
                            if (word.isNotEmpty() && fullPy.isNotEmpty()) {
                                list.add(
                                    UserDictEntry(
                                        word = word,
                                        fullPy = fullPy,
                                        initials = initials,
                                        pySpaced = pySpaced,
                                        freq = o.optInt("f", 1),
                                        isCustom = o.optBoolean("c", false)
                                    )
                                )
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
            cachedUserDict = list
            return ArrayList(list)
        }
    }

    fun learnAutoPhrase(context: Context, word: String, pyTokens: List<String>) {
        if (word.length !in 2..10 || pyTokens.size != word.length) return
        val cleanTokens = pyTokens.map { it.lowercase().filter { c -> c in 'a'..'z' } }.filter { it.isNotEmpty() }
        if (cleanTokens.size != word.length) return
        val fullPy = cleanTokens.joinToString("")
        val initials = cleanTokens.joinToString("") { it.take(1) }
        val pySpaced = cleanTokens.joinToString(" ")
        synchronized(this) {
            val list = cachedUserDict ?: loadUserDictEntries(context).toMutableList().also { cachedUserDict = it }
            val idx = list.indexOfFirst { it.word == word && it.fullPy == fullPy }
            if (idx >= 0) {
                val old = list[idx]
                list[idx] = old.copy(freq = old.freq + 1)
            } else {
                list.add(
                    UserDictEntry(
                        word = word,
                        fullPy = fullPy,
                        initials = initials,
                        pySpaced = pySpaced,
                        freq = 2,
                        isCustom = false
                    )
                )
            }
            // 控制自动造词上限（自定义词条永久保留，自动学习词保留前 800 条）
            val customEntries = list.filter { it.isCustom }
            val autoEntries = list.filterNot { it.isCustom }
            if (autoEntries.size > 900) {
                list.clear()
                list.addAll(customEntries)
                list.addAll(autoEntries.sortedByDescending { it.freq }.take(750))
            }
            dirtyUserDictCount++
            if (dirtyUserDictCount >= 4) {
                flushUserDictLocked(context)
            }
        }
    }

    fun loadCustomDictRaw(context: Context): String {
        return readAndDecryptBlob(context, FILE_CUSTOM_DICT_RAW) ?: ""
    }

    fun saveCustomDictRaw(
        context: Context,
        rawText: String,
        pinyinResolver: (String) -> List<String>?
    ): Int {
        val cleanedRaw = rawText.trim()
        encryptAndWriteBlob(context, FILE_CUSTOM_DICT_RAW, cleanedRaw)

        val customEntries = ArrayList<UserDictEntry>()
        for (line in cleanedRaw.split("\n")) {
            val s = line.trim()
            if (s.isEmpty() || s.startsWith("#")) continue
            val eqIdx = s.indexOf('=')
            val word: String
            val tokens: List<String>?
            if (eqIdx > 0 && eqIdx < s.length - 1) {
                word = s.substring(0, eqIdx).trim()
                val pyPart = s.substring(eqIdx + 1).trim().lowercase()
                val rawParts = pyPart.split(Regex("[\\s']+")).map { it.filter { c -> c in 'a'..'z' } }.filter { it.isNotEmpty() }
                tokens = if (rawParts.size == word.length) {
                    rawParts
                } else {
                    val flat = pyPart.filter { it in 'a'..'z' }
                    if (flat.isNotEmpty()) listOf(flat) else pinyinResolver(word)
                }
            } else {
                word = s
                tokens = pinyinResolver(word)
            }
            if (word.isEmpty() || word.length > 16 || tokens.isNullOrEmpty()) continue
            val fullPy = tokens.joinToString("")
            val initials = if (tokens.size == word.length) {
                tokens.joinToString("") { it.take(1) }
            } else {
                fullPy.take(minOf(4, fullPy.length))
            }
            val pySpaced = tokens.joinToString(" ")
            if (fullPy.isNotEmpty()) {
                customEntries.add(
                    UserDictEntry(
                        word = word,
                        fullPy = fullPy,
                        initials = initials,
                        pySpaced = pySpaced,
                        freq = 100,
                        isCustom = true
                    )
                )
            }
        }

        synchronized(this) {
            val existingAuto = (cachedUserDict ?: loadUserDictEntries(context)).filterNot { it.isCustom }
            val merged = ArrayList<UserDictEntry>(customEntries.size + existingAuto.size)
            merged.addAll(customEntries)
            merged.addAll(existingAuto)
            cachedUserDict = merged
            dirtyUserDictCount = 1
            flushUserDictLocked(context)
        }
        return customEntries.size
    }

    private fun flushUserDictLocked(context: Context) {
        val list = cachedUserDict ?: return
        if (dirtyUserDictCount <= 0) return
        val arr = JSONArray()
        for (e in list) {
            val obj = JSONObject().apply {
                put("w", e.word)
                put("fp", e.fullPy)
                put("in", e.initials)
                put("ps", e.pySpaced)
                put("f", e.freq)
                put("c", e.isCustom)
            }
            arr.put(obj)
        }
        encryptAndWriteBlob(context, FILE_USER_DICT, arr.toString())
        dirtyUserDictCount = 0
    }

    fun flushPendingLearning(context: Context) {
        synchronized(this) {
            flushWordFreqLocked(context)
            flushBigramsLocked(context)
            flushUserDictLocked(context)
        }
    }

    fun clearAllLearning(context: Context) {
        synchronized(this) {
            File(context.filesDir, FILE_USER_FREQ).delete()
            File(context.filesDir, FILE_USER_BIGRAM).delete()
            cachedWordFreq = HashMap()
            cachedBigrams = HashMap()
            dirtyWordCount = 0
            dirtyBigramCount = 0
            // 仅清除自动造词，保留用户手动配置的自定义词库
            val customs = (cachedUserDict ?: loadUserDictEntries(context)).filter { it.isCustom }.toMutableList()
            cachedUserDict = customs
            dirtyUserDictCount = 1
            flushUserDictLocked(context)
        }
    }
}
