package com.local.pureime.pinyin

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.security.CryptoStore
import kotlin.math.ln

data class PinyinCandidate(
    val text: String,
    val consumedLen: Int,
    val score: Long
)

class PinyinEngine(private val context: Context) {

    private var db: SQLiteDatabase? = null
    @Volatile
    private var hasPySpacedColumn: Boolean = false
    @Volatile
    private var userFreqCache: Map<String, Int> = emptyMap()
    @Volatile
    var lastError: String? = null
        private set

    companion object {
        // 标准汉语拼音全音节表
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

        // 所有合法声母/零声母开头（i, u, v 无法独立开启拼音音节）
        private val VALID_INITIAL_CHARS: Set<Char> = hashSetOf(
            'a', 'b', 'c', 'd', 'e', 'f', 'g', 'h', 'j', 'k', 'l', 'm',
            'n', 'o', 'p', 'q', 'r', 's', 't', 'w', 'x', 'y', 'z'
        )

        private val TWO_CHAR_INITIALS: Set<String> = hashSetOf("zh", "ch", "sh")

        // 所有合法音节的前缀集合（用于最后一个正在输入的半音节，如 dsho -> d + sho）
        private val VALID_PREFIXES: Set<String> = HashSet<String>().apply {
            for (syl in VALID_SYLLABLES) {
                for (len in 1..syl.length) {
                    add(syl.substring(0, len))
                }
            }
        }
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
     * 将连续拼音串拆分为标准音节列表（支持简全混拼如 dzi -> ["d", "zi"]、zhishu -> ["zhi", "shu"]）。
     */
    fun segmentSyllables(rawInput: String): List<String> {
        val s = rawInput.lowercase().filter { it in 'a'..'z' }
        if (s.isEmpty()) return emptyList()
        val mixed = generateMixedSegmentations(s, maxSegments = 8, maxResults = 1)
        if (mixed.isNotEmpty()) {
            return mixed[0]
        }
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
            } else if (pos + 2 <= s.length && s.substring(pos, pos + 2) in TWO_CHAR_INITIALS) {
                result.add(s.substring(pos, pos + 2))
                pos += 2
            } else {
                result.add(s[pos].toString())
                pos++
            }
        }
        return result
    }

    /**
     * 生成带分隔符和实时光标 ▎ 的拼音展示串（例如 d'zi▎ 或 zhi'shu▎）。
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
     * 为左侧分栏生成实用拼音拆分提示。
     */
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

    /**
     * 百度级混合拼音核心切分器：
     * 支持全拼 + 简拼 + 声母混拼 + 末尾半音节，如：
     * - dzi -> ["d", "zi"] (打字/电子/独自)
     * - daz -> ["da", "z"] (打字/打折/大众)
     * - zmle -> ["z", "m", "le"] (怎么了)
     * - shji -> ["sh", "ji"] (手机/时间/世界)
     * - xianz -> ["xian", "z"] (现在)
     * - nhao -> ["n", "hao"] (你好)
     */
    private fun generateMixedSegmentations(
        input: String,
        maxSegments: Int = 6,
        maxResults: Int = 6
    ): List<List<String>> {
        val len = input.length
        if (len == 0) return emptyList()

        val results = ArrayList<Pair<Int, List<String>>>()
        val current = ArrayList<String>()

        fun dfs(pos: Int, fullSylCount: Int) {
            if (results.size >= 48) return
            if (pos == len) {
                // 优先音节更完整、切分块数更紧凑的合理方案
                val score = fullSylCount * 100 - current.size * 15
                results.add(score to ArrayList(current))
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

                current.add(sub)
                dfs(pos + tokLen, fullSylCount + if (isFull) 1 else 0)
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

    /**
     * 检查数据库中的音节序列 (如 "da zi") 是否匹配用户混拼切分 (如 ["d", "zi"])。
     * 返回匹配加分：>0 表示匹配，0 表示不匹配。
     */
    /**
     * 针对平翘舌 (z/zh, c/ch, s/sh)、前后鼻音 (an/ang, en/eng, in/ing) 与 n/l 生成合法标准全拼变体，
     * 例如 sanchu -> ["shanchu", "sancu", "shancu", "sangchu", "shangchu"]。
     */
    private fun generateFuzzyFullPinyins(input: String, maxVariants: Int = 18): List<String> {
        val segs = segmentSyllables(input)
        if (segs.isEmpty() || segs.size > 5) return emptyList()
        // 仅当全部切分段都是完整音节（或至少首尾为有效音节）时生成精确全拼模糊变体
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

        // 1. 平翘舌互换 (s<->sh, z<->zh, c<->ch)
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

        // 2. 前后鼻音互换 (an<->ang, en<->eng, in<->ing)
        val nasal = when {
            syl.endsWith("ang") || syl.endsWith("eng") || syl.endsWith("ing") -> syl.dropLast(1)
            syl.endsWith("an") || syl.endsWith("en") || syl.endsWith("in") -> "${syl}g"
            else -> null
        }
        if (nasal != null && nasal in VALID_SYLLABLES) list.add(nasal)

        // 3. 平翘舌 + 前后鼻音同时模糊（如 sang <-> shan）
        if (retro != null) {
            val retroNasal = when {
                retro.endsWith("ang") || retro.endsWith("eng") || retro.endsWith("ing") -> retro.dropLast(1)
                retro.endsWith("an") || retro.endsWith("en") || retro.endsWith("in") -> "${retro}g"
                else -> null
            }
            if (retroNasal != null && retroNasal in VALID_SYLLABLES) list.add(retroNasal)
        }

        // 4. n <-> l 模糊音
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
                w.startsWith(q) -> {
                    // 避免单字母 q='z' 被错误当作与 zh 冲突或反过来；完整前缀匹配直接通过
                    bonus += if (q.length >= 2) 55 else 25
                }
                allowFuzzy && matchesFuzzySyllable(w, q) -> {
                    bonus += 12
                }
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

    fun query(rawInput: String, limit: Int = 60): List<PinyinCandidate> {
        val input = rawInput.lowercase().filter { it in 'a'..'z' }
        if (input.isEmpty() || !ensureOpen()) return emptyList()
        val database = db ?: return emptyList()

        val deepMode = limit > 60
        val exactLimit = if (deepMode) 140 else 45
        val initLimit = if (deepMode) 140 else 60
        val prefixLimit = if (deepMode) 80 else 35

        val bestMap = LinkedHashMap<String, PinyinCandidate>()

        fun putCandidate(word: String, consumed: Int, baseScore: Long) {
            val userBoost = (userFreqCache[word] ?: 0).toLong() * 60000L
            val total = baseScore + userBoost
            val prev = bestMap[word]
            if (prev == null || total > prev.score) {
                bestMap[word] = PinyinCandidate(word, consumed, total)
            }
        }

        // 1. 精确全拼匹配（最高优先级：如 dazi -> 打字, nihao -> 你好）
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

        // 1.5 模糊音直接全拼索引匹配（如 sanchu -> shanchu 删除, zidao -> zhidao 知道, cufang -> chufang 厨房, an/ang, en/eng, in/ing, n/l）
        // 直接命中 idx_full_py B-Tree 索引，毫秒级返回且不受 initials 扫描条数截断影响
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

        // 2. 百度级【简全混拼】匹配（如 dzi -> 打字/电子, daz -> 打字/大众, nhao -> 你好, zmle -> 怎么了, shji -> 手机）
        if (input.length in 2..16 && hasPySpacedColumn) {
            val mixedSegsList = generateMixedSegmentations(input, maxSegments = 6, maxResults = 6)
            val queriedInitKeys = HashSet<String>()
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

            for (segs in mixedSegsList) {
                if (segs.size < 2) continue
                val initKey = segs.joinToString("") { it.take(1) }
                // 纯单字母简拼交给步骤 3 处理，混拼只处理含至少一个 >=2 字母音节的方案
                if (initKey.length == input.length) continue
                queriedInitKeys.add(initKey)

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

                // 若精确混拼命中较少，再做一层平翘舌模糊匹配（如 dzi 也能带出 地址 di zhi）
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

        // 3. 精确简拼匹配（如 dz -> 打字/电子/大众, zh -> 之后/正好, zml -> 怎么了）
        database.rawQuery(
            "SELECT word, freq FROM words WHERE initials = ? ORDER BY freq DESC LIMIT $initLimit",
            arrayOf(input)
        ).use { c ->
            while (c.moveToNext()) {
                val w = c.getString(0)
                val f = c.getLong(1)
                putCandidate(w, input.length, 3_200_000_000L + f * 8L)
            }
        }

        // 3.5 混合声母简拼匹配（如 zhd -> 知道, shm -> 什么）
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
                        putCandidate(w, input.length, 2_500_000_000L + f * 6L)
                    }
                }
            }
        }

        // 4. 全拼前缀匹配（如输入 dazi 的前 3 字母 daz 或 xian -> 现在）
        val upperBound = nextPrefix(input)
        if (input.length >= 2 && bestMap.size < (if (deepMode) 90 else 25) && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE full_py >= ? AND full_py < ? ORDER BY freq DESC LIMIT $prefixLimit",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 1_700_000_000L + f * 5L)
                }
            }
        }

        if (input.length >= 2 && bestMap.size < (if (deepMode) 80 else 20) && upperBound != null) {
            database.rawQuery(
                "SELECT word, freq FROM words WHERE initials >= ? AND initials < ? ORDER BY freq DESC LIMIT $prefixLimit",
                arrayOf(input, upperBound)
            ).use { c ->
                while (c.moveToNext()) {
                    val w = c.getString(0)
                    val f = c.getLong(1)
                    putCandidate(w, input.length, 900_000_000L + f * 3L)
                }
            }
        }

        // 5. 动态规划 (DP) 整句解码 + 前缀逐词/单字兜底（支持长句全拼与混拼，如 woxiangdazi / wodzihk）
        if (input.length >= 2) {
            if (input.length >= 4) {
                val sentence = decodeSentenceDp(database, input)
                if (sentence != null && sentence.length >= 2 && !bestMap.containsKey(sentence)) {
                    putCandidate(sentence, input.length, 4_550_000_000L)
                }
            }

            // 前缀逐词切分：保证任意长输入都能选前词继续拼后半段
            val cutLimit = if (deepMode) 28 else 10
            for (cut in (input.length - 1) downTo 1) {
                val sub = input.substring(0, cut)
                var foundInCut = false

                // 5a. 精确全拼前缀词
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

                // 5b. 若为单字母声母（如 dzi 的前缀 d）或 zh/ch/sh，补充对应高频单字兜底，绝不出现无候选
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
        return ordered
    }

    /**
     * 拼音快捷出符号：
     * - 输入 dian（点）时，紧跟首候选后出现中等实心圆点 • (U+2022)
     * - 输入 dengyu / dengy / dyu / dy（等于）时，候选前排出现等号 =
     */
    private fun injectSymbolCandidates(
        input: String,
        ordered: MutableList<PinyinCandidate>,
        limit: Int
    ) {
        when (input) {
            "dian" -> {
                if (ordered.none { it.text == "\u2022" }) {
                    val pos = minOf(1, ordered.size)
                    ordered.add(pos, PinyinCandidate("\u2022", input.length, 5_000_000_000L))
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
     * 基于动态规划 (Viterbi DP) 的离线整句解码器：
     * 综合词长奖励与对数词频选出最自然的中文整句，同时支持句内夹杂混拼片段（如 wodz -> 我打字）。
     */
    private fun decodeSentenceDp(database: SQLiteDatabase, input: String): String? {
        val n = input.length
        if (n < 4 || n > 32) return null

        val dpScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val dpPrev = IntArray(n + 1) { -1 }
        val dpWord = arrayOfNulls<String>(n + 1)
        dpScore[0] = 0.0

        val exactCache = HashMap<String, Pair<String, Long>?>()

        fun lookupTopExact(sub: String): Pair<String, Long>? {
            if (exactCache.containsKey(sub)) return exactCache[sub]
            var hit: Pair<String, Long>? = null
            database.rawQuery(
                "SELECT word, freq FROM words WHERE full_py = ? ORDER BY freq DESC LIMIT 1",
                arrayOf(sub)
            ).use { c ->
                if (c.moveToFirst()) {
                    hit = c.getString(0) to c.getLong(1)
                }
            }
            exactCache[sub] = hit
            return hit
        }

        fun lookupTopMixed(sub: String): Pair<String, Long>? {
            if (!hasPySpacedColumn || sub.length !in 3..10) return null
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

        for (i in 0 until n) {
            if (dpScore[i] == Double.NEGATIVE_INFINITY) continue
            val maxSpan = minOf(16, n - i)
            for (span in 1..maxSpan) {
                val sub = input.substring(i, i + span)
                val hit = lookupTopExact(sub) ?: if (span in 3..8) lookupTopMixed(sub) else null
                if (hit != null) {
                    val (word, freq) = hit
                    val userBoost = if ((userFreqCache[word] ?: 0) > 0) 2.5 else 0.0
                    val stepScore = ln((freq + 10L).toDouble()) + word.length * 5.8 - 2.6 + userBoost
                    val candScore = dpScore[i] + stepScore
                    if (candScore > dpScore[i + span]) {
                        dpScore[i + span] = candScore
                        dpPrev[i + span] = i
                        dpWord[i + span] = word
                    }
                }
            }
            // 允许单字母声母作为最后一个或过渡字符的兜底（仅当无更优全拼路径时）
            val ch = input[i]
            if (ch in VALID_INITIAL_CHARS) {
                database.rawQuery(
                    "SELECT word, freq FROM words WHERE initials = ? AND length(word) = 1 ORDER BY freq DESC LIMIT 1",
                    arrayOf(ch.toString())
                ).use { c ->
                    if (c.moveToFirst()) {
                        val w = c.getString(0)
                        val f = c.getLong(1)
                        val candScore = dpScore[i] + ln((f + 10L).toDouble()) - 7.0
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

    @Synchronized
    fun close() {
        try {
            db?.close()
        } catch (_: Exception) {
        }
        db = null
    }
}
