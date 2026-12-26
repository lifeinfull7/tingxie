package com.local.pureime.pinyin

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.LruCache
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.security.CryptoStore
import com.local.pureime.security.UserDictEntry
import kotlin.math.ln

data class PinyinCandidate(
    val text: String,
    val consumedLen: Int,
    val score: Long
)

class PinyinEngine(private val context: Context) {

    private val dbLock = Any()
    @Volatile
    private var closed: Boolean = false
    private var db: SQLiteDatabase? = null
    @Volatile
    private var hasPySpacedColumn: Boolean = false
    @Volatile
    private var userFreqCache: Map<String, Int> = emptyMap()
    @Volatile
    private var userDictCache: List<UserDictEntry> = emptyList()
    @Volatile
    var lastError: String? = null
        private set

    // 高速 LRU 查询缓存：避免连续退格/重复输入反复查库，降低 CPU 占用与耗电
    private val queryCache = LruCache<String, List<PinyinCandidate>>(160)
    private val charPinyinCache = LruCache<Char, Set<String>>(2048)
    private val wordFreqCache = LruCache<String, Long>(2048)

    companion object {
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

        private val VALID_INITIAL_CHARS: Set<Char> = hashSetOf(
            'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'j', 'k', 'l', 'm',
            'n', 'o', 'p', 'q', 'r', 's', 't', 'w', 'x', 'y', 'z'
        )

        private val TWO_CHAR_INITIALS: Set<String> = hashSetOf("zh", "ch", "sh")

        private val VALID_PREFIXES: Set<String> = HashSet<String>().apply {
            for (syl in VALID_SYLLABLES) {
                for (len in 1..syl.length) {
                    add(syl.substring(0, len))
                }
            }
        }

        // QWERTY 26键相邻误触映射表（用于毫秒级错字母自动纠错）
        private val QWERTY_NEIGHBORS: Map<Char, String> = mapOf(
            'q' to "wa",
            'w' to "qesa",
            'e' to "wrds",
            'r' to "etdf",
            't' to "ryfg",
            'y' to "tugh",
            'u' to "yihj",
            'i' to "uojk",
            'o' to "ipkl",
            'p' to "ol",
            'a' to "qwsz",
            's' to "awedxz",
            'd' to "serfcx",
            'f' to "drtgvc",
            'g' to "ftyhbv",
            'h' to "gyujnb",
            'j' to "huikmn",
            'k' to "jiolm",
            'l' to "kop",
            'z' to "asx",
            'x' to "zsdc",
            'c' to "xdfv",
            'v' to "cfgb",
            'b' to "vghn",
            'n' to "bhjm",
            'm' to "njk"
        )

        // 常见漏字母/漏韵母恢复常用字母
        private val COMMON_MISSING_CHARS = charArrayOf('a', 'e', 'i', 'o', 'u', 'n', 'g', 'h')

        // 高频聊天简拼语义关联扩展（例如 ZML 同步带出 怎么回事，NZZ 带出 你知道/你自己/你在哪）
        private val SHORTHAND_CHAT_EXPANSIONS: Map<String, List<String>> = mapOf(
            "zml" to listOf("怎么了", "怎么啦", "怎么回事", "怎么突然这样"),
            "nzz" to listOf("你知道", "你自己", "你在哪", "你在干嘛", "你怎么了"),
            "wsm" to listOf("为什么", "为什么呢", "为什么这样", "为什么呀", "为什么不说话"),
            "bzd" to listOf("不知道", "不知道啊", "不知道呢", "不知道怎么说", "不知道怎么办"),
            "zgm" to listOf("在干嘛", "在干嘛呢"),
            "cfl" to listOf("吃饭了", "吃饭了吗"),
            "bhys" to listOf("不好意思", "不好意思呀"),
            "mgx" to listOf("没关系", "没关系的"),
            "dbq" to listOf("对不起", "对不起呀")
        )
    }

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
            var hasSpaced = false
            opened.rawQuery("PRAGMA table_info(words)", null).use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) == "py_spaced") {
                        hasSpaced = true
                        break
                    }
                }
            }
            hasPySpacedColumn = hasSpaced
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
        userDictCache = CryptoStore.loadUserDictEntries(context)
        synchronized(queryCache) {
            queryCache.evictAll()
        }
    }

    /**
     * 供离线语音 CSC 纠错做同音/近音门控：返回单字全部常见无声调拼音集合（带 LRU 缓存）。
     */
    fun lookupCharPinyins(ch: Char): Set<String> {
        synchronized(charPinyinCache) {
            charPinyinCache.get(ch)?.let { return it }
        }
        val result = HashSet<String>(4)
        synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return emptySet()
            val database = db ?: return emptySet()
            try {
                database.rawQuery(
                    "SELECT full_py FROM words WHERE word = ? AND length(word) = 1 ORDER BY freq DESC LIMIT 6",
                    arrayOf(ch.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val py = c.getString(0)
                        if (!py.isNullOrEmpty()) result.add(py)
                    }
                }
            } catch (_: Exception) {
                return emptySet()
            }
        }
        val immutable = if (result.isEmpty()) emptySet() else result.toSet()
        synchronized(charPinyinCache) {
            charPinyinCache.put(ch, immutable)
        }
        return immutable
    }

    /**
     * 供离线语音二遍纠错判断候选词词频（0 表示未收录，带 LRU 缓存）。
     */
    fun lookupWordFreq(word: String): Long {
        if (word.isEmpty()) return 0L
        synchronized(wordFreqCache) {
            wordFreqCache.get(word)?.let { return it }
        }
        var freq = 0L
        synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return 0L
            val database = db ?: return 0L
            try {
                database.rawQuery(
                    "SELECT freq FROM words WHERE word = ? ORDER BY freq DESC LIMIT 1",
                    arrayOf(word)
                ).use { c ->
                    if (c.moveToFirst()) freq = c.getLong(0)
                }
            } catch (_: Exception) {
                return 0L
            }
        }
        synchronized(wordFreqCache) {
            wordFreqCache.put(word, freq)
        }
        return freq
    }

    /**
     * 查询某段拼音对应的高频双字/多字同音词候选（供 N-gram 兜底纠错使用）。
     */
    fun lookupWordsByPinyin(fullPy: String, limit: Int = 8): List<Pair<String, Long>> {
        if (fullPy.isEmpty()) return emptyList()
        val out = ArrayList<Pair<String, Long>>(limit)
        synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return emptyList()
            val database = db ?: return emptyList()
            try {
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT ?",
                    arrayOf(fullPy, limit.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        out.add(c.getString(0) to c.getLong(1))
                    }
                }
            } catch (_: Exception) {
                return emptyList()
            }
        }
        return out
    }

    /**
     * 检查目标词是否命中用户手动添加的自定义词库（避免二遍纠错误改专有名词/自定义词）。
     */
    fun isCustomDictWord(word: String): Boolean {
        val list = userDictCache
        if (list.isEmpty()) return false
        for (e in list) {
            if (e.isCustom && e.word == word) return true
        }
        return false
    }

    fun getCustomDictWords(): Set<String> {
        val list = userDictCache
        if (list.isEmpty()) return emptySet()
        val out = HashSet<String>()
        for (e in list) {
            if (e.isCustom && e.word.length >= 2) out.add(e.word)
        }
        return out
    }

    fun countWords(): Int {
        synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return 0
            val database = db ?: return 0
            return try {
                database.rawQuery("SELECT COUNT(*) FROM words", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else 0
                }
            } catch (_: Exception) {
                0
            }
        }
    }

    /**
     * 反向查询任意中文词的标准音节列表（用于用户自定义词库自动注音与自动造词）。
     */
    fun inferPinyinTokens(chineseWord: String): List<String>? {
        val w = chineseWord.trim()
        if (w.isEmpty()) return null
        synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return null
            val database = db ?: return null

            // 1. 优先整词精确反查（保留多音字正确读音）
            if (hasPySpacedColumn) {
                try {
                    database.rawQuery(
                        "SELECT py_spaced FROM words WHERE word = ? ORDER BY freq DESC LIMIT 1",
                        arrayOf(w)
                    ).use { c ->
                        if (c.moveToFirst()) {
                            val parts = c.getString(0).split(' ').filter { it.isNotEmpty() }
                            if (parts.size == w.length) return parts
                        }
                    }
                } catch (_: Exception) {
                }
            }

            // 2. 逐字反查最高频读音
            val tokens = ArrayList<String>(w.length)
            for (ch in w) {
                if (ch in '\u4e00'..'\u9fff') {
                    var py: String? = null
                    try {
                        database.rawQuery(
                            "SELECT full_py FROM words WHERE word = ? ORDER BY freq DESC LIMIT 1",
                            arrayOf(ch.toString())
                        ).use { c ->
                            if (c.moveToFirst()) py = c.getString(0)
                        }
                    } catch (_: Exception) {
                    }
                    val found = py ?: return null
                    tokens.add(found)
                } else {
                    return null
                }
            }
            return if (tokens.size == w.length) tokens else null
        }
    }

    /**
     * 评分单个拼音切分块（优先更长完整音节、惩罚将复合韵母硬拆成零声母，如 tian 绝不拆为 ti'an，quna 切为 qu'na）。
     */
    private fun scoreSyllableToken(sub: String, startPos: Int, isLast: Boolean): Int {
        val isFull = sub in VALID_SYLLABLES
        if (isFull) {
            var s = sub.length * sub.length * 40 - 100
            // 词中出现零声母音节（a/e/o开头）给惩罚，优先把中间辅音归给后音节（qu'na 优于 qun'a，tian 优于 ti'an）
            if (startPos > 0 && (sub[0] == 'a' || sub[0] == 'e' || sub[0] == 'o')) {
                s -= 160
            }
            return s
        }
        if (sub in TWO_CHAR_INITIALS) return -140
        if (isLast && sub.length >= 2 && sub in VALID_PREFIXES) return -110 + sub.length * 10
        if (sub.length == 1 && sub[0] in VALID_INITIAL_CHARS) return -180
        return -400
    }

    /**
     * 最优动态规划音节切分器：O(N) 复杂度，支持任意长度连续长句（如 jintianzuochequna -> jin'tian'zuo'che'qu'na）
     * 以及简全混拼（如 dzi -> d'zi, zhug -> zhu'g）。
     */
    fun segmentSyllables(rawInput: String): List<String> {
        val s = rawInput.lowercase().filter { it in 'a'..'z' }
        val n = s.length
        if (n == 0) return emptyList()

        val dp = IntArray(n + 1) { Int.MIN_VALUE / 4 }
        val prev = IntArray(n + 1) { -1 }
        dp[0] = 0

        for (i in 0 until n) {
            if (dp[i] <= Int.MIN_VALUE / 8) continue
            val maxTok = minOf(6, n - i)
            var matchedAnyValid = false
            if (s[i] in VALID_INITIAL_CHARS) {
                for (tokLen in maxTok downTo 1) {
                    val sub = s.substring(i, i + tokLen)
                    val isLast = (i + tokLen == n)
                    val isValid = (sub in VALID_SYLLABLES) ||
                        (sub in TWO_CHAR_INITIALS) ||
                        (tokLen == 1) ||
                        (isLast && sub in VALID_PREFIXES)
                    if (!isValid) continue
                    matchedAnyValid = true
                    val cand = dp[i] + scoreSyllableToken(sub, i, isLast)
                    if (cand > dp[i + tokLen]) {
                        dp[i + tokLen] = cand
                        prev[i + tokLen] = i
                    }
                }
            }
            if (!matchedAnyValid) {
                val cand = dp[i] - 500
                if (cand > dp[i + 1]) {
                    dp[i + 1] = cand
                    prev[i + 1] = i
                }
            }
        }

        if (prev[n] < 0) return listOf(s)
        val out = ArrayList<String>()
        var cur = n
        while (cur > 0) {
            val p = prev[cur]
            if (p < 0) break
            out.add(s.substring(p, cur))
            cur = p
        }
        out.reverse()
        return out
    }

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

    fun generateSyllableHints(rawInput: String, maxHints: Int = 10): List<String> {
        val s = rawInput.lowercase().filter { it in 'a'..'z' }
        if (s.isEmpty()) return emptyList()
        val hints = LinkedHashSet<String>()

        val segs = segmentSyllables(s)
        for (seg in segs) {
            if (seg.isNotEmpty()) hints.add(seg)
        }
        for (seg in segs) {
            for (alt in relatedSyllables(seg)) {
                if (hints.size < maxHints) hints.add(alt)
            }
        }
        if (segs.size >= 2 && hints.size < maxHints) {
            val initStr = segs.joinToString("") { it.take(1) }
            if (initStr.length >= 2) hints.add(initStr)
        }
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

    private fun isValidFullPinyinString(s: String): Boolean {
        val n = s.length
        if (n == 0) return false
        val dp = BooleanArray(n + 1)
        dp[0] = true
        for (i in 0 until n) {
            if (!dp[i]) continue
            val maxL = minOf(6, n - i)
            for (l in 1..maxL) {
                if (s.substring(i, i + l) in VALID_SYLLABLES) {
                    dp[i + l] = true
                }
            }
        }
        return dp[n]
    }

    /**
     * 移动端智能拼写纠错候选生成器（严格限定在合法汉语拼音空间内，毫秒级完成）：
     * 1. 相邻错序交换（nihoa -> nihao, zenmle -> zenmele, shacnhu -> shanchu）
     * 2. 多打重复字母去重（nihhaoo -> nihao, zennmele -> zenmele）
     * 3. 26键相邻误触替换（nihsp/nihso -> nihao, dazo -> dazi, zenmrl -> zenmele）
     * 4. 漏字母/漏韵母恢复（znmele -> zenmele, shmo -> shenme, buzdao -> buzhidao, weishem -> weishenme）
     */
    private fun generateTypoCorrectedFullPinyins(input: String, maxCandidates: Int = 14): List<String> {
        val len = input.length
        if (len !in 3..14) return emptyList()
        val out = LinkedHashSet<String>()

        // 1. 重复按键折叠（如 zennmele -> zenmele）
        val collapsed = StringBuilder(len)
        for (i in 0 until len) {
            if (i == 0 || input[i] != input[i - 1]) collapsed.append(input[i])
        }
        val collapsedStr = collapsed.toString()
        if (collapsedStr != input && collapsedStr.length >= 2 && isValidFullPinyinString(collapsedStr)) {
            out.add(collapsedStr)
        }

        // 2. 相邻字母交换（如 nihoa -> nihao, zenmle -> zenmele, shacnhu -> shanchu）
        val chars = input.toCharArray()
        for (i in 0 until len - 1) {
            if (chars[i] == chars[i + 1]) continue
            val tmp = chars[i]
            chars[i] = chars[i + 1]
            chars[i + 1] = tmp
            val swapped = String(chars)
            chars[i + 1] = chars[i]
            chars[i] = tmp
            if (isValidFullPinyinString(swapped)) {
                out.add(swapped)
                if (out.size >= maxCandidates) return out.toList()
            }
        }

        // 3. QWERTY 相邻键单字母替换（如 nihso -> nihao, dazo -> dazi, zenmelr -> zenmele）
        for (i in 0 until len) {
            val neighbors = QWERTY_NEIGHBORS[chars[i]] ?: continue
            val orig = chars[i]
            for (nb in neighbors) {
                chars[i] = nb
                val cand = String(chars)
                if (cand != input && isValidFullPinyinString(cand)) {
                    out.add(cand)
                    if (out.size >= maxCandidates) {
                        chars[i] = orig
                        return out.toList()
                    }
                }
            }
            chars[i] = orig
        }

        // 4. 单字母漏打恢复（插 1 个常见韵母/声母，如 znmele -> zenmele, shmo -> shenme, dza -> dazi）
        if (len <= 11 && out.size < maxCandidates) {
            val sb = StringBuilder(len + 1)
            for (i in 0..len) {
                for (ins in COMMON_MISSING_CHARS) {
                    sb.setLength(0)
                    sb.append(input, 0, i).append(ins).append(input, i, len)
                    val cand = sb.toString()
                    if (isValidFullPinyinString(cand)) {
                        out.add(cand)
                        if (out.size >= maxCandidates) return out.toList()
                    }
                }
            }
        }

        // 5. 多打 1 个误触字母删除（如 nihaop -> nihao）
        if (len >= 4 && out.size < maxCandidates) {
            for (i in 0 until len) {
                val cand = input.substring(0, i) + input.substring(i + 1)
                if (isValidFullPinyinString(cand)) {
                    out.add(cand)
                    if (out.size >= maxCandidates) return out.toList()
                }
            }
        }

        return out.toList()
    }

    private fun generateMixedSegmentations(
        input: String,
        maxSegments: Int = 6,
        maxResults: Int = 6
    ): List<List<String>> {
        val len = input.length
        if (len == 0) return emptyList()

        val results = ArrayList<Pair<Int, List<String>>>()
        val current = ArrayList<String>()

        fun dfs(pos: Int, accScore: Int) {
            if (results.size >= 48) return
            if (pos == len) {
                results.add(accScore to ArrayList(current))
                return
            }
            if (current.size >= maxSegments) return
            if (input[pos] !in VALID_INITIAL_CHARS) return

            val remain = len - pos
            val maxTok = minOf(6, remain)
            for (tokLen in maxTok downTo 1) {
                val sub = input.substring(pos, pos + tokLen)
                val isLast = (pos + tokLen == len)
                val isFull = sub in VALID_SYLLABLES
                val isValidToken = when {
                    isFull -> true
                    sub in TWO_CHAR_INITIALS -> true
                    tokLen == 1 -> true
                    isLast && sub in VALID_PREFIXES -> true
                    else -> false
                }
                if (!isValidToken) continue

                val tokScore = scoreSyllableToken(sub, pos, isLast)
                current.add(sub)
                dfs(pos + tokLen, accScore + tokScore)
                current.removeAt(current.size - 1)
            }
        }

        dfs(0, 0)
        return results
            .sortedByDescending { it.first }
            .map { it.second }
            .distinct()
            .take(maxResults)
    }

    private fun generateFuzzyFullPinyins(input: String, maxVariants: Int = 18): List<String> {
        val segs = segmentSyllables(input)
        if (segs.isEmpty() || segs.size > 5) return emptyList()
        if (segs.any { it !in VALID_SYLLABLES }) return emptyList()

        val perSegOptions = segs.map { syl -> fuzzySyllableVariants(syl) }
        if (perSegOptions.all { it.size <= 1 }) return emptyList()

        val out = LinkedHashSet<String>()
        val sb = StringBuilder()

        fun build(idx: Int, changedCount: Int) {
            if (out.size >= maxVariants) return
            if (idx == perSegOptions.size) {
                if (changedCount > 0) {
                    val joined = sb.toString()
                    if (joined != input) out.add(joined)
                }
                return
            }
            val opts = perSegOptions[idx]
            val prevLen = sb.length
            for ((optIdx, opt) in opts.withIndex()) {
                val nextChanged = changedCount + if (optIdx > 0) 1 else 0
                if (nextChanged > 2) continue
                sb.append(opt)
                build(idx + 1, nextChanged)
                sb.setLength(prevLen)
                if (out.size >= maxVariants) return
            }
        }

        build(0, 0)
        return out.toList()
    }

    private fun fuzzySyllableVariants(syl: String): List<String> {
        val list = LinkedHashSet<String>()
        list.add(syl)

        val retro = when {
            syl.startsWith("zh") -> "z" + syl.substring(2)
            syl.startsWith("ch") -> "c" + syl.substring(2)
            syl.startsWith("sh") -> "s" + syl.substring(2)
            syl.startsWith("z") -> "zh" + syl.substring(1)
            syl.startsWith("c") -> "ch" + syl.substring(1)
            syl.startsWith("s") -> "sh" + syl.substring(1)
            else -> null
        }
        if (retro != null && retro in VALID_SYLLABLES) list.add(retro)

        val nasal = when {
            syl.endsWith("ang") || syl.endsWith("eng") || syl.endsWith("ing") -> syl.dropLast(1)
            syl.endsWith("an") || syl.endsWith("en") || syl.endsWith("in") -> "${syl}g"
            else -> null
        }
        if (nasal != null && nasal in VALID_SYLLABLES) list.add(nasal)

        if (retro != null) {
            val retroNasal = when {
                retro.endsWith("ang") || retro.endsWith("eng") || retro.endsWith("ing") -> retro.dropLast(1)
                retro.endsWith("an") || retro.endsWith("en") || retro.endsWith("in") -> "${retro}g"
                else -> null
            }
            if (retroNasal != null && retroNasal in VALID_SYLLABLES) list.add(retroNasal)
        }

        val nl = when {
            syl.startsWith("n") -> "l" + syl.substring(1)
            syl.startsWith("l") -> "n" + syl.substring(1)
            else -> null
        }
        if (nl != null && nl in VALID_SYLLABLES) list.add(nl)

        return list.toList()
    }

    private fun matchSpacedPinyin(wordPySpaced: String, querySegs: List<String>, allowFuzzy: Boolean): Int {
        val wSegs = wordPySpaced.split(' ')
        if (wSegs.size != querySegs.size) return 0
        var bonus = 100
        for (i in querySegs.indices) {
            val q = querySegs[i]
            val w = wSegs[i]
            when {
                w == q -> bonus += 80
                w.startsWith(q) -> bonus += if (q.length >= 2) 55 else 25
                allowFuzzy && matchesFuzzySyllable(w, q) -> bonus += 12
                else -> return 0
            }
        }
        return bonus
    }

    private fun matchesFuzzySyllable(wordSyl: String, querySyl: String): Boolean {
        val nw = normalizeFuzzy(wordSyl)
        val nq = normalizeFuzzy(querySyl)
        return nw == nq || nw.startsWith(nq)
    }

    private fun normalizeFuzzy(syl: String): String {
        return when {
            syl.startsWith("zh") -> "z" + syl.substring(2)
            syl.startsWith("ch") -> "c" + syl.substring(2)
            syl.startsWith("sh") -> "s" + syl.substring(2)
            else -> syl
        }
    }

    private fun extractTrailingCjkContext(contextBefore: String): String {
        if (contextBefore.isEmpty()) return ""
        val trimmed = contextBefore.trimEnd()
        var start = trimmed.length
        while (start > 0 && trimmed[start - 1] in '\u4e00'..'\u9fff' && (trimmed.length - start) < 4) {
            start--
        }
        return trimmed.substring(start)
    }

    fun query(
        rawInput: String,
        limit: Int = 60,
        contextBefore: String = "",
        bigramScorer: ((prev: String, cand: String) -> Int)? = null
    ): List<PinyinCandidate> {
        val input = rawInput.lowercase().filter { it in 'a'..'z' }
        if (input.isEmpty() || closed) return emptyList()

        val ctxCjk = extractTrailingCjkContext(contextBefore)
        val cacheKey = "$input|$ctxCjk|$limit"
        synchronized(queryCache) {
            queryCache.get(cacheKey)?.let { return it }
        }

        return synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return emptyList()
            val database = db ?: return emptyList()
            try {
                queryLocked(database, input, limit, ctxCjk, cacheKey, bigramScorer)
            } catch (_: Exception) {
                emptyList()
            }
        }
    }

    private fun queryLocked(
        database: SQLiteDatabase,
        input: String,
        limit: Int,
        ctxCjk: String,
        cacheKey: String,
        bigramScorer: ((prev: String, cand: String) -> Int)?
    ): List<PinyinCandidate> {

        val deepMode = limit > 60
        val exactLimit = if (deepMode) 140 else 45
        val initLimit = if (deepMode) 140 else 60
        val prefixLimit = if (deepMode) 80 else 35

        val bestMap = LinkedHashMap<String, PinyinCandidate>()

        // 上下文键集合（用于对候选词做百度式上下文重排）
        val ctxKeys = if (ctxCjk.isNotEmpty() && bigramScorer != null) {
            val ks = ArrayList<String>(3)
            for (l in minOf(3, ctxCjk.length) downTo 1) {
                ks.add(ctxCjk.substring(ctxCjk.length - l))
            }
            ks
        } else {
            emptyList()
        }

        fun putCandidate(word: String, consumed: Int, baseScore: Long) {
            val uCount = userFreqCache[word] ?: 0
            val userBoost = if (uCount > 0) (ln((1 + uCount).toDouble()) * 140_000_000.0).toLong() + uCount * 80_000L else 0L
            var ctxBoost = 0L
            if (ctxKeys.isNotEmpty() && bigramScorer != null) {
                for (ck in ctxKeys) {
                    val bScore = bigramScorer(ck, word)
                    if (bScore > 0) {
                        ctxBoost = maxOf(ctxBoost, 480_000_000L + bScore.toLong() * 500L)
                        break
                    }
                }
            }
            val total = baseScore + userBoost + ctxBoost
            val prev = bestMap[word]
            if (prev == null || total > prev.score) {
                bestMap[word] = PinyinCandidate(word, consumed, total)
            }
        }

        // 0. 个人自定义词库 + 自动组词/造词（最高优先，纯内存 <0.1ms）
        val mixedSegsCache = if (input.length in 2..16) {
            generateMixedSegmentations(input, maxSegments = 6, maxResults = 6)
        } else {
            emptyList()
        }
        if (userDictCache.isNotEmpty()) {
            for (u in userDictCache) {
                val customBonus = if (u.isCustom) 900_000_000L else 350_000_000L
                when {
                    u.fullPy == input -> putCandidate(u.word, input.length, 5_600_000_000L + customBonus + u.freq * 20000L)
                    u.initials == input -> putCandidate(u.word, input.length, 4_200_000_000L + customBonus + u.freq * 15000L)
                    u.fullPy.startsWith(input) && input.length >= 2 -> putCandidate(u.word, input.length, 3_600_000_000L + customBonus)
                    u.initials.startsWith(input) && input.length >= 2 -> putCandidate(u.word, input.length, 3_100_000_000L + customBonus)
                    mixedSegsCache.isNotEmpty() && u.pySpaced.contains(' ') -> {
                        for (seg in mixedSegsCache) {
                            if (matchSpacedPinyin(u.pySpaced, seg, allowFuzzy = false) > 0) {
                                putCandidate(u.word, input.length, 4_600_000_000L + customBonus)
                                break
                            }
                        }
                    }
                }
            }
        }

        // 1. 精确全拼匹配（最高基础权重：如 dazi -> 打字, nihao -> 你好）
        var exactFullHits = 0
        database.rawQuery(
            "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT $exactLimit",
            arrayOf(input)
        ).use { c ->
            while (c.moveToNext()) {
                exactFullHits++
                val w = c.getString(0)
                val f = c.getLong(1)
                putCandidate(w, input.length, 5_000_000_000L + f * 10L)
            }
        }

        // 1.5 模糊音直接全拼索引匹配（sanchu -> shanchu 删除, zidao -> zhidao 知道, an/ang, en/eng, in/ing, n/l）
        if (input.length in 2..20) {
            val fuzzyFullPys = generateFuzzyFullPinyins(input, maxVariants = 18)
            for ((vIdx, fuzzyPy) in fuzzyFullPys.withIndex()) {
                val rankPenalty = vIdx.toLong() * 5_000_000L
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT 24",
                    arrayOf(fuzzyPy)
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0)
                        val f = c.getLong(1)
                        putCandidate(w, input.length, 4_750_000_000L - rankPenalty + f * 10L)
                    }
                }
            }
        }

        // 1.8 智能拼写纠错（错字母/漏字母/按反/重复键：如 nihoa->你好, nihsp->你好, znmele->怎么了, shmo->什么）
        if (input.length in 3..14 && exactFullHits == 0 && (!isValidFullPinyinString(input) || input.length <= 6)) {
            val typoFixes = generateTypoCorrectedFullPinyins(input, maxCandidates = 14)
            for ((tIdx, fixedPy) in typoFixes.withIndex()) {
                val penalty = tIdx.toLong() * 12_000_000L
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT 12",
                    arrayOf(fixedPy)
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0)
                        val f = c.getLong(1)
                        putCandidate(w, input.length, 4_480_000_000L - penalty + f * 9L)
                    }
                }
            }
        }

        // 2. 百度级【简全混拼】匹配（如 dzi -> 打字/电子, daz -> 打字, zmle -> 怎么了, shji -> 手机, nhao -> 你好）
        if (input.length in 2..16 && hasPySpacedColumn && mixedSegsCache.isNotEmpty()) {
            val initRowsCache = HashMap<String, List<Triple<String, String, Long>>>()

            fun loadRowsForInitials(initKey: String): List<Triple<String, String, Long>> {
                initRowsCache[initKey]?.let { return it }
                val rows = ArrayList<Triple<String, String, Long>>()
                val scanLimit = if (deepMode) 450 else 280
                database.rawQuery(
                    "SELECT word, py_spaced, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT $scanLimit",
                    arrayOf(initKey)
                ).use { c ->
                    while (c.moveToNext()) {
                        rows.add(Triple(c.getString(0), c.getString(1), c.getLong(2)))
                    }
                }
                initRowsCache[initKey] = rows
                return rows
            }

            for (segs in mixedSegsCache) {
                if (segs.size < 2) continue
                val initKey = segs.joinToString("") { it.take(1) }
                if (initKey.length == input.length) continue

                val rows = loadRowsForInitials(initKey)
                var exactHits = 0
                for ((word, pySpaced, freq) in rows) {
                    val matchBonus = matchSpacedPinyin(pySpaced, segs, allowFuzzy = false)
                    if (matchBonus > 0) {
                        exactHits++
                        putCandidate(
                            word,
                            input.length,
                            4_350_000_000L + matchBonus * 1_000_000L + freq * 10L
                        )
                    }
                }

                if (exactHits < 12) {
                    for ((word, pySpaced, freq) in rows) {
                        if (bestMap.containsKey(word)) continue
                        val fuzzyBonus = matchSpacedPinyin(pySpaced, segs, allowFuzzy = true)
                        if (fuzzyBonus > 0) {
                            putCandidate(
                                word,
                                input.length,
                                2_600_000_000L + fuzzyBonus * 500_000L + freq * 7L
                            )
                        }
                    }
                }
            }
        }

        // 3. 精确简拼匹配 + 高频聊天简拼语义扩展（ZML/NZZ/WSM/BZD 等）
        var exactInitHits = 0
        database.rawQuery(
            "SELECT word, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT $initLimit",
            arrayOf(input)
        ).use { c ->
            while (c.moveToNext()) {
                exactInitHits++
                val w = c.getString(0)
                val f = c.getLong(1)
                putCandidate(w, input.length, 3_200_000_000L + f * 8L)
            }
        }

        SHORTHAND_CHAT_EXPANSIONS[input]?.forEachIndexed { idx, phrase ->
            val bonus = 3_950_000_000L - idx * 120_000_000L
            putCandidate(phrase, input.length, bonus)
        }

        // 3.5 简拼延伸长短语：严格排在精确简拼匹配 (3_200_000_000L) 之后！
        // 避免输入 2 字母简拼 hc 时被 火车站/会出现/缓冲区 等 3~4 字延伸词盖过 好吃/火车 等 2 字精确词
        val upperBound = nextPrefix(input)
        if (input.length in 2..4 && upperBound != null) {
            val extLimit = if (input.length == 2) 10 else 22
            database.rawQuery(
                "SELECT word, freq FROM words WHERE initials >= ? AND initials < ? AND initials != ? ORDER BY freq DESC LIMIT $extLimit",
                arrayOf(input, upperBound, input)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    val extBase = when {
                        input.length == 2 -> 2_050_000_000L
                        f >= 15000L -> 2_850_000_000L
                        else -> 2_100_000_000L
                    }
                    putCandidate(w, input.length, extBase + f * 5L)
                }
            }
        }

        // 3.6 混合声母简拼匹配（zhd -> 知道, shm -> 什么）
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
                        putCandidate(w, input.length, 2_550_000_000L + f * 6L)
                    }
                }
            }
        }

        // 3.7 简拼尾字母误触容错（如 3~4 字母简拼精确命中较少时，兼容末位相邻键或重复敲击，例如 nzz -> nzd/nzj/nzn）
        if (input.length in 3..4 && exactInitHits < 8 && exactFullHits == 0) {
            val prefixInit = input.substring(0, input.length - 1)
            val prefixUp = nextPrefix(prefixInit)
            if (prefixUp != null) {
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE initials >= ? AND initials < ? AND length(word) = ? ORDER BY freq DESC LIMIT 18",
                    arrayOf(prefixInit, prefixUp, input.length.toString())
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0)
                        val f = c.getLong(1)
                        if (f >= 5000L) {
                            putCandidate(w, input.length, 2_450_000_000L + f * 5L)
                        }
                    }
                }
            }
        }

        // 4. 全拼前缀匹配（无需输完完整拼音即可快速匹配，如 xian -> 现在, buzhi -> 不知道）
        if (input.length >= 2 && bestMap.size < (if (deepMode) 110 else 36) && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE full_py >= ? AND full_py < ? ORDER BY freq DESC LIMIT $prefixLimit",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 1_850_000_000L + f * 5L)
                }
            }
        }

        // 5. 动态规划 (Viterbi DP) 整句解码 + 前缀逐词/单字兜底（融合 Bigram 转移打分）
        if (input.length >= 2) {
            if (input.length >= 4) {
                val sentence = decodeSentenceDp(database, input, bigramScorer)
                if (sentence != null && sentence.length >= 2 && !bestMap.containsKey(sentence)) {
                    putCandidate(sentence, input.length, 4_580_000_000L)
                }
            }

            val cutLimit = if (deepMode) 28 else 10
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
                        putCandidate(w, cut, 500_000_000L + cut * 12_000_000L + f)
                    }
                }

                if (!foundInCut && (cut == 1 || sub in TWO_CHAR_INITIALS)) {
                    val initQ = sub.take(1)
                    val sql = if (cut == 1) {
                        "SELECT word, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT 14"
                    } else {
                        "SELECT word, freq FROM words WHERE full_py >= ? AND full_py < ? AND length(word) = 1 ORDER BY freq DESC LIMIT 14"
                    }
                    val args = if (cut == 1) {
                        arrayOf(initQ)
                    } else {
                        arrayOf(sub, nextPrefix(sub) ?: (sub + "{"))
                    }
                    database.rawQuery(sql, args).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0)
                            if (w.length == 1) {
                                foundInCut = true
                                val f = c.getLong(1)
                                putCandidate(w, cut, 260_000_000L + cut * 10_000_000L + f)
                            }
                        }
                    }
                }

                if (foundInCut && bestMap.size >= limit) break
            }
        }

        val ordered = bestMap.values.sortedByDescending { it.score }.take(limit).toMutableList()
        injectSymbolCandidates(input, ordered, limit)
        synchronized(queryCache) {
            queryCache.put(cacheKey, ordered)
        }
        return ordered
    }

    private fun injectSymbolCandidates(
        input: String,
        ordered: MutableList<PinyinCandidate>,
        limit: Int
    ) {
        when (input) {
            "dian", "zhongxindian", "zhongxind" -> {
                if (ordered.none { it.text == "\u2022" }) {
                    val pos = minOf(1, ordered.size)
                    ordered.add(pos, PinyinCandidate("\u2022", input.length, 5_000_000_000L))
                }
            }
            "zxd" -> {
                if (ordered.none { it.text == "\u2022" }) {
                    val pos = minOf(2, ordered.size)
                    ordered.add(pos, PinyinCandidate("\u2022", input.length, 3_200_000_000L))
                }
            }
            "wenhao", "wenh" -> {
                if (ordered.none { it.text == "❓" }) {
                    val pos = minOf(1, ordered.size)
                    ordered.add(pos, PinyinCandidate("❓", input.length, 5_000_000_000L))
                }
            }
            "wh" -> {
                if (ordered.none { it.text == "❓" }) {
                    val pos = minOf(2, ordered.size)
                    ordered.add(pos, PinyinCandidate("❓", input.length, 3_200_000_000L))
                }
            }
            "dengyu", "dengy", "dyu" -> {
                if (ordered.none { it.text == "=" }) {
                    val pos = minOf(1, ordered.size)
                    ordered.add(pos, PinyinCandidate("=", input.length, 5_000_000_000L))
                }
            }
            "dy" -> {
                if (ordered.none { it.text == "=" }) {
                    val pos = minOf(3, ordered.size)
                    ordered.add(pos, PinyinCandidate("=", input.length, 3_200_000_000L))
                }
            }
        }
        while (ordered.size > limit) {
            ordered.removeAt(ordered.lastIndex)
        }
    }

    /**
     * 上下文感知 Viterbi DP 离线整句解码器：
     * 综合词长奖励、对数词频、个人习惯与词间 Bigram 转移概率，精准拼出完整自然句子。
     */
    private fun decodeSentenceDp(
        database: SQLiteDatabase,
        input: String,
        bigramScorer: ((prev: String, cand: String) -> Int)?
    ): String? {
        val n = input.length
        if (n < 4 || n > 32) return null

        val dpScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val dpPrev = IntArray(n + 1) { -1 }
        val dpWord = arrayOfNulls<String>(n + 1)
        dpScore[0] = 0.0

        val exactCache = HashMap<String, List<Pair<String, Long>>>()

        fun lookupTopExacts(sub: String): List<Pair<String, Long>> {
            exactCache[sub]?.let { return it }
            val hits = ArrayList<Pair<String, Long>>(3)
            database.rawQuery(
                "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT 3",
                arrayOf(sub)
            ).use { c ->
                while (c.moveToNext()) {
                    hits.add(c.getString(0) to c.getLong(1))
                }
            }
            exactCache[sub] = hits
            return hits
        }

        fun lookupTopMixed(sub: String): Pair<String, Long>? {
            if (!hasPySpacedColumn || sub.length !in 3..8) return null
            val segs = generateMixedSegmentations(sub, maxSegments = 4, maxResults = 2)
            for (seg in segs) {
                if (seg.size < 2) continue
                val initKey = seg.joinToString("") { it.take(1) }
                if (initKey.length == sub.length) continue
                database.rawQuery(
                    "SELECT word, py_spaced, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT 80",
                    arrayOf(initKey)
                ).use { c ->
                    while (c.moveToNext()) {
                        val w = c.getString(0)
                        val sp = c.getString(1)
                        val f = c.getLong(2)
                        if (matchSpacedPinyin(sp, seg, allowFuzzy = false) > 0) {
                            return w to f
                        }
                    }
                }
            }
            return null
        }

        // 标准负对数概率打分：每多切分一段必定承担切词代价，多字完整词天然胜过碎单字
        fun scoreWordTransition(prevW: String?, word: String, freq: Long, extraPenalty: Double): Double {
            val safeFreq = freq.coerceAtLeast(1L).toDouble()
            val logProb = ln(safeFreq / 15_000_000.0).coerceAtMost(-1.0)
            val segCost = -3.2
            val cohesionBonus = (word.length - 1).coerceAtLeast(0) * 0.85
            val userBoost = if ((userFreqCache[word] ?: 0) > 0) 1.4 else 0.0
            val transBonus = if (!prevW.isNullOrEmpty() && bigramScorer != null) {
                val bs = bigramScorer(prevW, word)
                if (bs > 0) minOf(4.2, ln((bs + 10).toDouble()) * 0.32) else 0.0
            } else 0.0
            return logProb + segCost + cohesionBonus + userBoost + transBonus + extraPenalty
        }

        for (i in 0 until n) {
            if (dpScore[i] == Double.NEGATIVE_INFINITY) continue
            val prevW = dpWord[i]
            val maxSpan = minOf(18, n - i)
            for (span in 1..maxSpan) {
                val sub = input.substring(i, i + span)
                val exactHits = lookupTopExacts(sub)
                if (exactHits.isNotEmpty()) {
                    // 词中零声母单字（如把 tian 拆为 ti+an）额外惩罚，防止碎拆
                    val zeroInitPen = if (i > 0 && span <= 3 && (sub[0] == 'a' || sub[0] == 'e' || sub[0] == 'o') && exactHits[0].first.length == 1) {
                        -2.2
                    } else 0.0
                    var bestStep = Double.NEGATIVE_INFINITY
                    var bestWord: String? = null
                    for ((w, f) in exactHits) {
                        val sc = scoreWordTransition(prevW, w, f, zeroInitPen)
                        if (sc > bestStep) {
                            bestStep = sc
                            bestWord = w
                        }
                    }
                    if (bestWord != null) {
                        val candScore = dpScore[i] + bestStep
                        if (candScore > dpScore[i + span]) {
                            dpScore[i + span] = candScore
                            dpPrev[i + span] = i
                            dpWord[i + span] = bestWord
                        }
                    }
                } else if (span in 3..8) {
                    val mixedHit = lookupTopMixed(sub)
                    if (mixedHit != null) {
                        val (w, f) = mixedHit
                        val candScore = dpScore[i] + scoreWordTransition(prevW, w, f, extraPenalty = -4.5)
                        if (candScore > dpScore[i + span]) {
                            dpScore[i + span] = candScore
                            dpPrev[i + span] = i
                            dpWord[i + span] = w
                        }
                    }
                }
            }
            // 单字母声母强惩罚兜底（仅用于无任何完整音节能覆盖该字符时，绝不打断完整词）
            val ch = input[i]
            if (ch in VALID_INITIAL_CHARS) {
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE initials = ? AND length(word) = 1 ORDER BY freq DESC LIMIT 1",
                    arrayOf(ch.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        val w = c.getString(0)
                        val f = c.getLong(1)
                        val candScore = dpScore[i] + scoreWordTransition(prevW, w, f, extraPenalty = -14.5)
                        if (candScore > dpScore[i + 1]) {
                            dpScore[i + 1] = candScore
                            dpPrev[i + 1] = i
                            dpWord[i + 1] = w
                        }
                    }
                }
            }
        }

        if (dpPrev[n] < 0) return null
        val parts = ArrayList<String>()
        var cur = n
        while (cur > 0) {
            val w = dpWord[cur] ?: return null
            parts.add(w)
            cur = dpPrev[cur]
        }
        if (parts.size < 2) return null
        parts.reverse()
        return parts.joinToString("")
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

    private fun nextPrefix(prefix: String): String? {
        if (prefix.isEmpty()) return null
        val last = prefix.last()
        if (last >= 'z') return prefix + "{"
        return prefix.substring(0, prefix.length - 1) + (last + 1)
    }

    fun close() {
        closed = true
        synchronized(dbLock) {
            try {
                db?.close()
            } catch (_: Exception) {
            }
            db = null
        }
    }
}
