package com.local.pureime.predict

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.LruCache
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.security.CryptoStore

class PredictEngine(private val context: Context) {

    private val dbLock = Any()
    @Volatile
    private var closed: Boolean = false
    private var db: SQLiteDatabase? = null
    @Volatile
    private var hasTrigramsTable: Boolean = false
    @Volatile
    private var customMap: Map<String, List<String>> = emptyMap()
    @Volatile
    private var userBigrams: Map<String, Map<String, Int>> = emptyMap()

    // 毫秒级转移分数缓存，供 PinyinEngine 做上下文候选词重排与 DP 整句打分
    private val transitionCache = LruCache<String, Map<String, Int>>(96)
    private val predictResultCache = LruCache<String, List<String>>(96)

    private val particleChatSupplement = listOf(
        "？", "呀", "啊", "呢", "嘛", "吧", "没事吧？", "真的吗？", "怎么回事？",
        "好不好？", "可以吗？", "我知道了", "谢谢", "好的", "嗯嗯",
        "宝宝", "宝贝", "老婆", "老公", "媳妇", "姐姐", "哥哥", "朋友", "兄弟",
        "一会儿", "现在", "今天", "明天", "哈哈", "辛苦了", "加油", "晚安", "早安"
    )

    private val deNounSupplement = listOf(
        "时候", "地方", "事情", "东西", "人", "话", "问题", "意思", "感觉", "心情",
        "样子", "时间", "生活", "工作", "朋友", "家人", "手机", "电脑", "天气", "消息",
        "结果", "原因", "办法", "机会", "选择", "建议", "安排", "计划", "目标", "想法",
        "习惯", "态度", "方式", "体验", "效果", "内容", "细节", "位置", "价格", "质量"
    )

    private val degreeAdjSupplement = listOf(
        "好", "棒", "厉害", "开心", "高兴", "舒服", "方便", "不错", "漂亮", "可爱",
        "好看", "好吃", "好玩", "重要", "简单", "容易", "麻烦", "难", "累", "忙",
        "快", "慢", "多", "少", "大", "小", "远", "近", "热", "冷",
        "认真", "仔细", "清楚", "明白", "合适", "正常", "稳", "准", "强", "赞"
    )

    private val generalChineseSupplement = listOf(
        "的", "了", "吗", "呢", "呀", "啊", "吧", "是", "在", "有",
        "不", "没", "也", "就", "都", "还", "很", "太", "真", "可以",
        "好", "行", "好的", "没事", "知道", "觉得", "喜欢", "需要", "应该", "可能",
        "现在", "今天", "明天", "一下", "一点", "真的", "正好", "已经", "马上", "一起"
    )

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
                context, "predict.db", "db/predict.db", forceReextract = forceReextract
            )
            val opened = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            val valid = opened.rawQuery("SELECT 1 FROM bigrams LIMIT 1", null).use { it.moveToFirst() }
            if (!valid) {
                opened.close()
                OfflineAssetExtractor.invalidate(context, "db/predict.db")
                return false
            }
            var hasTri = false
            opened.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='trigrams'",
                null
            ).use { c ->
                hasTri = c.moveToFirst()
            }
            hasTrigramsTable = hasTri
            db = opened
            reloadUserData()
            true
        } catch (_: Exception) {
            OfflineAssetExtractor.invalidate(context, "db/predict.db")
            false
        }
    }

    fun reloadUserData() {
        customMap = CryptoStore.loadCustomPredictMap(context)
        userBigrams = CryptoStore.loadUserBigrams(context)
        synchronized(predictResultCache) {
            predictResultCache.evictAll()
        }
    }

    /**
     * 增量更新内存中的个人 Bigram（避免每次选词后全量清空 predictResultCache 导致按空格预测延迟与闪动）。
     */
    fun recordLearnedBigramInMemory(prev: String, next: String) {
        if (prev.isEmpty() || next.isEmpty()) return
        val updated = HashMap<String, Map<String, Int>>(userBigrams.size + 1)
        updated.putAll(userBigrams)
        val inner = HashMap<String, Int>(updated[prev] ?: emptyMap())
        inner[next] = (inner[next] ?: 0) + 1
        updated[prev] = inner
        userBigrams = updated
        synchronized(predictResultCache) {
            val snapshot = predictResultCache.snapshot()
            for (k in snapshot.keys) {
                if (k.contains(prev)) {
                    predictResultCache.remove(k)
                }
            }
        }
    }

    /**
     * 纯内存零阻塞缓存命中查询（供按空格选词上屏时同帧无缝切换联想栏，消除延迟闪动）。
     */
    fun getCachedPrediction(textBeforeCursor: String, lastCommittedWord: String?, limit: Int = 45): List<String>? {
        val cleaned = extractTrailingCjk(textBeforeCursor)
        val anchor = if (!lastCommittedWord.isNullOrEmpty() && isAllCjk(lastCommittedWord)) {
            lastCommittedWord
        } else {
            cleaned
        }
        if (cleaned.isEmpty() && anchor.isEmpty()) return null
        val cacheKey = "$cleaned|$anchor|$limit"
        synchronized(predictResultCache) {
            return predictResultCache.get(cacheKey)
        }
    }

    fun countPairs(): Int {
        synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return 0
            val database = db ?: return 0
            return try {
                val b = database.rawQuery("SELECT COUNT(*) FROM bigrams", null).use {
                    if (it.moveToFirst()) it.getInt(0) else 0
                }
                val t = if (hasTrigramsTable) {
                    database.rawQuery("SELECT COUNT(*) FROM trigrams", null).use {
                        if (it.moveToFirst()) it.getInt(0) else 0
                    }
                } else 0
                b + t
            } catch (_: Exception) {
                0
            }
        }
    }

    /**
     * 供 PinyinEngine 实时调用的上下文转移打分器（带 LRU 缓存，单次调用 <0.1ms）：
     * 同时参考用户个人习惯 Bigram 与离线基础 Bigram 权重。
     */
    fun scoreTransition(prev: String, candidate: String): Int {
        if (prev.isEmpty() || candidate.isEmpty()) return 0
        var best = 0
        val userHit = userBigrams[prev]?.get(candidate) ?: 0
        if (userHit > 0) {
            best = maxOf(best, 80000 + userHit * 15000)
        }
        val dbMap = getOrLoadBigramMap(prev)
        val dbHit = dbMap[candidate] ?: 0
        if (dbHit > best) best = dbHit
        return best
    }

    private fun getOrLoadBigramMap(prev: String): Map<String, Int> {
        if (closed) return emptyMap()
        synchronized(transitionCache) {
            transitionCache.get(prev)?.let { return it }
        }
        val map = HashMap<String, Int>(48)
        synchronized(dbLock) {
            if (closed || !ensureOpenLocked()) return emptyMap()
            val database = db ?: return emptyMap()
            try {
                database.rawQuery(
                    "SELECT next, weight FROM bigrams WHERE prev = ? ORDER BY weight DESC LIMIT 45",
                    arrayOf(prev)
                ).use { c ->
                    while (c.moveToNext()) {
                        map[c.getString(0)] = c.getInt(1)
                    }
                }
            } catch (_: Exception) {
                return emptyMap()
            }
        }
        synchronized(transitionCache) {
            transitionCache.put(prev, map)
        }
        return map
    }

    /**
     * 多级智能聊天与上下文联想预测：
     * 1. 用户自定义联想置顶
     * 2. 用户个人输入习惯 Bigram
     * 3. 2 词 Trigram 深度语境预测（例如 今天+天气 -> 真好/怎么样？）
     * 4. 离线 Bigram + 真实中文聊天自然续写（例如 怎么了 -> 怎么了？/怎么回事？/怎么突然这样？/发生什么事情了？/你怎么了？）
     * 5. 语境语义补齐
     */
    fun predict(textBeforeCursor: String, lastCommittedWord: String?, limit: Int = 45): List<String> {
        val cleaned = extractTrailingCjk(textBeforeCursor)
        val anchor = if (!lastCommittedWord.isNullOrEmpty() && isAllCjk(lastCommittedWord)) {
            lastCommittedWord
        } else {
            cleaned
        }
        if (cleaned.isEmpty() && anchor.isEmpty()) return emptyList()

        val cacheKey = "$cleaned|${anchor}|$limit"
        synchronized(predictResultCache) {
            predictResultCache.get(cacheKey)?.let { return it }
        }

        val scored = LinkedHashMap<String, Long>()

        fun addCand(word: String, score: Long) {
            if (word.isEmpty() || word == anchor) return
            val prev = scored[word]
            if (prev == null || score > prev) {
                scored[word] = score
            }
        }

        val queryKeys = LinkedHashSet<String>()
        if (anchor.isNotEmpty() && anchor.length <= 6) queryKeys.add(anchor)
        for (len in minOf(4, cleaned.length) downTo 1) {
            queryKeys.add(cleaned.substring(cleaned.length - len))
        }

        // 1. 用户自定义联想（最高优先）
        for (k in queryKeys) {
            customMap[k]?.forEachIndexed { idx, nxt ->
                addCand(nxt, 90_000_000L - idx * 50_000L)
            }
        }

        // 2. 本地加密个人习惯学习
        for ((kIdx, k) in queryKeys.withIndex()) {
            val learned = userBigrams[k] ?: continue
            val keyBoost = if (kIdx == 0) 2_000_000L else 0L
            learned.entries.sortedByDescending { it.value }.forEach { (nxt, cnt) ->
                addCand(nxt, 40_000_000L + keyBoost + cnt.toLong() * 500_000L)
            }
        }

        synchronized(dbLock) {
            if (!closed && ensureOpenLocked()) {
                val database = db
                if (database != null) {
                    // 3. 2 词 Trigram 上下文预测（优先匹配末尾 2+2、1+2、2+1、1+1 结构）
                    if (hasTrigramsTable && cleaned.length >= 2) {
                        val triKeys = buildTrigramKeys(cleaned)
                        for ((p2, p1) in triKeys) {
                            try {
                                database.rawQuery(
                                    "SELECT next, weight FROM trigrams WHERE prev2 = ? AND prev1 = ? ORDER BY weight DESC LIMIT 16",
                                    arrayOf(p2, p1)
                                ).use { c ->
                                    while (c.moveToNext()) {
                                        val nxt = c.getString(0)
                                        val w = c.getLong(1)
                                        addCand(nxt, 22_000_000L + w)
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }

                    // 4. 全中文离线 Bigram & 真实聊天自然续写（长前词优先于单字前词）
                    for (k in queryKeys) {
                        val lenBonus = k.length.toLong() * 2_500_000L
                        try {
                            database.rawQuery(
                                "SELECT next, weight FROM bigrams WHERE prev = ? ORDER BY weight DESC LIMIT ?",
                                arrayOf(k, (limit + 8).toString())
                            ).use { c ->
                                while (c.moveToNext()) {
                                    val nxt = c.getString(0)
                                    val w = c.getLong(1)
                                    addCand(nxt, 5_000_000L + lenBonus + w)
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }

        // 5. 语义平滑补齐，确保任何语境都有自然候选
        if (scored.size < 36 && cleaned.isNotEmpty()) {
            val lastChar = cleaned.last()
            val pool = when (lastChar) {
                '了', '吗', '呢', '啦', '呀', '啊', '嘛', '吧' -> particleChatSupplement
                '的', '之' -> deNounSupplement
                '很', '太', '真', '挺', '好', '超', '最', '更', '较', '颇' -> degreeAdjSupplement
                else -> generalChineseSupplement
            }
            for ((idx, item) in pool.withIndex()) {
                if (item != cleaned) {
                    addCand(item, 500_000L - idx * 5_000L)
                }
            }
        }

        val finalList = scored.entries
            .sortedByDescending { it.value }
            .take(limit)
            .map { it.key }

        synchronized(predictResultCache) {
            predictResultCache.put(cacheKey, finalList)
        }
        return finalList
    }

    private fun buildTrigramKeys(cleaned: String): List<Pair<String, String>> {
        val list = ArrayList<Pair<String, String>>(4)
        val n = cleaned.length
        if (n >= 4) list.add(cleaned.substring(n - 4, n - 2) to cleaned.substring(n - 2, n))
        if (n >= 3) {
            list.add(cleaned.substring(n - 3, n - 2) to cleaned.substring(n - 2, n))
            list.add(cleaned.substring(n - 3, n - 1) to cleaned.substring(n - 1, n))
        }
        if (n >= 2) list.add(cleaned.substring(n - 2, n - 1) to cleaned.substring(n - 1, n))
        return list
    }

    private fun extractTrailingCjk(text: String): String {
        if (text.isEmpty()) return ""
        val trimmed = text.trimEnd()
        var start = trimmed.length
        while (start > 0 && isCjk(trimmed[start - 1]) && (trimmed.length - start) < 10) {
            start--
        }
        return trimmed.substring(start)
    }

    private fun isAllCjk(s: String): Boolean = s.isNotEmpty() && s.all { isCjk(it) }

    private fun isCjk(ch: Char): Boolean = ch in '\u4e00'..'\u9fff'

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
