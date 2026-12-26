package com.local.pureime.asr

import android.content.Context
import android.content.res.AssetManager
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.security.CryptoStore
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import kotlin.math.sqrt

class SherpaSenseVoiceEngine(private val context: Context) {

    companion object {
        private const val SR = VoiceRecorder.SAMPLE_RATE
        // SenseVoice 有效窗口达 25~28 秒：提升单段窗口至 24 秒，减少不必要的切分误识
        private const val MAX_SINGLE_CHUNK_SAMPLES = SR * 24
        private const val MIN_SPLIT_OFFSET = SR * 14
        private const val MAX_SPLIT_OFFSET = SR * 25
        private const val CHUNK_ZERO_PAD = SR / 4 // 每段首尾补 250ms 零静音
        private const val CHUNK_FADE = 320        // 20ms 平滑淡入淡出
    }

    private var recognizerObj: Any? = null
    private var createStreamMethod: Method? = null
    private var decodeMethod: Method? = null
    private var getResultMethod: Method? = null
    private var releaseMethod: Method? = null

    @Volatile
    var lastError: String? = null
        private set

    private val tagRegex = Regex("<\\|[^|]+\\|>")
    private val cjkSpaceRegex = Regex("([\\u4e00-\\u9fff])\\s+([\\u4e00-\\u9fff])")
    private val dupPunctRegex = Regex("([，。！？；：,.!?;:])\\1+")
    private val leadingPunctRegex = Regex("^[，。、；：！？,.!?;:…·\\s]+")
    private val meaningfulCharRegex = Regex("[\\u4e00-\\u9fffA-Za-z0-9]")

    fun isModelBundled(): Boolean {
        return OfflineAssetExtractor.assetExists(context, "asr/model.int8.onnx") &&
            OfflineAssetExtractor.assetExists(context, "asr/tokens.txt")
    }

    fun isLoaded(): Boolean = recognizerObj != null

    @Synchronized
    fun ensureLoaded(onStatus: (String) -> Unit): Result<Unit> {
        if (recognizerObj != null) return Result.success(Unit)
        return try {
            onStatus("首次准备离线语音模型...")
            val modelFile = OfflineAssetExtractor.ensureFile(
                context, "asr/model.int8.onnx", "asr/model.int8.onnx"
            )
            val tokensFile = OfflineAssetExtractor.ensureFile(
                context, "asr/tokens.txt", "asr/tokens.txt"
            )

            onStatus("加载 SenseVoice 离线引擎...")
            val svConfig = createDefaultInstance("com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig")
            setProp(svConfig, listOf("setModel"), "model", modelFile.absolutePath)
            setProp(svConfig, listOf("setLanguage"), "language", "zh")
            setProp(
                svConfig,
                listOf("setUseInverseTextNormalization", "setUseItn"),
                "useInverseTextNormalization",
                true
            )

            val modelConfig = createDefaultInstance("com.k2fsa.sherpa.onnx.OfflineModelConfig")
            setProp(modelConfig, listOf("setSenseVoice"), "senseVoice", svConfig)
            setProp(modelConfig, listOf("setTokens"), "tokens", tokensFile.absolutePath)
            setProp(
                modelConfig,
                listOf("setNumThreads"),
                "numThreads",
                minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(2))
            )
            setProp(modelConfig, listOf("setProvider"), "provider", "cpu")
            setProp(modelConfig, listOf("setDebug"), "debug", false)

            val featConfig = createDefaultInstance("com.k2fsa.sherpa.onnx.FeatureConfig")
            setProp(featConfig, listOf("setSampleRate"), "sampleRate", SR)
            setProp(featConfig, listOf("setFeatureDim"), "featureDim", 80)

            val recConfig = createDefaultInstance("com.k2fsa.sherpa.onnx.OfflineRecognizerConfig")
            setProp(recConfig, listOf("setFeatConfig", "setFeat"), "featConfig", featConfig)
            setProp(recConfig, listOf("setModelConfig"), "modelConfig", modelConfig)

            val recClass = Class.forName("com.k2fsa.sherpa.onnx.OfflineRecognizer")
            val recInstance = instantiateRecognizer(recClass, recConfig)

            val streamClass = Class.forName("com.k2fsa.sherpa.onnx.OfflineStream")
            recognizerObj = recInstance
            createStreamMethod = recClass.getMethod("createStream")
            decodeMethod = recClass.getMethod("decode", streamClass)
            getResultMethod = recClass.getMethod("getResult", streamClass)
            releaseMethod = recClass.methods.firstOrNull {
                it.name == "release" && it.parameterTypes.isEmpty()
            }

            lastError = null
            Result.success(Unit)
        } catch (e: Throwable) {
            var root: Throwable = e
            while (root.cause != null && root.cause !== root) {
                root = root.cause!!
            }
            val detail = root.message?.takeIf { it.isNotBlank() } ?: e.message?.takeIf { it.isNotBlank() } ?: "无详细信息"
            val errMsg = "语音引擎初始化失败: ${root.javaClass.simpleName}: $detail"
            lastError = errMsg
            Result.failure(RuntimeException(errMsg, root))
        }
    }

    @Synchronized
    fun transcribe(
        samples: FloatArray,
        toSimplifiedNormalizer: ((String) -> String)? = null,
        onChunkProgress: ((current: Int, total: Int) -> Unit)? = null
    ): Result<String> {
        if (samples.isEmpty()) return Result.success("")
        val rec = recognizerObj ?: return Result.failure(IllegalStateException("引擎尚未加载"))

        val chunks = splitLongAudio(samples)
        val merged = StringBuilder()

        return try {
            for (idx in chunks.indices) {
                val chunk = chunks[idx]
                if (chunks.size > 1) {
                    onChunkProgress?.invoke(idx + 1, chunks.size)
                }
                val part = decodeSingleChunk(rec, chunk)
                chunk.fill(0f)
                if (part.isNotEmpty()) {
                    if (merged.isNotEmpty()) {
                        val lastCh = merged[merged.length - 1]
                        val firstCh = part[0]
                        // 拼接分段时避免相邻重复标点，且中文段间不塞多余空格
                        if (isPunct(lastCh) && isPunct(firstCh)) {
                            merged.append(part.substring(1))
                        } else if (lastCh in 'a'..'z' || lastCh in 'A'..'Z') {
                            if (firstCh in 'a'..'z' || firstCh in 'A'..'Z') merged.append(' ')
                            merged.append(part)
                        } else {
                            merged.append(part)
                        }
                    } else {
                        merged.append(part)
                    }
                }
            }
            val finalText = postProcessText(merged.toString(), toSimplifiedNormalizer)
            Result.success(finalText)
        } catch (e: Throwable) {
            val root = e.cause ?: e
            Result.failure(RuntimeException("离线识别失败: ${root.message}", root))
        } finally {
            samples.fill(0f)
            for (c in chunks) {
                c.fill(0f)
            }
        }
    }

    private fun decodeSingleChunk(rec: Any, chunk: FloatArray): String {
        if (chunk.isEmpty()) return ""
        val stream = createStreamMethod!!.invoke(rec)!!
        return try {
            val accept = stream.javaClass.getMethod(
                "acceptWaveform",
                FloatArray::class.java,
                Int::class.java
            )
            accept.invoke(stream, chunk, SR)
            decodeMethod!!.invoke(rec, stream)
            val resultObj = getResultMethod!!.invoke(rec, stream)!!
            val rawText = readResultText(resultObj)
            tagRegex.replace(rawText, "").trim()
        } finally {
            try {
                stream.javaClass.methods.firstOrNull {
                    it.name == "release" && it.parameterTypes.isEmpty()
                }?.invoke(stream)
            } catch (_: Exception) {
            }
        }
    }

    private fun splitLongAudio(samples: FloatArray): List<FloatArray> {
        if (samples.size <= MAX_SINGLE_CHUNK_SAMPLES) {
            return listOf(samples.copyOf())
        }
        val list = ArrayList<FloatArray>()
        var start = 0
        val win = 1600
        val step = 800

        while (start < samples.size) {
            val remain = samples.size - start
            if (remain <= MAX_SINGLE_CHUNK_SAMPLES) {
                list.add(padChunkWithFade(samples.copyOfRange(start, samples.size)))
                break
            }
            val searchStart = start + MIN_SPLIT_OFFSET
            val searchEnd = minOf(samples.size - win, start + MAX_SPLIT_OFFSET)
            var bestCut = minOf(samples.size, start + MAX_SINGLE_CHUNK_SAMPLES)
            var minRms = Float.MAX_VALUE

            var pos = searchStart
            while (pos < searchEnd) {
                var sumSq = 0.0
                for (i in pos until pos + win) {
                    val v = samples[i]
                    sumSq += (v * v).toDouble()
                }
                val rms = sqrt(sumSq / win).toFloat()
                if (rms < minRms) {
                    minRms = rms
                    bestCut = pos + win / 2
                }
                pos += step
            }
            if (bestCut <= start + SR) {
                bestCut = minOf(samples.size, start + MAX_SINGLE_CHUNK_SAMPLES)
            }
            list.add(padChunkWithFade(samples.copyOfRange(start, bestCut)))
            start = bestCut
        }
        return list
    }

    private fun padChunkWithFade(chunk: FloatArray): FloatArray {
        val fade = minOf(CHUNK_FADE, chunk.size / 4)
        for (i in 0 until fade) {
            val k = i.toFloat() / fade
            chunk[i] *= k
            chunk[chunk.size - 1 - i] *= k
        }
        val out = FloatArray(CHUNK_ZERO_PAD + chunk.size + CHUNK_ZERO_PAD)
        System.arraycopy(chunk, 0, out, CHUNK_ZERO_PAD, chunk.size)
        chunk.fill(0f)
        return out
    }

    @Synchronized
    fun release() {
        val rec = recognizerObj ?: return
        try {
            releaseMethod?.invoke(rec)
        } catch (_: Exception) {
        }
        recognizerObj = null
    }

    /**
     * 精准普通话识别文本规整（消除 SenseVoice INT8 常见 ~2% 格式/杂字误差）：
     * 1. 清除残留标签、句首误出标点与连续重复标点
     * 2. 清除相邻汉字之间的误出空格（保留英文单词间空格）
     * 3. 紧邻汉字的半角标点转全角（保护小数点 3.14 等数字格式）
     * 4. 简体模式下消除模型偶发混出的繁体字（如 這/麼/為/說/點）
     */
    private fun postProcessText(raw: String, toSimplifiedNormalizer: ((String) -> String)?): String {
        var text = tagRegex.replace(raw, "").trim()
        if (text.isEmpty()) return ""

        // 连续两次清除相邻汉字间的误出空格（处理如 "今 天 天 气"）
        text = cjkSpaceRegex.replace(text, "$1$2")
        text = cjkSpaceRegex.replace(text, "$1$2")

        // 紧邻中文的半角标点规整为中文全角标点
        text = normalizeCjkPunctuation(text)
        text = dupPunctRegex.replace(text, "$1")
        text = leadingPunctRegex.replace(text, "").trim()

        // 若未识别出任何有效汉字/字母/数字（例如只输出孤立句号“。”或标点），严格留空不输出
        if (text.isEmpty() || !meaningfulCharRegex.containsMatchIn(text)) {
            return ""
        }

        // 简体模式下通过本地 OpenCC 消除偶发混出的繁体字
        if (toSimplifiedNormalizer != null && text.isNotEmpty()) {
            text = toSimplifiedNormalizer(text)
        }

        // 若用户主动在设置中开启了自定义语音替换表，再应用替换
        val replaces = CryptoStore.loadVoiceReplacePairs(context)
        for ((from, to) in replaces) {
            if (text.contains(from)) {
                text = text.replace(from, to)
            }
        }
        if (text.isBlank() || !meaningfulCharRegex.containsMatchIn(text)) {
            return ""
        }
        return text
    }

    private fun normalizeCjkPunctuation(input: String): String {
        val sb = StringBuilder(input.length)
        val n = input.length
        for (i in 0 until n) {
            val ch = input[i]
            val prev = if (i > 0) input[i - 1] else '\u0000'
            val next = if (i + 1 < n) input[i + 1] else '\u0000'
            val nearCjk = isCjk(prev) || isCjk(next)
            val mapped = if (nearCjk) {
                when (ch) {
                    ',' -> '，'
                    '?' -> '？'
                    '!' -> '！'
                    ';' -> '；'
                    ':' -> '：'
                    '.' -> if (prev in '0'..'9' && next in '0'..'9') '.' else '。'
                    else -> ch
                }
            } else {
                ch
            }
            sb.append(mapped)
        }
        return sb.toString()
    }

    private fun isCjk(ch: Char): Boolean = ch in '\u4e00'..'\u9fff'

    private fun isPunct(ch: Char): Boolean {
        return ch == '，' || ch == '。' || ch == '！' || ch == '？' || ch == '；' || ch == '：' ||
            ch == ',' || ch == '.' || ch == '!' || ch == '?' || ch == ';' || ch == ':'
    }

    private fun readResultText(resultObj: Any): String {
        val getText = resultObj.javaClass.methods.firstOrNull {
            it.name == "getText" && it.parameterTypes.isEmpty()
        }
        if (getText != null) {
            return (getText.invoke(resultObj) as? String).orEmpty()
        }
        val field = resultObj.javaClass.declaredFields.firstOrNull { it.name == "text" }
        if (field != null) {
            field.isAccessible = true
            return (field.get(resultObj) as? String).orEmpty()
        }
        return resultObj.toString()
    }

    private fun instantiateRecognizer(recClass: Class<*>, recConfig: Any): Any {
        val twoArg = recClass.constructors.firstOrNull { ctor ->
            ctor.parameterTypes.size == 2 &&
                AssetManager::class.java.isAssignableFrom(ctor.parameterTypes[0]) &&
                ctor.parameterTypes[1].isAssignableFrom(recConfig.javaClass)
        }
        if (twoArg != null) {
            return twoArg.newInstance(null, recConfig)
        }
        val oneArg = recClass.constructors.firstOrNull { ctor ->
            ctor.parameterTypes.size == 1 &&
                ctor.parameterTypes[0].isAssignableFrom(recConfig.javaClass)
        }
        if (oneArg != null) {
            return oneArg.newInstance(recConfig)
        }
        throw NoSuchMethodException("未找到匹配的 OfflineRecognizer 构造函数")
    }

    private fun createDefaultInstance(className: String): Any {
        val clazz = Class.forName(className)
        val noArg = clazz.constructors.firstOrNull { it.parameterTypes.isEmpty() }
        if (noArg != null) {
            return noArg.newInstance()
        }
        val synth: Constructor<*> = clazz.constructors.firstOrNull { c ->
            val types = c.parameterTypes
            types.size >= 2 && types.last().name.contains("DefaultConstructorMarker")
        } ?: throw NoSuchMethodException("未找到 $className 默认构造器")

        val types = synth.parameterTypes
        val args = arrayOfNulls<Any>(types.size)
        for (i in 0 until types.size - 2) {
            args[i] = defaultPrimitiveValue(types[i])
        }
        args[types.size - 2] = -1
        args[types.size - 1] = null
        return synth.newInstance(*args)
    }

    private fun defaultPrimitiveValue(type: Class<*>): Any? {
        return when (type) {
            Int::class.java -> 0
            Long::class.java -> 0L
            Float::class.java -> 0f
            Double::class.java -> 0.0
            Boolean::class.java -> false
            Byte::class.java -> 0.toByte()
            Short::class.java -> 0.toShort()
            Char::class.java -> '\u0000'
            else -> null
        }
    }

    private fun setProp(target: Any, setterNames: List<String>, fieldName: String, value: Any) {
        val clazz = target.javaClass
        for (name in setterNames) {
            val m = clazz.methods.firstOrNull { method ->
                method.name == name && method.parameterTypes.size == 1
            }
            if (m != null) {
                m.invoke(target, value)
                return
            }
        }
        val f = clazz.declaredFields.firstOrNull { it.name == fieldName }
        if (f != null) {
            f.isAccessible = true
            f.set(target, value)
        }
    }
}
