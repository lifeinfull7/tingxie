package com.local.pureime.asr

import android.content.Context
import android.content.res.AssetManager
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.security.CryptoStore
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import kotlin.math.sqrt

/**
 * SenseVoice-Small (INT8) 纯离线语音引擎：
 * - 新增【长语音智能能量谷底分段解码】：超过 18 秒的长普通话自动在停顿气口切分（每段 12~20 秒），
 *   逐段解码后无缝拼接，彻底解决长句只识别开头、后半段丢失的问题
 * - 默认严格原样输出识别结果，不自动纠错改字（仅当用户主动开启替换表时才应用）
 */
class SherpaSenseVoiceEngine(private val context: Context) {

    companion object {
        private const val SR = VoiceRecorder.SAMPLE_RATE
        private const val MAX_SINGLE_CHUNK_SAMPLES = SR * 18
        private const val MIN_SPLIT_OFFSET = SR * 11
        private const val MAX_SPLIT_OFFSET = SR * 19
    }

    private var recognizerObj: Any? = null
    private var createStreamMethod: Method? = null
    private var decodeMethod: Method? = null
    private var getResultMethod: Method? = null
    private var releaseMethod: Method? = null

    private val tagRegex = Regex("<\\|[^|]+\\|>")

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

            Result.success(Unit)
        } catch (e: Throwable) {
            val root = e.cause ?: e
            Result.failure(RuntimeException("语音引擎初始化失败: ${root.javaClass.simpleName}: ${root.message}", root))
        }
    }

    @Synchronized
    fun transcribe(
        samples: FloatArray,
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
                    merged.append(part)
                }
            }
            val finalText = postProcessText(merged.toString())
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

    /**
     * 超过 18 秒的长普通话：在 11s~19s 区间内寻找音量最低的气口停顿点切分，
     * 保证每段都在 SenseVoice 最佳识别窗口内，完整识别到最后一个字。
     */
    private fun splitLongAudio(samples: FloatArray): List<FloatArray> {
        if (samples.size <= MAX_SINGLE_CHUNK_SAMPLES) {
            return listOf(samples.copyOf())
        }
        val list = ArrayList<FloatArray>()
        var start = 0
        val win = 1600 // 100ms 能量检测窗
        val step = 800 // 50ms 步进

        while (start < samples.size) {
            val remain = samples.size - start
            if (remain <= MAX_SINGLE_CHUNK_SAMPLES) {
                list.add(samples.copyOfRange(start, samples.size))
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
            list.add(samples.copyOfRange(start, bestCut))
            start = bestCut
        }
        return list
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

    private fun postProcessText(raw: String): String {
        var text = tagRegex.replace(raw, "").trim()
        if (text.isEmpty()) return ""
        // 严格尊重“不能自动纠错”：仅当用户在主界面主动开启替换表时才执行替换
        val replaces = CryptoStore.loadVoiceReplacePairs(context)
        for ((from, to) in replaces) {
            if (text.contains(from)) {
                text = text.replace(from, to)
            }
        }
        return text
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
