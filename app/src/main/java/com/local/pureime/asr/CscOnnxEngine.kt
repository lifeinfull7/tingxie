package com.local.pureime.asr

import android.content.Context
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.pinyin.PinyinEngine
import com.local.pureime.predict.PredictEngine
import java.io.File
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * 离线语音二遍纠错引擎（MacBERT4CSC INT8 ONNX + 音近 N-gram 联合门控）：
 * - 默认加载 APK 内置 assets/csc/csc_model.int8.onnx + vocab.txt
 * - 若用户在主界面导入了外挂模型（filesDir/csc/custom_model.onnx + custom_vocab.txt），自动优先使用外挂模型
 * - 严格按拼音声学相似度 + 词频/Bigram 置信度双重门控，仅改写同音/近音错字，绝不误改英文/数字/标点/自定义专有名词
 */
class CscOnnxEngine(private val context: Context) {

    companion object {
        private const val ASSET_MODEL = "csc/csc_model.int8.onnx"
        private const val ASSET_VOCAB = "csc/vocab.txt"
        private const val CUSTOM_MODEL_REL = "csc/custom_model.onnx"
        private const val CUSTOM_VOCAB_REL = "csc/custom_vocab.txt"
        private const val MAX_CONTENT_TOKENS = 118
        private const val TOP_K = 8

        private val CLAUSE_SPLITS = charArrayOf('。', '！', '？', '；', '，', ',', '!', '?', ';', '\n')
    }

    private enum class PhoneticTier {
        NONE,
        EXACT_HOMOPHONE,
        NEAR_FUZZY,
        NASAL_DROP
    }

    private val lock = Any()
    private var envObj: Any? = null
    private var sessionObj: Any? = null
    private var inputNames: Set<String> = emptySet()
    private var createTensorMethod: Method? = null
    private var runMethod: Method? = null
    private var resultGetMethod: Method? = null
    private var tensorGetInfoMethod: Method? = null
    private var tensorInfoGetShapeMethod: Method? = null
    private var tensorGetFloatBufferMethod: Method? = null
    private var closeSessionMethod: Method? = null
    private var closeTensorMethod: Method? = null
    private var closeResultMethod: Method? = null

    private var tokenizer: WordPieceTokenizer? = null
    private var loadedModelSignature: String = ""

    @Volatile
    var lastError: String? = null
        private set

    fun isBuiltInModelBundled(): Boolean {
        return OfflineAssetExtractor.assetExists(context, ASSET_MODEL) &&
            OfflineAssetExtractor.assetExists(context, ASSET_VOCAB)
    }

    fun hasCustomExternalModel(): Boolean {
        val m = File(context.filesDir, CUSTOM_MODEL_REL)
        val v = File(context.filesDir, CUSTOM_VOCAB_REL)
        return m.exists() && m.length() > 1024L && v.exists() && v.length() > 1024L
    }

    fun isModelAvailable(): Boolean = hasCustomExternalModel() || isBuiltInModelBundled()

    fun getActiveModelLabel(): String {
        return when {
            hasCustomExternalModel() -> {
                val mb = File(context.filesDir, CUSTOM_MODEL_REL).length() / (1024.0 * 1024.0)
                String.format("外挂自定义模型 (%.1f MB)", mb)
            }
            isBuiltInModelBundled() -> "MacBERT4CSC INT8 已内置"
            else -> "未内置（仅使用本地 N-gram 兜底）"
        }
    }

    private fun resolveModelAndVocabFiles(): Pair<File, File>? {
        val customM = File(context.filesDir, CUSTOM_MODEL_REL)
        val customV = File(context.filesDir, CUSTOM_VOCAB_REL)
        if (customM.exists() && customM.length() > 1024L && customV.exists() && customV.length() > 1024L) {
            return customM to customV
        }
        if (isBuiltInModelBundled()) {
            val mf = OfflineAssetExtractor.ensureFile(context, ASSET_MODEL, ASSET_MODEL)
            val vf = OfflineAssetExtractor.ensureFile(context, ASSET_VOCAB, ASSET_VOCAB)
            return mf to vf
        }
        return null
    }

    private fun ensureLoadedLocked(): Boolean {
        return try {
            val pair = resolveModelAndVocabFiles() ?: return false
            val (modelFile, vocabFile) = pair
            val sig = "${modelFile.absolutePath}:${modelFile.length()}:${modelFile.lastModified()}|${vocabFile.length()}:${vocabFile.lastModified()}"
            if (sessionObj != null && tokenizer != null && loadedModelSignature == sig) {
                return true
            }
            releaseLocked()

            val envClass = Class.forName("ai.onnxruntime.OrtEnvironment")
            val getEnv = envClass.getMethod("getEnvironment")
            val env = envObj ?: getEnv.invoke(null) ?: return false
            envObj = env

            val optsClass = Class.forName("ai.onnxruntime.OrtSession\$SessionOptions")
            val opts = optsClass.getDeclaredConstructor().newInstance()
            val setThreads = optsClass.methods.firstOrNull {
                it.name == "setIntraOpNumThreads" && it.parameterTypes.size == 1
            }
            val threads = minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
            setThreads?.invoke(opts, threads)

            val session = try {
                val createSess = envClass.getMethod("createSession", String::class.java, optsClass)
                createSess.invoke(env, modelFile.absolutePath, opts)
            } finally {
                try {
                    optsClass.getMethod("close").invoke(opts)
                } catch (_: Throwable) {
                }
            } ?: return false

            val sessClass = Class.forName("ai.onnxruntime.OrtSession")
            val getNamesMethod = sessClass.getMethod("getInputNames")
            @Suppress("UNCHECKED_CAST")
            val names = (getNamesMethod.invoke(session) as? Set<String>) ?: setOf("input_ids", "attention_mask", "token_type_ids")

            val tensorClass = Class.forName("ai.onnxruntime.OnnxTensor")
            val resClass = Class.forName("ai.onnxruntime.OrtSession\$Result")
            val infoClass = Class.forName("ai.onnxruntime.TensorInfo")

            createTensorMethod = tensorClass.getMethod(
                "createTensor",
                envClass,
                LongBuffer::class.java,
                LongArray::class.java
            )
            runMethod = sessClass.getMethod("run", Map::class.java)
            resultGetMethod = resClass.getMethod("get", Int::class.java)
            tensorGetInfoMethod = tensorClass.getMethod("getInfo")
            tensorInfoGetShapeMethod = infoClass.getMethod("getShape")
            tensorGetFloatBufferMethod = tensorClass.getMethod("getFloatBuffer")
            closeSessionMethod = sessClass.getMethod("close")
            closeTensorMethod = tensorClass.getMethod("close")
            closeResultMethod = resClass.getMethod("close")

            tokenizer = WordPieceTokenizer(vocabFile)
            sessionObj = session
            inputNames = names
            loadedModelSignature = sig
            lastError = null
            true
        } catch (e: Throwable) {
            val root = e.cause ?: e
            lastError = "${root.javaClass.simpleName}: ${root.message}"
            releaseLocked()
            false
        }
    }

    fun release() {
        synchronized(lock) {
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        val sess = sessionObj
        if (sess != null) {
            try {
                closeSessionMethod?.invoke(sess)
            } catch (_: Throwable) {
            }
        }
        sessionObj = null
        tokenizer = null
        loadedModelSignature = ""
    }

    /**
     * 对语音识别初稿执行二遍纠错：
     * 1. 若 ONNX 模型可用：执行 MacBERT4CSC 双向语义推理 + 拼音混淆门控 + N-gram 搭配加权
     * 2. 若 ONNX 不可用：执行保守的本地同音 N-gram 兜底
     */
    fun correct(
        text: String,
        pinyinEngine: PinyinEngine,
        predictEngine: PredictEngine
    ): String {
        if (text.length < 2) return text
        val protectedMask = buildProtectedMask(text, pinyinEngine.getCustomDictWords())
        var working = text

        val onnxRan = synchronized(lock) {
            if (ensureLoadedLocked()) {
                val tok = tokenizer
                val sess = sessionObj
                val env = envObj
                if (tok != null && sess != null && env != null) {
                    try {
                        working = runOnnxChunksLocked(
                            text = working,
                            protectedMask = protectedMask,
                            env = env,
                            sess = sess,
                            tok = tok,
                            pinyinEngine = pinyinEngine,
                            predictEngine = predictEngine
                        )
                        true
                    } catch (e: Throwable) {
                        lastError = e.cause?.message ?: e.message
                        false
                    }
                } else {
                    false
                }
            } else {
                false
            }
        }

        if (!onnxRan) {
            working = runNgramFallback(working, protectedMask, pinyinEngine, predictEngine)
        }
        return working
    }

    private fun buildProtectedMask(text: String, customWords: Set<String>): BooleanArray {
        val mask = BooleanArray(text.length)
        if (customWords.isEmpty()) return mask
        for (w in customWords) {
            var idx = text.indexOf(w)
            while (idx >= 0) {
                for (k in idx until minOf(text.length, idx + w.length)) {
                    mask[k] = true
                }
                idx = text.indexOf(w, idx + 1)
            }
        }
        return mask
    }

    private fun runOnnxChunksLocked(
        text: String,
        protectedMask: BooleanArray,
        env: Any,
        sess: Any,
        tok: WordPieceTokenizer,
        pinyinEngine: PinyinEngine,
        predictEngine: PredictEngine
    ): String {
        val allTokens = tok.tokenize(text)
        if (allTokens.isEmpty()) return text

        val chars = text.toCharArray()
        var chunkStart = 0
        while (chunkStart < allTokens.size) {
            var chunkEnd = minOf(allTokens.size, chunkStart + MAX_CONTENT_TOKENS)
            if (chunkEnd < allTokens.size) {
                var splitIdx = -1
                val minSearch = maxOf(chunkStart + 24, chunkEnd - 36)
                for (i in chunkEnd - 1 downTo minSearch) {
                    val t = allTokens[i]
                    if (t.end - t.start == 1 && text[t.start] in CLAUSE_SPLITS) {
                        splitIdx = i + 1
                        break
                    }
                }
                if (splitIdx > chunkStart) {
                    chunkEnd = splitIdx
                }
            }
            val subTokens = allTokens.subList(chunkStart, chunkEnd)
            applyOnnxChunkCorrection(chars, protectedMask, subTokens, env, sess, tok, pinyinEngine, predictEngine)
            chunkStart = chunkEnd
        }
        return String(chars)
    }

    private fun applyOnnxChunkCorrection(
        chars: CharArray,
        protectedMask: BooleanArray,
        tokens: List<WordPieceToken>,
        env: Any,
        sess: Any,
        tok: WordPieceTokenizer,
        pinyinEngine: PinyinEngine,
        predictEngine: PredictEngine
    ) {
        val seqLen = tokens.size + 2
        val inputIds = LongArray(seqLen)
        val attentionMask = LongArray(seqLen) { 1L }
        val tokenTypeIds = LongArray(seqLen)

        inputIds[0] = tok.clsId.toLong()
        for (i in tokens.indices) {
            inputIds[i + 1] = tokens[i].id.toLong()
        }
        inputIds[seqLen - 1] = tok.sepId.toLong()

        val feeds = LinkedHashMap<String, Any>(3)
        val shape = longArrayOf(1L, seqLen.toLong())
        var resObj: Any? = null
        try {
            if ("input_ids" in inputNames) {
                feeds["input_ids"] = makeLongTensor(env, inputIds, shape)
            }
            if ("attention_mask" in inputNames) {
                feeds["attention_mask"] = makeLongTensor(env, attentionMask, shape)
            }
            if ("token_type_ids" in inputNames) {
                feeds["token_type_ids"] = makeLongTensor(env, tokenTypeIds, shape)
            }
            if (feeds.isEmpty()) return

            resObj = runMethod?.invoke(sess, feeds) ?: return
            val valObj = resultGetMethod?.invoke(resObj, 0) ?: return
            val infoObj = tensorGetInfoMethod?.invoke(valObj) ?: return
            val outShape = tensorInfoGetShapeMethod?.invoke(infoObj) as? LongArray ?: return
            if (outShape.size != 3) return
            val outSeq = outShape[1].toInt()
            val outVocab = outShape[2].toInt()
            if (outSeq < seqLen || outVocab <= 0) return

            val fb = tensorGetFloatBufferMethod?.invoke(valObj) as? FloatBuffer ?: return
            val safeVocab = minOf(outVocab, tok.vocabSize)

            val proposed = CharArray(chars.size) { chars[it] }
            val topIds = IntArray(TOP_K)
            val topLogits = FloatArray(TOP_K)

            for (i in tokens.indices) {
                val tp = tokens[i]
                if (!tp.isSingleCjk) continue
                val charIdx = tp.start
                if (charIdx < 0 || charIdx >= chars.size || protectedMask[charIdx]) continue
                val origChar = chars[charIdx]
                if (!WordPieceTokenizer.isCjkChar(origChar)) continue

                val rowOffset = (i + 1) * outVocab
                if (rowOffset + safeVocab > fb.limit()) continue

                val origId = tp.id
                if (origId !in 0 until safeVocab) continue
                val origLogit = fb.get(rowOffset + origId)
                if (!origLogit.isFinite()) continue

                topLogits.fill(Float.NEGATIVE_INFINITY)
                topIds.fill(-1)
                for (v in 0 until safeVocab) {
                    val lv = fb.get(rowOffset + v)
                    if (!lv.isFinite() || lv <= origLogit + 1.4f) continue
                    if (lv <= topLogits[TOP_K - 1]) continue
                    var pos = TOP_K - 1
                    while (pos > 0 && lv > topLogits[pos - 1]) {
                        topLogits[pos] = topLogits[pos - 1]
                        topIds[pos] = topIds[pos - 1]
                        pos--
                    }
                    topLogits[pos] = lv
                    topIds[pos] = v
                }

                val origPys = pinyinEngine.lookupCharPinyins(origChar)
                if (origPys.isEmpty()) continue

                for (k in 0 until TOP_K) {
                    val candId = topIds[k]
                    if (candId < 0 || candId == origId) continue
                    val candTok = tok.idToToken[candId]
                    if (candTok.length != 1) continue
                    val candChar = candTok[0]
                    if (!WordPieceTokenizer.isCjkChar(candChar) || candChar == origChar) continue

                    val candPys = pinyinEngine.lookupCharPinyins(candChar)
                    val tier = classifyPhoneticMatch(origPys, candPys)
                    if (tier == PhoneticTier.NONE) continue

                    val margin = topLogits[k] - origLogit
                    val baseThreshold = when (tier) {
                        PhoneticTier.EXACT_HOMOPHONE -> 2.5f
                        PhoneticTier.NEAR_FUZZY -> 3.2f
                        PhoneticTier.NASAL_DROP -> 3.5f
                        PhoneticTier.NONE -> 999f
                    }
                    val hasContextSupport = hasWordOrBigramSupport(
                        chars, charIdx, origChar, candChar, pinyinEngine, predictEngine
                    )
                    val effectiveThreshold = if (hasContextSupport) baseThreshold - 0.8f else baseThreshold
                    if (margin >= effectiveThreshold) {
                        proposed[charIdx] = candChar
                        break
                    }
                }
            }

            for (idx in chars.indices) {
                chars[idx] = proposed[idx]
            }
        } finally {
            if (resObj != null) {
                try {
                    closeResultMethod?.invoke(resObj)
                } catch (_: Throwable) {
                }
            }
            for (tensor in feeds.values) {
                try {
                    closeTensorMethod?.invoke(tensor)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun makeLongTensor(env: Any, data: LongArray, shape: LongArray): Any {
        val buf = ByteBuffer.allocateDirect(data.size * 8)
            .order(ByteOrder.nativeOrder())
            .asLongBuffer()
        buf.put(data)
        buf.flip()
        return createTensorMethod?.invoke(null, env, buf, shape)
            ?: throw IllegalStateException("createTensor returned null")
    }

    private fun hasWordOrBigramSupport(
        chars: CharArray,
        idx: Int,
        origChar: Char,
        candChar: Char,
        pinyinEngine: PinyinEngine,
        predictEngine: PredictEngine
    ): Boolean {
        if (idx > 0 && WordPieceTokenizer.isCjkChar(chars[idx - 1])) {
            val prev = chars[idx - 1]
            val origW = "$prev$origChar"
            val candW = "$prev$candChar"
            val origFreq = pinyinEngine.lookupWordFreq(origW)
            val candFreq = pinyinEngine.lookupWordFreq(candW)
            if (candFreq >= 5000L && candFreq > origFreq * 3L) return true
            val bOrig = predictEngine.scoreTransition(prev.toString(), origChar.toString())
            val bCand = predictEngine.scoreTransition(prev.toString(), candChar.toString())
            if (bCand > 5000 && bCand > bOrig * 3) return true
        }
        if (idx + 1 < chars.size && WordPieceTokenizer.isCjkChar(chars[idx + 1])) {
            val next = chars[idx + 1]
            val origW = "$origChar$next"
            val candW = "$candChar$next"
            val origFreq = pinyinEngine.lookupWordFreq(origW)
            val candFreq = pinyinEngine.lookupWordFreq(candW)
            if (candFreq >= 5000L && candFreq > origFreq * 3L) return true
            if (idx + 2 < chars.size && WordPieceTokenizer.isCjkChar(chars[idx + 2])) {
                val tail2 = "${chars[idx + 1]}${chars[idx + 2]}"
                val biOrig = predictEngine.scoreTransition(origW, tail2)
                val biCand = predictEngine.scoreTransition(candW, tail2)
                if (biCand > 5000 && biCand > biOrig * 3) return true
            }
        }
        return false
    }

    private fun runNgramFallback(
        text: String,
        protectedMask: BooleanArray,
        pinyinEngine: PinyinEngine,
        predictEngine: PredictEngine
    ): String {
        val chars = text.toCharArray()
        var i = 0
        while (i + 1 < chars.size) {
            if (!protectedMask[i] && !protectedMask[i + 1] &&
                WordPieceTokenizer.isCjkChar(chars[i]) && WordPieceTokenizer.isCjkChar(chars[i + 1])
            ) {
                val origPair = "${chars[i]}${chars[i + 1]}"
                val origFreq = pinyinEngine.lookupWordFreq(origPair)
                if (origFreq < 2000L) {
                    val tokens = pinyinEngine.inferPinyinTokens(origPair)
                    if (tokens != null && tokens.size == 2) {
                        val fullPy = tokens[0] + tokens[1]
                        val cands = pinyinEngine.lookupWordsByPinyin(fullPy, limit = 6)
                        val rightCtx = if (i + 3 < chars.size && WordPieceTokenizer.isCjkChar(chars[i + 2]) && WordPieceTokenizer.isCjkChar(chars[i + 3])) {
                            "${chars[i + 2]}${chars[i + 3]}"
                        } else ""
                        val best = cands.firstOrNull { (w, f) ->
                            w.length == 2 && w != origPair && f >= 80000L && (
                                (rightCtx.isEmpty() && origFreq == 0L && f >= 180000L) ||
                                    (rightCtx.isNotEmpty() && predictEngine.scoreTransition(w, rightCtx) > predictEngine.scoreTransition(origPair, rightCtx) * 4)
                                )
                        }
                        if (best != null) {
                            chars[i] = best.first[0]
                            chars[i + 1] = best.first[1]
                            i += 2
                            continue
                        }
                    }
                }
            }
            i++
        }
        return String(chars)
    }

    private fun classifyPhoneticMatch(origPys: Set<String>, candPys: Set<String>): PhoneticTier {
        var best = PhoneticTier.NONE
        for (a in origPys) {
            for (b in candPys) {
                if (a == b) return PhoneticTier.EXACT_HOMOPHONE
                if (normalizeFuzzy(a) == normalizeFuzzy(b)) {
                    if (best < PhoneticTier.NEAR_FUZZY) best = PhoneticTier.NEAR_FUZZY
                    continue
                }
                if (isNasalDropPair(a, b)) {
                    if (best < PhoneticTier.NASAL_DROP) best = PhoneticTier.NASAL_DROP
                }
            }
        }
        return best
    }

    private fun normalizeFuzzy(raw: String): String {
        var s = raw
        if (s.startsWith("zh")) s = "z" + s.substring(2)
        else if (s.startsWith("ch")) s = "c" + s.substring(2)
        else if (s.startsWith("sh")) s = "s" + s.substring(2)
        else if (s.startsWith("l")) s = "n" + s.substring(1)
        else if (s.startsWith("r")) s = "n" + s.substring(1)
        else if (s.startsWith("h")) s = "f" + s.substring(1)

        if (s.endsWith("ng")) s = s.dropLast(1)
        if (s.endsWith("ve")) s = s.dropLast(2) + "ue"
        if (s == "uo") s = "o"
        return s
    }

    private fun isNasalDropPair(a: String, b: String): Boolean {
        val na = normalizeFuzzy(a)
        val nb = normalizeFuzzy(b)
        val (shorter, longer) = if (na.length <= nb.length) na to nb else nb to na
        if (longer == shorter + "n") {
            return shorter.endsWith("a") || shorter.endsWith("ia") || shorter.endsWith("ua") ||
                shorter.endsWith("e") || shorter.endsWith("i")
        }
        return false
    }
}
