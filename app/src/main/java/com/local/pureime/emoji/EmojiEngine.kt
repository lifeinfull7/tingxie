package com.local.pureime.emoji

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.local.pureime.data.OfflineAssetExtractor

data class EmojiEntry(
    val emoji: String,
    val category: Int,
    val nameZh: String,
    val keywordsLower: String,
    val pinyin: String,
    val initials: String
)

class EmojiEngine(private val context: Context) {

    companion object {
        const val CAT_RECENT = -1
        val CATEGORY_TABS: List<Pair<Int, String>> = listOf(
            CAT_RECENT to "🕒",
            0 to "😀",
            1 to "👋",
            2 to "🐾",
            3 to "🍔",
            4 to "🚗",
            5 to "⚽",
            6 to "💡",
            7 to "💯",
            8 to "🚩"
        )
        val CATEGORY_NAMES: Map<Int, String> = mapOf(
            CAT_RECENT to "最近使用的表情符号",
            0 to "表情与情绪",
            1 to "人物与手势",
            2 to "动物与自然",
            3 to "食物与饮料",
            4 to "旅行与地点",
            5 to "活动与运动",
            6 to "物品与工具",
            7 to "符号与数字",
            8 to "国家与旗帜"
        )

        // 核心心形表情家族（按视觉常用度排序，搜 心/xin/爱心/红心/heart 时全部紧跟红心 ❤️ 排在最前）
        private val CORE_HEART_ORDER: Map<String, Int> = linkedMapOf(
            "❤️" to 0, "❤" to 0,
            "🩷" to 1, "🧡" to 2, "💛" to 3, "💚" to 4, "💙" to 5, "🩵" to 6,
            "💜" to 7, "🖤" to 8, "🩶" to 9, "🤍" to 10, "🤎" to 11,
            "💔" to 12, "❤️‍🔥" to 13, "❤️‍🩹" to 14, "💕" to 15, "💞" to 16,
            "💓" to 17, "💗" to 18, "💖" to 19, "💘" to 20, "💝" to 21,
            "❣️" to 22, "❣" to 22, "💟" to 23, "♥️" to 24, "♥" to 24,
            "🫶" to 25, "💌" to 26, "🥰" to 27, "😍" to 28, "😘" to 29
        )
    }

    @Volatile
    private var loaded = false
    private var allEmojis: List<EmojiEntry> = emptyList()
    private var byCategory: Map<Int, List<EmojiEntry>> = emptyMap()

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loaded && allEmojis.isNotEmpty()) return true
        return loadInternal(forceReextract = false) || loadInternal(forceReextract = true)
    }

    private fun loadInternal(forceReextract: Boolean): Boolean {
        return try {
            val dbFile = OfflineAssetExtractor.ensureFile(
                context, "emoji.db", "db/emoji.db", forceReextract = forceReextract
            )
            val db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            val list = ArrayList<EmojiEntry>(2000)
            db.use { database ->
                database.rawQuery(
                    "SELECT emoji, category, name_zh, keywords, pinyin, initials FROM emojis ORDER BY category, sort_order",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        list.add(
                            EmojiEntry(
                                emoji = c.getString(0),
                                category = c.getInt(1),
                                nameZh = c.getString(2).orEmpty(),
                                keywordsLower = c.getString(3).orEmpty().lowercase(),
                                pinyin = c.getString(4).orEmpty().lowercase(),
                                initials = c.getString(5).orEmpty().lowercase()
                            )
                        )
                    }
                }
            }
            if (list.isEmpty()) {
                OfflineAssetExtractor.invalidate(context, "db/emoji.db")
                return false
            }
            allEmojis = list
            byCategory = list.groupBy { it.category }
            loaded = true
            true
        } catch (_: Exception) {
            OfflineAssetExtractor.invalidate(context, "db/emoji.db")
            false
        }
    }

    fun countAll(): Int {
        ensureLoaded()
        return allEmojis.size
    }

    fun getAll(): List<EmojiEntry> {
        ensureLoaded()
        return allEmojis
    }

    fun getCategory(cat: Int): List<EmojiEntry> {
        ensureLoaded()
        return byCategory[cat].orEmpty()
    }

    /**
     * 支持中文词（心/红心/笑/猫/中国/问号/火箭）、全拼（xin/hongxin/xiao）、简拼（hx/kx/zg）、
     * 英文（heart/smile/flag）和数字（1/2/10）毫秒级离线搜索。
     */
    fun search(
        rawQuery: String,
        extraChineseQueries: List<String> = emptyList(),
        limit: Int = 58
    ): List<EmojiEntry> {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        if (!ensureLoaded()) return emptyList()

        val cleanChinese = extraChineseQueries
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() && it != q }
            .distinct()

        val isHeartQuery = q == "心" || q == "红心" || q == "爱心" || q == "xin" || q == "hongxin" ||
            q == "aixin" || q == "heart" || cleanChinese.contains("心") || cleanChinese.contains("红心") ||
            cleanChinese.contains("爱心")

        val isExplicitFlagQuery = q.contains("旗") || q.contains("国") || q.contains("flag") ||
            q == "zg" || q.length >= 5 || cleanChinese.any { it.length >= 2 && (it.contains("国") || it.contains("旗")) }

        val scored = ArrayList<Pair<Int, EmojiEntry>>()
        for (entry in allEmojis) {
            var score = scoreDirectQuery(entry, q)

            // 同步匹配拼音解码出的高频中文词（使用温和顺位衰减，避免同音字“新”压垮“心”）
            for ((idx, zh) in cleanChinese.withIndex()) {
                val zhScore = scoreChineseTerm(entry, zh, rankIdx = idx)
                if (zhScore > score) score = zhScore
            }

            // 搜 心/xin/红心/爱心/heart 时：把全部心形及相关表情聚拢到最前面，按常用心形顺序整齐排列
            if (isHeartQuery) {
                val coreOrder = CORE_HEART_ORDER[entry.emoji] ?: CORE_HEART_ORDER[entry.emoji.replace("\ufe0f", "")]
                val isHeartRelated = coreOrder != null ||
                    (entry.category != 8 && (entry.nameZh.contains("心") || entry.keywordsLower.contains("心") || entry.keywordsLower.contains("heart")))
                if (coreOrder != null) {
                    // 红心 ❤️ 1500，其余彩色心/心碎/双心/跳动的心等 1470~1410，绝对高于任何非心形表情和国旗
                    val heartScore = if (coreOrder == 0) 1500 else (1470 - coreOrder * 2)
                    if (heartScore > score) score = heartScore
                } else if (isHeartRelated) {
                    val relatedScore = maxOf(score, 1180)
                    score = relatedScore
                }
            }

            // 非明确搜国家/国旗时，适度降低国旗分类 (cat==8) 权重，避免“新”字国旗抢占前排
            if (score > 0 && entry.category == 8 && !isExplicitFlagQuery) {
                score = maxOf(100, score - 260)
            }

            if (score > 0) {
                scored.add(score to entry)
            }
        }
        return scored.sortedByDescending { it.first }.take(limit).map { it.second }
    }

    private fun scoreDirectQuery(entry: EmojiEntry, q: String): Int {
        val nameLower = entry.nameZh.lowercase()
        return when {
            entry.emoji == q -> 1200
            nameLower == q -> 1050
            matchesExactToken(entry.keywordsLower, q) -> 960
            nameLower.contains(q) -> 880
            entry.pinyin.isNotEmpty() && matchesExactToken(entry.pinyin, q) -> 760
            entry.keywordsLower.contains(q) -> 620
            entry.pinyin.isNotEmpty() && matchesTokenPrefix(entry.pinyin, q) -> 420
            entry.initials.isNotEmpty() && matchesExactToken(entry.initials, q) -> 390
            entry.initials.isNotEmpty() && matchesTokenPrefix(entry.initials, q) -> 320
            entry.pinyin.contains(q) -> 200
            else -> 0
        }
    }

    private fun scoreChineseTerm(entry: EmojiEntry, zh: String, rankIdx: Int): Int {
        val nameLower = entry.nameZh.lowercase()
        val decay = minOf(rankIdx * 25, 120)
        val base = when {
            nameLower == zh -> 1020
            matchesExactToken(entry.keywordsLower, zh) -> 940
            nameLower.contains(zh) -> 860
            entry.keywordsLower.contains(zh) -> 620
            else -> 0
        }
        return if (base > 0) maxOf(100, base - decay) else 0
    }

    private fun matchesExactToken(spaceSeparated: String, q: String): Boolean {
        var start = 0
        val len = spaceSeparated.length
        while (start < len) {
            var end = spaceSeparated.indexOf(' ', start)
            if (end < 0) end = len
            if (end - start == q.length && spaceSeparated.regionMatches(start, q, 0, q.length)) {
                return true
            }
            start = end + 1
        }
        return false
    }

    private fun matchesTokenPrefix(spaceSeparated: String, q: String): Boolean {
        var start = 0
        val len = spaceSeparated.length
        while (start < len) {
            var end = spaceSeparated.indexOf(' ', start)
            if (end < 0) end = len
            if (end - start >= q.length && spaceSeparated.regionMatches(start, q, 0, q.length)) {
                return true
            }
            start = end + 1
        }
        return false
    }
}
