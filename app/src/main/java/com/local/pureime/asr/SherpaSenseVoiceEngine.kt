package com.local.pureime.asr

import android.content.Context
import android.content.res.AssetManager
import com.local.pureime.data.OfflineAssetExtractor
import com.local.pureime.security.CryptoStore
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * SenseVoice-Small (INT8) 纯离线语音引擎封装：
 * - 通过反射对接 sherpa-onnx AAR，避免不同 Kotlin 编译器版本导致的元数据兼容报错
 * - 懒加载 + 闲置 3 分钟自动 release()，防切银行/微信时被系统杀后台
 * - 内置 SenseVoice 标点/数字规整 (ITN) + 本地 AES 加密同音纠错表
 */
class SherpaSenseVoiceEngine(private val context: Context) {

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
            setProp(modelConfig, listOf("setNumThreads"), "numThreads", minOf(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(2)))
            setProp(modelConfig, listOf("setProvider"), "provider", "cpu")
            setProp(modelConfig, listOf("setDebug"), "debug", false)

            val featConfig = createDefaultInstance("com.k2fsa.sherpa.onnx.FeatureConfig")
            setProp(featConfig, listOf("setSampleRate"), "sampleRate", VoiceRecorder.SAMPLE_RATE)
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
            releaseMethod = recClass.methods.firstOrNull { it.name == "release" && it.parameterCount == 0 }

            Result.success(Unit)
        } catch (e: Throwable) {
            val root = e.cause ?: e
            Result.failure(RuntimeException("语音引擎初始化失败: ${root.javaClass.simpleName}: ${root.message}", root))
        }
    }

    @Synchronized
    fun transcribe(samples: FloatArray): Result<String> {
        if (samples.isEmpty()) return Result.success("")
        val rec = recognizerObj ?: return Result.failure(IllegalStateException("引擎尚未加载"))
        return try {
            val stream = createStreamMethod!!.invoke(rec)!!
            try {
                val accept = stream.javaClass.getMethod(
                    "acceptWaveform",
                    FloatArray::class.java,
                    Int::class.javaPrimitiveType
                )
                accept.invoke(stream, samples, VoiceRecorder.SAMPLE_RATE)
                decodeMethod!!.invoke(rec, stream)
                val resultObj = getResultMethod!!.invoke(rec, stream)!!
                val rawText = readResultText(resultObj)
                val cleaned = postProcessText(rawText)
                Result.success(cleaned)
            } finally {
                // 识别完立刻释放底层流并覆零音频数组
                try {
                    stream.javaClass.methods.firstOrNull { it.name == "release" && it.parameterCount == 0 }
                        ?.invoke(stream)
                } catch (_: Exception) {
                }
                samples.fill(0f)
            }
        } catch (e: Throwable) {
            samples.fill(0f)
            val root = e.cause ?: e
            Result.failure(RuntimeException("离线识别失败: ${root.message}", root))
        }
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
            it.name == "getText" && it.parameterCount == 0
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
        // 优先匹配 (AssetManager, OfflineRecognizerConfig) 并传入 null 走本地绝对路径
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
        val noArg = clazz.constructors.firstOrNull { it.parameterCount == 0 }
        if (noArg != null) {
            return noArg.newInstance()
        }
        // 兼容 Kotlin 合成默认参数构造器 (..., int mask, DefaultConstructorMarker)
        val synth: Constructor<*> = clazz.constructors.firstOrNull { c ->
            val types = c.parameterTypes
            types.size >= 2 && types.last().name.contains("DefaultConstructorMarker")
        } ?: throw NoSuchMethodException("未找到 $className 默认构造器")

        val types = synth.parameterTypes
        val args = arrayOfNulls<Any>(types.size)
        for (i in 0 until types.size - 2) {
            args[i] = defaultPrimitiveValue(types[i])
        }
        args[types.size - 2] = -1 // 全部参数采用 Kotlin 默认值
        args[types.size - 1] = null
        return synth.newInstance(*args)
    }

    private fun defaultPrimitiveValue(type: Class<*>): Any? {
        return when (type) {
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            Float::class.javaPrimitiveType -> 0f
            Double::class.javaPrimitiveType -> 0.0
            Boolean::class.javaPrimitiveType -> false
            Byte::class.javaPrimitiveType -> 0.toByte()
            Short::class.javaPrimitiveType -> 0.toShort()
            Char::class.javaPrimitiveType -> '\u0000'
            else -> null
        }
    }

    private fun setProp(target: Any, setterNames: List<String>, fieldName: String, value: Any) {
        val clazz = target.javaClass
        for (name in setterNames) {
            val m = clazz.methods.firstOrNull { method ->
                method.name == name && method.parameterCount == 1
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
