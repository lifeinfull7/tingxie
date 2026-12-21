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

    companion object {
        // 标准汉语拼音全音节表（用于准确拆分拼音与生成左侧拼音拆分提示，如 shi / shu / zhu / su）
        private val VALID_SYLLABLES: Set<String> = hashSetOf(
            "a", "ai", "an", "ang", "ao",
            "ba", "bai", "ban", "bang", "bao", "bei", "ben", "beng", "bi", "bian", "biao", "bie", "bin", "bing", "bo", "bu",
            "ca", "cai", "can", "cang", "cao", "ce", "cen", "ceng", "cha", "chai", "chan", "chang", "chao", "che", "chen", "cheng", "chi", "chong", "chou", "chu", "chua", "chuai", "chuan", "chuang", "chui", "chun", "chuo", "ci", "cong", "cou", "cu", "cuan", "cui", "cun", "cuo",
            "da", "dai", "dan", "dang", "dao", "de", "dei", "den", "deng", "di", "dia", "dian", "diao", "die", "ding", "diu", "dong", "dou", "du", "duan", "dui", "dun", "duo",
            "e", "ei", "en", "eng", "er",
            "fa", "fan", "fang", "fei", "fen", "feng", "fo", "fou", "fu",
            "ga", "gai", "gan", "gang", "gao", "ge", "gei", "gen", "geng", "gong", "gou", "gu", "gua", "guai", "guan", "guang", "gui", "gun", "guo",
            "ha", "hai", "han", "hang", "hao", "he", "hei", "hen", "heng", "hong", "hou", "hu", "hua", "huai", "huan", "huang", "hui", "hun", "huo",
            "ji", "jia", "jian", "jiang", "jiao", "jie", "jin", "jing", "jiong", "jiu", "ju", "juan", "jue", "jun",
            "ka", "kai", "kan", "kang", "kao", "ke", "kei", "ken", "keng", "kong", "kou", "ku", "kua", "kuai", "kuan", "kuang", "kui", "kun", "kuo",
            "la", "lai", "lan", "lang", "lao", "le", "lei", "leng", "li", "lia", "lian", "liang", "liao", "lie", "lin", "ling", "liu", "lo", "long", "lou", "lu", "luan", "lue", "lun", "luo", "lv", "lve",
            "ma", "mai", "man", "mang", "mao", "me", "mei", "men", "meng", "mi", "mian", "miao", "mie", "min", "ming", "miu", "mo", "mou", "mu",
            "na", "nai", "nan", "nang", "nao", "ne", "nei", "nen", "neng", "ni", "nian", "niang", "niao", "nie", "nin", "ning", "niu", "nong", "nou", "nu", "nuan", "nue", "nun", "nuo", "nv", "nve",
            "o", "ou",
            "pa", "pai", "pan", "pang", "pao", "pei", "pen", "peng", "pi", "pian", "piao", "pie", "pin", "ping", "po", "pou", "pu",
            "qi", "qia", "qian", "qiang", "qiao", "qie", "qin", "qing", "qiong", "qiu", "qu", "quan", "que", "qun",
            "ran", "rang", "rao", "re", "ren", "reng", "ri", "rong", "rou", "ru", "rua", "ruan", "rui", "run", "ruo",
            "sa", "sai", "san", "sang", "sao", "se", "sen", "seng", "sha", "shai", "shan", "shang", "shao", "she", "shei", "shen", "sheng", "shi", "shou", "shu", "shua", "shuai", "shuan", "shuang", "shui", "shun", "shuo", "si", "song", "sou", "su", "suan", "sui", "sun", "suo",
            "ta", "tai", "tan", "tang", "tao", "te", "tei", "teng", "ti", "tian", "tiao", "tie", "ting", "tong", "tou", "tu", "tuan", "tui", "tun", "tuo",
            "wa", "wai", "wan", "wang", "wei", "wen", "weng", "wo", "wu",
            "xi", "xia", "xian", "xiang", "xiao", "xie", "xin", "xing", "xiong", "xiu", "xu", "xuan", "xue", "xun",
            "ya", "yan", "yang", "yao", "ye", "yi", "yin", "ying", "yo", "yong", "you", "yu", "yuan", "yue", "yun",
            "za", "zai", "zan", "zang", "zao", "ze", "zei", "zen", "zeng", "zha", "zhai", "zhan", "zhang", "zhao", "zhe", "zhei", "zhen", "zheng", "zhi", "zhong", "zhou", "zhu", "zhua", "zhuai", "zhuan", "zhuang", "zhui", "zhun", "zhuo", "zi", "zong", "zou", "zu", "zuan", "zui", "zun", "zuo"
        )
    }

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

    /**
     * 将连续拼音串拆分为标准音节列表（如 zhishu -> ["zhi", "shu"]）。
     */
    fun segmentSyllables(rawInput: String): List<String> {
        val s = rawInput.lowercase().filter { it in 'a'..'z' }
        if (s.isEmpty()) return emptyList()
        val result = ArrayList<String>()
        var pos = 0
        while (pos < s.length) {
            var matched: String? = null
            val maxLen = minOf(6, s.length - pos)
            for (len in maxLen downTo 1) {
                val sub = s.substring(pos, pos + len)
                if (sub in VALID_SYLLABLES) {
                    matched = sub
                    break
                }
            }
            if (matched != null) {
                result.add(matched)
                pos += matched.length
            } else {
                // 处理不完整声母（如 zh / ch / sh）
                if (pos + 2 <= s.length && s.substring(pos, pos + 2) in listOf("zh", "ch", "sh")) {
                    result.add(s.substring(pos, pos + 2))
                    pos += 2
                } else {
                    result.add(s[pos].toString())
                    pos++
                }
            }
        }
        return result
    }

    /**
     * 生成带分隔符和实时光标 ▎ 的拼音展示串（例如 zhi'shu▎ 或 zhi▎'shu）。
     */
    fun formatComposingWithCursor(rawInput: String, cursorPos: Int): String {
        val s = rawInput.lowercase().filter { it in 'a'..'z' }
        val safeCursor = cursorPos.coerceIn(0, s.length)
        if (s.isEmpty()) return "▎"
        val segs = segmentSyllables(s)
        val sb = StringBuilder()
        var offset = 0
        var cursorPlaced = false
        for ((idx, seg) in segs.withIndex()) {
            if (idx > 0) sb.append('\'')
            val segEnd = offset + seg.length
            if (!cursorPlaced && safeCursor in offset..segEnd) {
                val rel = safeCursor - offset
                sb.append(seg.substring(0, rel))
                sb.append('▎')
                sb.append(seg.substring(rel))
                cursorPlaced = true
            } else {
                sb.append(seg)
            }
            offset = segEnd
        }
        if (!cursorPlaced) sb.append('▎')
        return sb.toString()
    }

    /**
     * 为左侧分栏生成实用拼音拆分提示（如输入 zhishu 时自动生成 zhi、shu、shi、zhu、su、sh 等可点击筛选音节）。
     */
    fun generateSyllableHints(rawInput: String, maxHints: Int = 10): List<String> {
        val s = rawInput.lowercase().filter { it in 'a'..'z' }
        if (s.isEmpty()) return emptyList()
        val hints = LinkedHashSet<String>()

        // 1. 直接切分出的核心音节
        val segs = segmentSyllables(s)
        for (seg in segs) {
            if (seg.isNotEmpty()) hints.add(seg)
        }

        // 2. 前缀可能拆分音节（例如 zhi 对应的 z / zh / zhi；sh 对应的 shi / shu / shuo）
        for (seg in segs) {
            for (alt in relatedSyllables(seg)) {
                if (hints.size < maxHints) hints.add(alt)
            }
        }

        // 3. 声母简拼提示
        if (segs.size >= 2 && hints.size < maxHints) {
            val initStr = segs.joinToString("") { it.take(1) }
            if (initStr.length >= 2) hints.add(initStr)
        }

        // 4. 若输入为不完整音节，补充前缀合法音节
        if (hints.size < maxHints) {
            val firstSeg = segs.firstOrNull().orEmpty()
            if (firstSeg.isNotEmpty()) {
                for (cand in VALID_SYLLABLES) {
                    if (cand.startsWith(firstSeg) && cand != firstSeg) {
                        hints.add(cand)
                        if (hints.size >= maxHints) break
                    }
                }
            }
        }
        return hints.take(maxHints)
    }

    private fun relatedSyllables(seg: String): List<String> {
        val list = ArrayList<String>()
        when {
            seg.startsWith("zh") -> {
                val tail = seg.substring(2)
                if ("sh$tail" in VALID_SYLLABLES) list.add("sh$tail")
                if ("z$tail" in VALID_SYLLABLES) list.add("z$tail")
                if ("ch$tail" in VALID_SYLLABLES) list.add("ch$tail")
                list.add("zh")
            }
            seg.startsWith("sh") -> {
                val tail = seg.substring(2)
                if ("zh$tail" in VALID_SYLLABLES) list.add("zh$tail")
                if ("s$tail" in VALID_SYLLABLES) list.add("s$tail")
                list.add("sh")
            }
            seg.startsWith("ch") -> {
                val tail = seg.substring(2)
                if ("c$tail" in VALID_SYLLABLES) list.add("c$tail")
                if ("zh$tail" in VALID_SYLLABLES) list.add("zh$tail")
                list.add("ch")
            }
            seg.startsWith("z") && seg.length >= 2 -> {
                val tail = seg.substring(1)
                if ("zh$tail" in VALID_SYLLABLES) list.add("zh$tail")
                if ("s$tail" in VALID_SYLLABLES) list.add("s$tail")
            }
            seg.startsWith("s") && seg.length >= 2 -> {
                val tail = seg.substring(1)
                if ("sh$tail" in VALID_SYLLABLES) list.add("sh$tail")
                if ("z$tail" in VALID_SYLLABLES) list.add("z$tail")
            }
            seg.startsWith("c") && seg.length >= 2 -> {
                val tail = seg.substring(1)
                if ("ch$tail" in VALID_SYLLABLES) list.add("ch$tail")
            }
            seg.startsWith("n") && seg.length >= 2 -> {
                val tail = seg.substring(1)
                if ("l$tail" in VALID_SYLLABLES) list.add("l$tail")
            }
            seg.startsWith("l") && seg.length >= 2 -> {
                val tail = seg.substring(1)
                if ("n$tail" in VALID_SYLLABLES) list.add("n$tail")
            }
        }
        if (seg.endsWith("ng") && seg.dropLast(1) in VALID_SYLLABLES) {
            list.add(seg.dropLast(1))
        } else if (seg.endsWith("n") && "${seg}g" in VALID_SYLLABLES) {
            list.add("${seg}g")
        }
        return list
    }

    fun query(rawInput: String, limit: Int = 60): List<PinyinCandidate> {
        val input = rawInput.lowercase().filter { it in 'a'..'z' }
        if (input.isEmpty() || !ensureOpen()) return emptyList()
        val database = db ?: return emptyList()

        val deepMode = limit > 60
        val exactLimit = if (deepMode) 140 else 40
        val initLimit = if (deepMode) 140 else 60
        val prefixLimit = if (deepMode) 80 else 30

        val bestMap = LinkedHashMap<String, PinyinCandidate>()

        fun putCandidate(word: String, consumed: Int, baseScore: Long) {
            val userBoost = (userFreqCache[word] ?: 0).toLong() * 50000L
            val total = baseScore + userBoost
            val prev = bestMap[word]
            if (prev == null || total > prev.score) {
                bestMap[word] = PinyinCandidate(word, consumed, total)
            }
        }

        // 1. 精确全拼匹配
        database.rawQuery(
            "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT $exactLimit",
            arrayOf(input)
        ).use { c ->
            while (c.moveToNext()) {
                val w = c.getString(0)
                val f = c.getLong(1)
                putCandidate(w, input.length, 5_000_000_000L + f * 10L)
            }
        }

        // 2. 精确简拼匹配
        database.rawQuery(
            "SELECT word, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT $initLimit",
            arrayOf(input)
        ).use { c ->
            while (c.moveToNext()) {
                val w = c.getString(0)
                val f = c.getLong(1)
                putCandidate(w, input.length, 3_000_000_000L + f * 8L)
            }
        }

        // 2.5 混合声母简拼匹配
        if (input.length >= 3 && (input.contains("zh") || input.contains("ch") || input.contains("sh"))) {
            val collapsed = collapseRetroflex(input)
            if (collapsed != input && collapsed.length >= 2) {
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT $prefixLimit",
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

        // 3. 候选不足时补充前缀区间扫描
        val upperBound = nextPrefix(input)
        if (input.length >= 2 && bestMap.size < (if (deepMode) 90 else 20) && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE full_py >= ? AND full_py < ? ORDER BY freq DESC LIMIT $prefixLimit",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 1_500_000_000L + f * 5L)
                }
            }
        }

        if (input.length >= 2 && bestMap.size < (if (deepMode) 80 else 15) && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE initials >= ? AND initials < ? ORDER BY freq DESC LIMIT $prefixLimit",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 800_000_000L + f * 3L)
                }
            }
        }

        // 4. 长拼音整句贪心切分 + 前缀逐词单字补充（展开面板时补充更多首音节单字，支持逐字精细选字）
        if (input.length >= 2) {
            if (input.length >= 4) {
                val sentence = buildGreedySentence(database, input)
                if (sentence != null && sentence.length >= 2 && !bestMap.containsKey(sentence)) {
                    putCandidate(sentence, input.length, 4_200_000_000L)
                }
            }
            val cutLimit = if (deepMode) 28 else 8
            for (cut in (input.length - 1) downTo 1) {
                val sub = input.substring(0, cut)
                var foundInCut = false
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT $cutLimit",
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
