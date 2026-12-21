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

    fun getCategory(cat: Int): List<EmojiEntry> {
        ensureLoaded()
        return byCategory[cat].orEmpty()
    }

    /**
     * 支持中文词（笑/猫/中国/问号/火箭）、全拼（xiao/kaixin/huojian）、简拼（kx/zg/hj）、
     * 英文（smile/heart/flag/cat）和数字（1/2/10）毫秒级离线搜索。
     */
    fun search(rawQuery: String, limit: Int = 58): List<EmojiEntry> {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        if (!ensureLoaded()) return emptyList()

        val scored = ArrayList<Pair<Int, EmojiEntry>>()
        for (entry in allEmojis) {
            var score = 0
            when {
                entry.emoji == q -> score = 1000
                entry.nameZh.equals(q, ignoreCase = true) -> score = 900
                entry.nameZh.lowercase().contains(q) -> score = 700
                entry.keywordsLower.contains(q) -> score = 500
                entry.pinyin.isNotEmpty() && matchesTokenPrefix(entry.pinyin, q) -> score = 450
                entry.initials.isNotEmpty() && matchesTokenPrefix(entry.initials, q) -> score = 380
                entry.pinyin.contains(q) -> score = 250
            }
            if (score > 0) {
                scored.add(score to entry)
            }
        }
        return scored.sortedByDescending { it.first }.take(limit).map { it.second }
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
