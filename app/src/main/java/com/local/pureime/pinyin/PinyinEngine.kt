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

    @Synchronized
    fun ensureOpen(): Boolean {
        if (db?.isOpen == true) return true
        return try {
            val dbFile = OfflineAssetExtractor.ensureFile(context, "pinyin.db", "db/pinyin.db")
            db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            reloadUserFreq()
            true
        } catch (_: Exception) {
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

    fun query(rawInput: String, limit: Int = 40): List<PinyinCandidate> {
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

        // 1. 精确全拼匹配（最高权重，如 zenmele -> 怎么了, nihao -> 你好）
        database.rawQuery(
            "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT 30",
            arrayOf(input)
        ).use { c ->
            while (c.moveToNext()) {
                val w = c.getString(0)
                val f = c.getLong(1)
                putCandidate(w, input.length, 5_000_000_000L + f * 10L)
            }
        }

        // 2. 精确简拼匹配（如 zml -> 怎么了/肿么了, nh -> 你好, wsm -> 为什么）
        if (input.length >= 2) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT 35",
                arrayOf(input)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 3_000_000_000L + f * 8L)
                }
            }
        }

        // 3. 全拼前缀匹配（如 zenm -> 怎么/怎么了/怎么办）
        val upperBound = nextPrefix(input)
        if (bestMap.size < limit && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE full_py >= ? AND full_py < ? ORDER BY freq DESC LIMIT 25",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 1_500_000_000L + f * 5L)
                }
            }
        }

        // 4. 简拼前缀匹配（单字母如 z -> 在/这/中/知道；或 2 字母以上扩展词）
        if (bestMap.size < limit && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE initials >= ? AND initials < ? ORDER BY freq DESC LIMIT 25",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    val singleBonus = if (input.length == 1 && w.length == 1) 400_000_000L else 0L
                    putCandidate(w, input.length, 800_000_000L + singleBonus + f * 3L)
                }
            }
        }

        // 5. 长拼音整句贪心切分（如输入 jintiantianqizhenhao 自动拼出整句 + 最长前缀词）
        if (input.length >= 4) {
            val sentence = buildGreedySentence(database, input)
            if (sentence != null && sentence.length >= 2 && !bestMap.containsKey(sentence)) {
                putCandidate(sentence, input.length, 4_200_000_000L)
            }
            // 同时提供最长可匹配前缀词（支持逐词上屏，如先选“今天”，剩余拼音继续留在缓冲栏）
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
                // 尝试简拼兜底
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
