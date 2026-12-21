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

    private val particleChatSupplement = listOf(
        "呀", "啊", "呢", "嘛", "吧", "宝宝", "宝贝", "老婆", "老公", "媳妇",
        "姐姐", "哥哥", "妹妹", "弟弟", "小可爱", "亲爱的", "朋友", "兄弟", "姐妹",
        "没事吧", "真的吗", "好不好", "可以吗", "我知道了", "谢谢", "好的", "嗯嗯",
        "一会儿", "现在", "今天", "明天", "怎么回事", "哈哈", "辛苦了", "加油",
        "晚安", "早安", "拜拜", "抱抱", "么么哒"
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

    @Synchronized
    fun ensureOpen(): Boolean {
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

    fun predict(textBeforeCursor: String, lastCommittedWord: String?, limit: Int = 45): List<String> {
        val cleaned = extractTrailingCjk(textBeforeCursor)
        val anchor = if (!lastCommittedWord.isNullOrEmpty() && isAllCjk(lastCommittedWord)) {
            lastCommittedWord
        } else {
            cleaned
        }
        if (cleaned.isEmpty() && anchor.isEmpty()) return emptyList()

        val result = LinkedHashSet<String>()

        val queryKeys = LinkedHashSet<String>()
        if (anchor.isNotEmpty() && anchor.length <= 6) queryKeys.add(anchor)
        for (len in minOf(4, cleaned.length) downTo 1) {
            queryKeys.add(cleaned.substring(cleaned.length - len))
        }

        for (k in queryKeys) {
            customMap[k]?.forEach {
                if (result.size < limit) result.add(it)
            }
        }

        for (k in queryKeys) {
            val learned = userBigrams[k] ?: continue
            learned.entries.sortedByDescending { it.value }.forEach { (nxt, _) ->
                if (result.size < limit) result.add(nxt)
            }
        }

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

        if (result.size < 36 && cleaned.isNotEmpty()) {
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
