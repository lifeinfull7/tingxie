package com.local.pureime.predict

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.security.CryptoStore

class PredictEngine(private val context: Context) {

    private var db: SQLiteDatabase? = null
    @Volatile
    private var customMap: Map<String, List<String>> = emptyMap()
    @Volatile
    private var userBigrams: Map<String, Map<String, Int>> = emptyMap()

    // 针对任意中文句尾词性的自然语义补全池（当生僻词精准命中不足 35 条时平滑补齐）
    private val particleChatSupplement = listOf(
        "呀", "啊", "呢", "嘛", "吧", "宝宝", "宝贝", "老婆", "老公", "媳妇",
        "姐姐", "哥哥", "妹妹", "弟弟", "小可爱", "亲爱的", "朋友", "兄弟", "姐妹",
        "没事吧", "真的吗", "好不好", "可以吗", "我知道了", "谢谢", "好的", "嗯嗯",
        "一会儿", "现在", "今天", "明天", "怎么回事", "哈哈", "辛苦了", "加油"
    )

    private val deNounSupplement = listOf(
        "时候", "地方", "事情", "东西", "人", "话", "问题", "意思", "感觉", "心情",
        "样子", "时间", "生活", "工作", "朋友", "家人", "手机", "电脑", "天气", "消息",
        "结果", "原因", "办法", "机会", "选择", "建议", "安排", "计划", "目标", "想法",
        "习惯", "态度", "方式", "体验", "效果"
    )

    private val degreeAdjSupplement = listOf(
        "好", "棒", "厉害", "开心", "高兴", "舒服", "方便", "不错", "漂亮", "可爱",
        "好看", "好吃", "好玩", "重要", "简单", "容易", "麻烦", "难", "累", "忙",
        "快", "慢", "多", "少", "大", "小", "远", "近", "热", "冷",
        "认真", "仔细", "清楚", "明白", "合适", "正常"
    )

    private val generalChineseSupplement = listOf(
        "的", "了", "吗", "呢", "呀", "啊", "吧", "是", "在", "有",
        "不", "没", "也", "就", "都", "还", "很", "太", "真", "可以",
        "好", "行", "好的", "没事", "知道", "觉得", "喜欢", "需要", "应该", "可能",
        "现在", "今天", "明天", "一下", "一点"
    )

    @Synchronized
    fun ensureOpen(): Boolean {
        if (db?.isOpen == true) return true
        return try {
            val dbFile = OfflineAssetExtractor.ensureFile(context, "predict.db", "db/predict.db")
            db = SQLiteDatabase.openDatabase(
                dbFile.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            )
            reloadUserData()
            true
        } catch (_: Exception) {
            false
        }
    }

    fun reloadUserData() {
        customMap = CryptoStore.loadCustomPredictMap(context)
        userBigrams = CryptoStore.loadUserBigrams(context)
    }

    fun countPairs(): Int {
        if (!ensureOpen()) return 0
        val database = db ?: return 0
        return try {
            database.rawQuery("SELECT COUNT(*) FROM bigrams", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        } catch (_: Exception) {
            0
        }
    }

    /**
     * 基于光标前上下文（任意中文词/句尾）实时返回 35~40 个下文联想词。
     * 多级检索顺序：
     * 1. 用户自定义联想表（最高优先级）
     * 2. 本地加密个人输入习惯 Bigram
     * 3. 全中文离线 SQLite Bigram 精确匹配（依次尝试末尾 4/3/2/1 字）
     * 4. 句尾语境平滑补齐，确保任何中文词后都有丰富候选
     */
    fun predict(textBeforeCursor: String, lastCommittedWord: String?, limit: Int = 38): List<String> {
        val cleaned = extractTrailingCjk(textBeforeCursor)
        val anchor = if (!lastCommittedWord.isNullOrEmpty() && isAllCjk(lastCommittedWord)) {
            lastCommittedWord
        } else {
            cleaned
        }
        if (cleaned.isEmpty() && anchor.isEmpty()) return emptyList()

        val result = LinkedHashSet<String>()

        // 生成由长到短的候选检索键（覆盖刚上屏整词 + 末尾4/3/2/1字）
        val queryKeys = LinkedHashSet<String>()
        if (anchor.isNotEmpty() && anchor.length <= 6) queryKeys.add(anchor)
        for (len in minOf(4, cleaned.length) downTo 1) {
            queryKeys.add(cleaned.substring(cleaned.length - len))
        }

        // 1. 用户自定义联想
        for (k in queryKeys) {
            customMap[k]?.forEach {
                if (result.size < limit) result.add(it)
            }
        }

        // 2. 本地加密个人习惯学习
        for (k in queryKeys) {
            val learned = userBigrams[k] ?: continue
            learned.entries.sortedByDescending { it.value }.forEach { (nxt, _) ->
                if (result.size < limit) result.add(nxt)
            }
        }

        // 3. 全中文离线 SQLite 联想库（百万级切分关联 + 口语增强）
        if (ensureOpen()) {
            val database = db
            if (database != null) {
                for (k in queryKeys) {
                    if (result.size >= limit) break
                    val remain = limit - result.size
                    database.rawQuery(
                        "SELECT next FROM bigrams WHERE prev = ? ORDER BY weight DESC LIMIT ?",
                        arrayOf(k, (remain + 10).toString())
                    ).use { c ->
                        while (c.moveToNext() && result.size < limit) {
                            val nxt = c.getString(0)
                            if (nxt.isNotEmpty() && nxt != k) {
                                result.add(nxt)
                            }
                        }
                    }
                }
            }
        }

        // 4. 若遇冷门词仍不足 32 条，按句尾字语义自然补齐
        if (result.size < 32 && cleaned.isNotEmpty()) {
            val lastChar = cleaned.last()
            val pool = when (lastChar) {
                '了', '吗', '呢', '啦', '呀', '啊', '嘛', '吧' -> particleChatSupplement
                '的', '之' -> deNounSupplement
                '很', '太', '真', '挺', '好', '超', '最', '更', '较', '颇' -> degreeAdjSupplement
                else -> generalChineseSupplement
            }
            for (item in pool) {
                if (result.size >= limit) break
                if (item != cleaned) result.add(item)
            }
        }

        return result.toList()
    }

    private fun extractTrailingCjk(text: String): String {
        if (text.isEmpty()) return ""
        val trimmed = text.trimEnd()
        var start = trimmed.length
        while (start > 0 && isCjk(trimmed[start - 1]) && (trimmed.length - start) < 8) {
            start--
        }
        return trimmed.substring(start)
    }

    private fun isAllCjk(s: String): Boolean = s.isNotEmpty() && s.all { isCjk(it) }

    private fun isCjk(ch: Char): Boolean = ch in '\u4e00'..'\u9fff'

    @Synchronized
    fun close() {
        try {
            db?.close()
        } catch (_: Exception) {
        }
        db = null
    }
}
