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
     * extraChineseQueries 由 PinyinEngine 自动提供（例如输入 xin 时同时带入 ["心", "新", "信"]），
     * 精确词匹配权重远高于前缀模糊匹配，确保输入 心/xin 时红心 ❤️ 排在首位。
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
            q == "aixin" || q == "heart" || cleanChinese.firstOrNull() == "心" || cleanChinese.firstOrNull() == "红心"

        val scored = ArrayList<Pair<Int, EmojiEntry>>()
        for (entry in allEmojis) {
            var score = scoreDirectQuery(entry, q)

            // 同步匹配拼音解码出的高频中文词（首候选权重最高，如 xin -> 心）
            for ((idx, zh) in cleanChinese.withIndex()) {
                val zhScore = scoreChineseTerm(entry, zh, isPrimary = (idx == 0))
                if (zhScore > score) score = zhScore
            }

            // 经典红心 ❤️ / 心形家族在搜 心/红心/xin/heart 时确保置顶不被冷门前缀词挤出
            if (isHeartQuery && score > 0) {
                if (entry.emoji == "❤️" || entry.emoji == "❤") {
                    score += 220
                } else if (entry.nameZh.contains("心") && entry.category == 0) {
                    score += 60
                }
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

    private fun scoreChineseTerm(entry: EmojiEntry, zh: String, isPrimary: Boolean): Int {
        val nameLower = entry.nameZh.lowercase()
        val bonus = if (isPrimary) 0 else -180
        val base = when {
            nameLower == zh -> 1020
            matchesExactToken(entry.keywordsLower, zh) -> 940
            nameLower.contains(zh) -> 860
            entry.keywordsLower.contains(zh) -> 600
            else -> 0
        }
        return if (base > 0) maxOf(100, base + bonus) else 0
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
