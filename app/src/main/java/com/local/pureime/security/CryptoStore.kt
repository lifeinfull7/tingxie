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

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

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
        return generator.generateKey()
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
        val traditionalInput: Boolean = false
    )

    fun loadSettings(context: Context): ImeSettings {
        val json = readAndDecryptBlob(context, FILE_SETTINGS) ?: return ImeSettings()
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
                traditionalInput = obj.optBoolean("traditionalInput", false)
            )
        } catch (_: Exception) {
            ImeSettings()
        }
    }

    fun saveSettings(context: Context, settings: ImeSettings) {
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
        val json = readAndDecryptBlob(context, FILE_USER_FREQ) ?: return HashMap()
        return try {
            val obj = JSONObject(json)
            val map = HashMap<String, Int>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.optInt(k, 1)
            }
            map
        } catch (_: Exception) {
            HashMap()
        }
    }

    fun recordUserWord(context: Context, word: String) {
        if (word.isEmpty() || word.length > 12) return
        val map = loadUserWordFreq(context)
        map[word] = (map[word] ?: 0) + 1
        val trimmed = if (map.size > 2000) {
            map.entries.sortedByDescending { it.value }.take(1500).associate { it.key to it.value }
        } else {
            map
        }
        val obj = JSONObject()
        trimmed.forEach { (k, v) -> obj.put(k, v) }
        encryptAndWriteBlob(context, FILE_USER_FREQ, obj.toString())
    }

    fun loadUserBigrams(context: Context): MutableMap<String, MutableMap<String, Int>> {
        val json = readAndDecryptBlob(context, FILE_USER_BIGRAM) ?: return HashMap()
        return try {
            val root = JSONObject(json)
            val map = HashMap<String, MutableMap<String, Int>>()
            val keys = root.keys()
            while (keys.hasNext()) {
                val prev = keys.next()
                val inner = root.optJSONObject(prev) ?: continue
                val innerMap = HashMap<String, Int>()
                val nKeys = inner.keys()
                while (nKeys.hasNext()) {
                    val nxt = nKeys.next()
                    innerMap[nxt] = inner.optInt(nxt, 1)
                }
                map[prev] = innerMap
            }
            map
        } catch (_: Exception) {
            HashMap()
        }
    }

    fun recordUserBigram(context: Context, prev: String, next: String) {
        if (prev.isEmpty() || next.isEmpty() || prev.length > 8 || next.length > 10) return
        val map = loadUserBigrams(context)
        val inner = map.getOrPut(prev) { HashMap() }
        inner[next] = (inner[next] ?: 0) + 1
        if (inner.size > 40) {
            val kept = inner.entries.sortedByDescending { it.value }.take(30)
            inner.clear()
            kept.forEach { inner[it.key] = it.value }
        }
        val root = JSONObject()
        val entries = if (map.size > 800) map.entries.take(600) else map.entries
        for ((p, m) in entries) {
            val obj = JSONObject()
            m.forEach { (n, c) -> obj.put(n, c) }
            root.put(p, obj)
        }
        encryptAndWriteBlob(context, FILE_USER_BIGRAM, root.toString())
    }

    fun clearAllLearning(context: Context) {
        synchronized(this) {
            File(context.filesDir, FILE_USER_FREQ).delete()
            File(context.filesDir, FILE_USER_BIGRAM).delete()
        }
    }
}
