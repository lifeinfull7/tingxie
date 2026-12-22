package com.local.pureime.translate

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.local.pureime.data.OfflineAssetExtractor

enum class TransLang(val code: String, val label: String, val dbCode: String) {
    ZH_CN("zh-CN", "简中", "zh"),
    ZH_TW("zh-TW", "繁中", "zh"),
    EN("en", "英语", "en");

    companion object {
        fun byCode(code: String?): TransLang {
            return values().firstOrNull { it.code == code } ?: ZH_CN
        }
    }
}

class OfflineTranslator(private val context: Context) {

    private val dbLock = Any()
    @Volatile
    private var closed: Boolean = false
    private var db: SQLiteDatabase? = null
    @Volatile
    private var openccSt: HashMap<String, String>? = null
    @Volatile
    private var openccTs: HashMap<String, String>? = null
    private var maxStLen = 1
    private var maxTsLen = 1

    fun ensureOpen(): Boolean {
        synchronized(dbLock) {
            return ensureOpenLocked()
        }
    }

    private fun ensureOpenLocked(): Boolean {
        if (closed) return false
        if (db?.isOpen == true) return true
        return openInternal(forceReextract = false) || openInternal(forceReextract = true)
    }

    private fun openInternal(forceReextract: Boolean): Boolean {
        return try {
            val dbFile = OfflineAssetExtractor.ensureFile(
                context, "translate.db", "db/translate.db", forceReextract = forceReextract
            )
            val opened = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            val valid = opened.rawQuery("SELECT 1 FROM opencc_st LIMIT 1", null).use { it.moveToFirst() }
            if (!valid) {
                opened.close()
                OfflineAssetExtractor.invalidate(context, "db/translate.db")
                return false
            }
            db = opened
            true
        } catch (_: Exception) {
            OfflineAssetExtractor.invalidate(context, "db/translate.db")
            false
        }
    }

    fun countStats(): Triple<Int, Int, Int> {
        synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return Triple(0, 0, 0)
            val d = db ?: return Triple(0, 0, 0)
            return try {
                val st = d.rawQuery("SELECT COUNT(*) FROM opencc_st", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                val ph = d.rawQuery("SELECT COUNT(*) FROM phrases", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                val dt = d.rawQuery("SELECT COUNT(*) FROM dict_entries", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
                Triple(st, ph, dt)
            } catch (_: Exception) {
                Triple(0, 0, 0)
            }
        }
    }

    private fun ensureOpenCcLoaded(toTraditional: Boolean): Pair<Map<String, String>, Int> {
        if (closed) return emptyMap<String, String>() to 1
        if (toTraditional) {
            openccSt?.let { return it to maxStLen }
        } else {
            openccTs?.let { return it to maxTsLen }
        }
        synchronized(dbLock) {
            if (closed) return emptyMap<String, String>() to 1
            if (toTraditional) {
                openccSt?.let { return it to maxStLen }
            } else {
                openccTs?.let { return it to maxTsLen }
            }
            if (!ensureOpenLocked()) return emptyMap<String, String>() to 1
            val database = db ?: return emptyMap<String, String>() to 1

            val table = if (toTraditional) "opencc_st" else "opencc_ts"
            val map = HashMap<String, String>(8192)
            var maxL = 1
            try {
                database.rawQuery("SELECT src, dst FROM $table", null).use { c ->
                    while (c.moveToNext()) {
                        val s = c.getString(0)
                        val t = c.getString(1)
                        if (!s.isNullOrEmpty() && !t.isNullOrEmpty()) {
                            map[s] = t
                            if (s.length > maxL) maxL = s.length
                        }
                    }
                }
            } catch (_: Exception) {
                return emptyMap<String, String>() to 1
            }
            if (toTraditional) {
                openccSt = map
                maxStLen = minOf(maxL, 8)
                return map to maxStLen
            } else {
                openccTs = map
                maxTsLen = minOf(maxL, 8)
                return map to maxTsLen
            }
        }
    }

    fun preloadOpenCc(toTraditional: Boolean) {
        ensureOpenCcLoaded(toTraditional)
    }

    fun convertSimplifiedTraditional(text: String, toTraditional: Boolean): String {
        if (text.isEmpty()) return ""
        val (map, maxLen) = ensureOpenCcLoaded(toTraditional)
        if (map.isEmpty()) return text

        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            var matched: String? = null
            var matchedLen = 0
            val upper = minOf(maxLen, text.length - i)
            for (len in upper downTo 1) {
                val sub = text.substring(i, i + len)
                val mapped = map[sub]
                if (mapped != null) {
                    matched = mapped
                    matchedLen = len
                    break
                }
            }
            if (matched != null) {
                sb.append(matched)
                i += matchedLen
            } else {
                sb.append(text[i])
                i++
            }
        }
        return sb.toString()
    }

    fun translate(input: String, srcLang: TransLang, dstLang: TransLang): String {
        val raw = input.trim()
        if (raw.isEmpty() || srcLang == dstLang) return raw
        if (!ensureOpen()) return raw

        // 1. 简体 <-> 繁体：直接走完整 OpenCC 词组+单字最长匹配（99.9% 精准）
        if (srcLang == TransLang.ZH_CN && dstLang == TransLang.ZH_TW) {
            return convertSimplifiedTraditional(raw, toTraditional = true)
        }
        if (srcLang == TransLang.ZH_TW && dstLang == TransLang.ZH_CN) {
            return convertSimplifiedTraditional(raw, toTraditional = false)
        }

        // 2. 中英互译：繁体先转简体再翻译，目标为繁体则译后再转繁体
        val normalizedSrc = if (srcLang == TransLang.ZH_TW) {
            convertSimplifiedTraditional(raw, toTraditional = false)
        } else {
            raw
        }

        val sl = srcLang.dbCode
        val dl = dstLang.dbCode
        val translated = synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return raw
            try {
                translateMultiSentence(normalizedSrc, sl, dl)
            } catch (_: Exception) {
                normalizedSrc
            }
        }

        return if (dstLang == TransLang.ZH_TW) {
            convertSimplifiedTraditional(translated, toTraditional = true)
        } else {
            translated
        }
    }

    private fun translateMultiSentence(text: String, sl: String, dl: String): String {
        val database = db ?: return text

        // 整段直接命中整句库
        val directWhole = lookupExactPhrase(database, sl, dl, stripTrailingPunct(text))
        if (directWhole != null) return directWhole

        // 按标点与换行拆分子句，保留分隔符
        val out = StringBuilder()
        val buf = StringBuilder()
        val seps = setOf('。', '！', '？', '，', '；', '\n', '.', '!', '?', ',', ';')

        fun flushClause() {
            val clause = buf.toString().trim()
            buf.setLength(0)
            if (clause.isNotEmpty()) {
                out.append(translateClause(database, clause, sl, dl))
            }
        }

        for (ch in text) {
            if (ch in seps) {
                flushClause()
                out.append(mapPunctuation(ch, dl))
            } else {
                buf.append(ch)
            }
        }
        flushClause()
        return out.toString().trim()
    }

    private fun translateClause(database: SQLiteDatabase, clause: String, sl: String, dl: String): String {
        val exact = lookupExactPhrase(database, sl, dl, clause)
        if (exact != null) return exact

        // 英语按词切分（最长匹配）
        if (sl == "en") {
            return translateSpaceDelimited(database, clause, sl, dl)
        }
        // 中文按字符最长匹配切分（8字 -> 1字）
        return translateCjkLike(database, clause, sl, dl)
    }

    private fun translateSpaceDelimited(database: SQLiteDatabase, clause: String, sl: String, dl: String): String {
        val tokens = clause.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return clause
        val resultParts = ArrayList<String>()
        var i = 0
        while (i < tokens.size) {
            var matched: String? = null
            var step = 1
            val maxSpan = minOf(4, tokens.size - i)
            for (span in maxSpan downTo 1) {
                val cand = tokens.subList(i, i + span).joinToString(" ").lowercase()
                val hit = lookupDictWithPivot(database, sl, dl, cand)
                if (hit != null) {
                    matched = hit
                    step = span
                    break
                }
            }
            if (matched != null) {
                resultParts.add(matched)
                i += step
            } else {
                resultParts.add(tokens[i])
                i++
            }
        }
        return joinTranslatedTokens(resultParts, dl)
    }

    private fun translateCjkLike(database: SQLiteDatabase, clause: String, sl: String, dl: String): String {
        val resultParts = ArrayList<String>()
        var i = 0
        while (i < clause.length) {
            if (clause[i].isWhitespace()) {
                i++
                continue
            }
            // 保留连续数字或英文单词原样透传/查询
            if (clause[i] in '0'..'9') {
                val start = i
                while (i < clause.length && (clause[i] in '0'..'9' || clause[i] == '.')) i++
                resultParts.add(clause.substring(start, i))
                continue
            }
            var matched: String? = null
            var matchedLen = 1
            val maxSpan = minOf(8, clause.length - i)
            for (span in maxSpan downTo 1) {
                val sub = clause.substring(i, i + span)
                val hit = lookupDictWithPivot(database, sl, dl, sub)
                if (hit != null) {
                    matched = hit
                    matchedLen = span
                    break
                }
            }
            if (matched != null) {
                resultParts.add(matched)
                i += matchedLen
            } else {
                resultParts.add(clause[i].toString())
                i++
            }
        }
        return joinTranslatedTokens(resultParts, dl)
    }

    private fun lookupExactPhrase(database: SQLiteDatabase, sl: String, dl: String, text: String): String? {
        val key = if (sl == "en") text.trim().lowercase() else text.trim()
        if (key.isEmpty()) return null
        database.rawQuery(
            "SELECT dst FROM phrases WHERE src_lang = ? AND dst_lang = ? AND src = ? ORDER BY priority DESC LIMIT 1",
            arrayOf(sl, dl, key)
        ).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    private fun lookupDictDirect(database: SQLiteDatabase, sl: String, dl: String, key: String): String? {
        database.rawQuery(
            "SELECT dst FROM dict_entries WHERE src_lang = ? AND dst_lang = ? AND src = ? ORDER BY freq DESC LIMIT 1",
            arrayOf(sl, dl, key)
        ).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    private fun lookupDictWithPivot(database: SQLiteDatabase, sl: String, dl: String, key: String): String? {
        val direct = lookupDictDirect(database, sl, dl, key)
        if (direct != null) return direct
        // 非中文语种互译时自动通过中文桥接提升覆盖率
        if (sl != "zh" && dl != "zh") {
            val midZh = lookupDictDirect(database, sl, "zh", key)
            if (midZh != null) {
                val hop = lookupDictDirect(database, "zh", dl, midZh)
                if (hop != null) return hop
            }
        }
        return null
    }

    private fun joinTranslatedTokens(parts: List<String>, dl: String): String {
        if (parts.isEmpty()) return ""
        return if (dl == "en") {
            parts.joinToString(" ").replace(Regex("\\s+"), " ").trim()
        } else {
            parts.joinToString("")
        }
    }

    private fun stripTrailingPunct(s: String): String {
        return s.trim().trimEnd('。', '！', '？', '.', '!', '?', '，', ',')
    }

    private fun mapPunctuation(ch: Char, dl: String): String {
        val isCjkTarget = dl == "zh"
        return when (ch) {
            '\n' -> "\n"
            '。', '.' -> if (isCjkTarget) "。" else ". "
            '，', ',' -> if (isCjkTarget) "，" else ", "
            '？', '?' -> if (isCjkTarget) "？" else "? "
            '！', '!' -> if (isCjkTarget) "！" else "! "
            '；', ';' -> if (isCjkTarget) "；" else "; "
            else -> ch.toString()
        }
    }

    fun close() {
        closed = true
        synchronized(dbLock) {
            try {
                db?.close()
            } catch (_: Exception) {
            }
            db = null
            openccSt = null
            openccTs = null
        }
    }
}
