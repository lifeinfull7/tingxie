package com.local.pureime.pinyin

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.security.CryptoStore

data class PinyinCandidate(
    val text: String,
    val consumedLen: Int,
    val score: Long
)

class PinyinEngine(private val context: Context) {

    private var db: SQLiteDatabase? = null
    @Volatile
    private var userFreqCache: Map<String, Int> = emptyMap()
    @Volatile
    var lastError: String? = null
        private set

    @Synchronized
    fun ensureOpen(): Boolean {
        if (db?.isOpen == true) return true
        return openInternal(forceReextract = false) || openInternal(forceReextract = true)
    }

    private fun openInternal(forceReextract: Boolean): Boolean {
        return try {
            val dbFile = OfflineAssetExtractor.ensureFile(
                context, "pinyin.db", "db/pinyin.db", forceReextract = forceReextract
            )
            val opened = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            val valid = opened.rawQuery("SELECT 1 FROM words LIMIT 1", null).use { it.moveToFirst() }
            if (!valid) {
                opened.close()
                OfflineAssetExtractor.invalidate(context, "db/pinyin.db")
                lastError = "pinyin.db 词表为空"
                return false
            }
            db = opened
            lastError = null
            reloadUserFreq()
            true
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            OfflineAssetExtractor.invalidate(context, "db/pinyin.db")
            false
        }
    }

    fun reloadUserFreq() {
        userFreqCache = CryptoStore.loadUserWordFreq(context)
    }

    fun countWords(): Int {
        if (!ensureOpen()) return 0
        val database = db ?: return 0
        return try {
            database.rawQuery("SELECT COUNT(*) FROM words", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        } catch (_: Exception) {
            0
        }
    }

    fun query(rawInput: String, limit: Int = 60): List<PinyinCandidate> {
        val input = rawInput.lowercase().filter { it in 'a'..'z' }
        if (input.isEmpty() || !ensureOpen()) return emptyList()
        val database = db ?: return emptyList()

        val bestMap = LinkedHashMap<String, PinyinCandidate>()

        fun putCandidate(word: String, consumed: Int, baseScore: Long) {
            val userBoost = (userFreqCache[word] ?: 0).toLong() * 50000L
            val total = baseScore + userBoost
            val prev = bestMap[word]
            if (prev == null || total > prev.score) {
                bestMap[word] = PinyinCandidate(word, consumed, total)
            }
        }

        // 1. 精确全拼匹配（O(logN) 毫秒级，如 a->啊, zenmele->怎么了, nihao->你好）
        database.rawQuery(
            "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT 40",
            arrayOf(input)
        ).use { c ->
            while (c.moveToNext()) {
                val w = c.getString(0)
                val f = c.getLong(1)
                putCandidate(w, input.length, 5_000_000_000L + f * 10L)
            }
        }

        // 2. 精确简拼匹配（单字母如 z->在/这/中；双字母如 zh/zd；多字母如 zml/wsm，严格命中索引 <1ms）
        database.rawQuery(
            "SELECT word, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT 60",
            arrayOf(input)
        ).use { c ->
            while (c.moveToNext()) {
                val w = c.getString(0)
                val f = c.getLong(1)
                putCandidate(w, input.length, 3_000_000_000L + f * 8L)
            }
        }

        // 2.5 混合声母简拼匹配（如 zhd -> zd 知道/真的；shm -> sm 什么）
        if (input.length >= 3 && (input.contains("zh") || input.contains("ch") || input.contains("sh"))) {
            val collapsed = collapseRetroflex(input)
            if (collapsed != input && collapsed.length >= 2) {
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT 35",
                    arrayOf(collapsed)
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0)
                        val f = c.getLong(1)
                        putCandidate(w, input.length, 2_400_000_000L + f * 6L)
                    }
                }
            }
        }

        // 3. 当精确全拼+简拼候选不足 20 条时，再做前缀区间扫描（避免 1~2 字母扫数万行导致卡顿）
        val upperBound = nextPrefix(input)
        if (input.length >= 2 && bestMap.size < 20 && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE full_py >= ? AND full_py < ? ORDER BY freq DESC LIMIT 30",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 1_500_000_000L + f * 5L)
                }
            }
        }

        if (input.length >= 2 && bestMap.size < 15 && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE initials >= ? AND initials < ? ORDER BY freq DESC LIMIT 25",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 800_000_000L + f * 3L)
                }
            }
        }

        // 4. 长拼音整句贪心切分 + 最长前缀逐词上屏
        if (input.length >= 4) {
            val sentence = buildGreedySentence(database, input)
            if (sentence != null && sentence.length >= 2 && !bestMap.containsKey(sentence)) {
                putCandidate(sentence, input.length, 4_200_000_000L)
            }
            for (cut in (input.length - 1) downTo 1) {
                val sub = input.substring(0, cut)
                var foundInCut = false
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT 8",
                    arrayOf(sub)
                ).use { c ->
                    while (c.moveToNext()) {
                        foundInCut = true
                        val w = c.getString(0)
                        val f = c.getLong(1)
                        putCandidate(w, cut, 400_000_000L + cut * 10_000_000L + f)
                    }
                }
                if (foundInCut && bestMap.size >= limit) break
            }
        }

        return bestMap.values.sortedByDescending { it.score }.take(limit)
    }

    private fun collapseRetroflex(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if ((ch == 'z' || ch == 'c' || ch == 's') && i + 1 < s.length && s[i + 1] == 'h') {
                sb.append(ch)
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    private fun buildGreedySentence(database: SQLiteDatabase, input: String): String? {
        val sb = StringBuilder()
        var pos = 0
        var segments = 0
        while (pos < input.length && segments < 12) {
            var matchedWord: String? = null
            var matchedLen = 0
            val maxLen = minOf(18, input.length - pos)
            for (len in maxLen downTo 1) {
                val sub = input.substring(pos, pos + len)
                database.rawQuery(
                    "SELECT word FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT 1",
                    arrayOf(sub)
                ).use { c ->
                    if (c.moveToFirst()) {
                        matchedWord = c.getString(0)
                        matchedLen = len
                    }
                }
                if (matchedWord != null) break
            }
            if (matchedWord == null) {
                val remain = input.substring(pos)
                if (remain.length >= 2) {
                    database.rawQuery(
                        "SELECT word FROM words WHERE initials = ? ORDER BY freq DESC LIMIT 1",
                        arrayOf(remain)
                    ).use { c ->
                        if (c.moveToFirst()) {
                            matchedWord = c.getString(0)
                            matchedLen = remain.length
                        }
                    }
                }
            }
            if (matchedWord == null) return null
            sb.append(matchedWord)
            pos += matchedLen
            segments++
        }
        return if (pos == input.length && segments >= 2) sb.toString() else null
    }

    private fun nextPrefix(prefix: String): String? {
        if (prefix.isEmpty()) return null
        val last = prefix.last()
        if (last >= 'z') return prefix + "{"
        return prefix.substring(0, prefix.length - 1) + (last + 1)
    }

    @Synchronized
    fun close() {
        try {
            db?.close()
        } catch (_: Exception) {
        }
        db = null
    }
}
