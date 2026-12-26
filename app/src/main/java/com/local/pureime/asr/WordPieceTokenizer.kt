package com.local.pureime.asr

import java.io.File

data class WordPieceToken(
    val id: Int,
    val start: Int,
    val end: Int,
    val isSingleCjk: Boolean
)

/**
 * 纯 Kotlin BERT WordPiece 分词器：
 * - 严格保留每个 token 对应的原始字符区间 [start, end)
 * - 仅将单个汉字标为 isSingleCjk=true，确保纠错时英文(APP/ChatGPT)、数字、标点、Emoji 零误改
 */
class WordPieceTokenizer(vocabFile: File) {

    private val vocab = HashMap<String, Int>(24000)
    val idToToken: List<String>
    val padId: Int
    val unkId: Int
    val clsId: Int
    val sepId: Int
    val vocabSize: Int

    init {
        val list = ArrayList<String>(24000)
        vocabFile.bufferedReader(Charsets.UTF_8).useLines { seq ->
            var idx = 0
            for (raw in seq) {
                val tok = raw.trimEnd('\r', '\n')
                list.add(tok)
                if (!vocab.containsKey(tok)) {
                    vocab[tok] = idx
                }
                idx++
            }
        }
        idToToken = list
        vocabSize = list.size
        padId = vocab["[PAD]"] ?: 0
        unkId = vocab["[UNK]"] ?: 100
        clsId = vocab["[CLS]"] ?: 101
        sepId = vocab["[SEP]"] ?: 102
    }

    fun tokenize(text: String): List<WordPieceToken> {
        val out = ArrayList<WordPieceToken>(text.length)
        val n = text.length
        var i = 0
        while (i < n) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val nextI = i + charCount

            if (charCount == 1) {
                val ch = text[i]
                when {
                    isWhitespace(ch) -> {
                        i = nextI
                    }
                    isCjkChar(ch) -> {
                        val id = vocab[ch.toString()] ?: unkId
                        out.add(WordPieceToken(id = id, start = i, end = nextI, isSingleCjk = true))
                        i = nextI
                    }
                    isBertPunctuation(ch) -> {
                        val id = vocab[ch.toString()] ?: unkId
                        out.add(WordPieceToken(id = id, start = i, end = nextI, isSingleCjk = false))
                        i = nextI
                    }
                    else -> {
                        val wordStart = i
                        var j = i
                        while (j < n) {
                            val cp2 = text.codePointAt(j)
                            val cc2 = Character.charCount(cp2)
                            if (cc2 == 1) {
                                val c2 = text[j]
                                if (isWhitespace(c2) || isCjkChar(c2) || isBertPunctuation(c2)) {
                                    break
                                }
                                j += cc2
                            } else {
                                break
                            }
                        }
                        if (j == wordStart) {
                            out.add(WordPieceToken(id = unkId, start = wordStart, end = nextI, isSingleCjk = false))
                            i = nextI
                        } else {
                            emitWordPiece(text, wordStart, j, out)
                            i = j
                        }
                    }
                }
            } else {
                // Emoji 或增补平面字符：保持原样占位不参与汉字替换
                out.add(WordPieceToken(id = unkId, start = i, end = nextI, isSingleCjk = false))
                i = nextI
            }
        }
        return out
    }

    private fun emitWordPiece(text: String, start: Int, end: Int, out: MutableList<WordPieceToken>) {
        val rawLower = text.substring(start, end).lowercase()
        if (rawLower.isEmpty() || rawLower.length > 64) {
            out.add(WordPieceToken(id = unkId, start = start, end = end, isSingleCjk = false))
            return
        }
        val subIds = ArrayList<Int>(4)
        var pos = 0
        var matchedAll = true
        while (pos < rawLower.length) {
            var matchId = -1
            var matchEnd = -1
            var curEnd = rawLower.length
            while (curEnd > pos) {
                val sub = if (pos == 0) {
                    rawLower.substring(pos, curEnd)
                } else {
                    "##" + rawLower.substring(pos, curEnd)
                }
                val found = vocab[sub]
                if (found != null) {
                    matchId = found
                    matchEnd = curEnd
                    break
                }
                curEnd--
            }
            if (matchId < 0) {
                matchedAll = false
                break
            }
            subIds.add(matchId)
            pos = matchEnd
        }
        if (!matchedAll || subIds.isEmpty()) {
            out.add(WordPieceToken(id = unkId, start = start, end = end, isSingleCjk = false))
        } else {
            for (sid in subIds) {
                out.add(WordPieceToken(id = sid, start = start, end = end, isSingleCjk = false))
            }
        }
    }

    companion object {
        fun isCjkChar(ch: Char): Boolean {
            return ch in '\u4e00'..'\u9fff' ||
                ch in '\u3400'..'\u4dbf' ||
                ch in '\uf900'..'\ufaff'
        }

        private fun isWhitespace(ch: Char): Boolean {
            return ch.isWhitespace() || ch == '\u00a0' || ch == '\u3000'
        }

        private fun isBertPunctuation(ch: Char): Boolean {
            val code = ch.code
            if (code in 33..47 || code in 58..64 || code in 91..96 || code in 123..126) {
                return true
            }
            return when (Character.getType(ch)) {
                Character.CONNECTOR_PUNCTUATION.toInt(),
                Character.DASH_PUNCTUATION.toInt(),
                Character.START_PUNCTUATION.toInt(),
                Character.END_PUNCTUATION.toInt(),
                Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
                Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt(),
                Character.MATH_SYMBOL.toInt(),
                Character.CURRENCY_SYMBOL.toInt() -> true
                else -> false
            }
        }
    }
}
