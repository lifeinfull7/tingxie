package com.local.pureime.asr

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 高精离线语音前端采集器（v1.0.17 识别准确率优化）：
 * 1. 自动挂载系统硬件 NoiseSuppressor 降噪（免额外权限，降低底噪干扰）
 * 2. 80Hz 一阶高通滤波：去除麦克风直流偏置、呼吸喷麦和手持低频震动
 * 3. 自动丢弃录音启动前 25ms 硬件 ADC 爆音瞬态 + 30ms 平滑淡入淡出
 * 4. 温和 RMS/峰值自适应归一化 (AGC)：将偏轻人声拉升至 SenseVoice 最佳动态范围
 * 5. 首尾补充 250ms 纯净零静音缓冲，显著降低首字/尾字误识别率
 * 全程纯内存流转，绝不落盘。
 */
class VoiceRecorder {

    companion object {
        const val SAMPLE_RATE = 16000
        private const val MAX_SECONDS = 90
        private const val MAX_SAMPLES = SAMPLE_RATE * MAX_SECONDS
        private const val SPEECH_RMS_THRESHOLD = 0.008f
        private const val TRIM_RMS_THRESHOLD = 0.0038f
        private const val AUTO_STOP_SILENCE_MS = 3500L
        private const val MIN_SPEECH_MS_BEFORE_AUTO_STOP = 900L
        private const val STARTUP_POP_DROP_SAMPLES = 400 // 25ms
        private const val SILENCE_PAD_SAMPLES = 4000     // 250ms
        private const val FADE_SAMPLES = 480             // 30ms
    }

    private val isRecording = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private val lock = Any()
    private var pcmBuffer = FloatArray(SAMPLE_RATE * 15)
    private var sampleCount = 0

    fun isActive(): Boolean = isRecording.get()

    @SuppressLint("MissingPermission")
    fun start(
        autoStopOnSilence: Boolean,
        onProgress: (seconds: Float, level: Float, speaking: Boolean) -> Unit,
        onAutoSilenceStop: () -> Unit,
        onError: (String) -> Unit
    ): Boolean {
        if (!isRecording.compareAndSet(false, true)) return false

        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBufBytes <= 0) {
            isRecording.set(false)
            onError("无法初始化麦克风缓冲")
            return false
        }

        // 优先使用 VOICE_RECOGNITION（很多旗舰机型针对语音识别调优了平坦频响与防失真），失败回退 MIC
        val recorder = tryCreateRecorder(MediaRecorder.AudioSource.VOICE_RECOGNITION, minBufBytes)
            ?: tryCreateRecorder(MediaRecorder.AudioSource.MIC, minBufBytes)

        if (recorder == null) {
            isRecording.set(false)
            onError("麦克风未就绪，请检查录音权限")
            return false
        }

        // 启用系统 DSP 硬件降噪器（若机型支持）
        noiseSuppressor = try {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(recorder.audioSessionId)?.apply {
                    enabled = true
                }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }

        synchronized(lock) {
            pcmBuffer = FloatArray(SAMPLE_RATE * 15)
            sampleCount = 0
        }

        audioRecord = recorder
        workerThread = Thread({
            val chunk = ShortArray(1600) // 100ms
            var hasHeardSpeech = false
            var speechDurationMs = 0L
            var trailingSilenceMs = 0L

            try {
                recorder.startRecording()
                while (isRecording.get()) {
                    val read = recorder.read(chunk, 0, chunk.size)
                    if (read <= 0) continue

                    var sumSq = 0.0
                    var reachedLimit = false
                    synchronized(lock) {
                        if (sampleCount + read > pcmBuffer.size) {
                            val newSize = minOf(MAX_SAMPLES, maxOf(pcmBuffer.size * 2, sampleCount + read))
                            if (newSize <= sampleCount) {
                                reachedLimit = true
                            } else {
                                pcmBuffer = pcmBuffer.copyOf(newSize)
                            }
                        }
                        if (!reachedLimit) {
                            val writable = minOf(read, pcmBuffer.size - sampleCount)
                            for (i in 0 until writable) {
                                val v = chunk[i] / 32768.0f
                                pcmBuffer[sampleCount + i] = v
                                sumSq += (v * v).toDouble()
                            }
                            sampleCount += writable
                        }
                    }

                    if (reachedLimit) {
                        isRecording.set(false)
                        onAutoSilenceStop()
                        break
                    }

                    val rms = sqrt(sumSq / read).toFloat()
                    val level = (rms * 11f).coerceIn(0f, 1f)
                    val frameMs = (read * 1000L) / SAMPLE_RATE
                    val speaking = rms >= SPEECH_RMS_THRESHOLD

                    if (speaking) {
                        hasHeardSpeech = true
                        speechDurationMs += frameMs
                        trailingSilenceMs = 0L
                    } else if (hasHeardSpeech) {
                        trailingSilenceMs += frameMs
                    }

                    val sec = synchronized(lock) { sampleCount.toFloat() / SAMPLE_RATE }
                    onProgress(sec, level, speaking)

                    if (autoStopOnSilence &&
                        hasHeardSpeech &&
                        speechDurationMs >= MIN_SPEECH_MS_BEFORE_AUTO_STOP &&
                        trailingSilenceMs >= AUTO_STOP_SILENCE_MS
                    ) {
                        onAutoSilenceStop()
                        break
                    }
                    if (sec >= MAX_SECONDS - 0.2f) {
                        onAutoSilenceStop()
                        break
                    }
                }
            } catch (e: Exception) {
                if (isRecording.get()) {
                    onError("录音异常: ${e.message}")
                }
            } finally {
                try {
                    noiseSuppressor?.release()
                } catch (_: Exception) {
                }
                noiseSuppressor = null
                try {
                    recorder.stop()
                } catch (_: Exception) {
                }
                try {
                    recorder.release()
                } catch (_: Exception) {
                }
                audioRecord = null
                isRecording.set(false)
            }
        }, "TingxieIME-AudioRecord").apply { start() }

        return true
    }

    @SuppressLint("MissingPermission")
    private fun tryCreateRecorder(source: Int, minBufBytes: Int): AudioRecord? {
        return try {
            val r = AudioRecord(
                source,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBufBytes * 2, SAMPLE_RATE)
            )
            if (r.state == AudioRecord.STATE_INITIALIZED) r else {
                r.release()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun stopAndTakeSamples(): FloatArray {
        isRecording.set(false)
        try {
            workerThread?.join(700L)
        } catch (_: Exception) {
        }
        workerThread = null

        val raw = synchronized(lock) {
            val copy = pcmBuffer.copyOf(sampleCount)
            pcmBuffer.fill(0f)
            sampleCount = 0
            copy
        }
        return preprocessForSenseVoice(raw)
    }

    fun cancelAndWipe() {
        isRecording.set(false)
        try {
            workerThread?.join(450L)
        } catch (_: Exception) {
        }
        workerThread = null
        synchronized(lock) {
            pcmBuffer.fill(0f)
            sampleCount = 0
        }
    }

    /**
     * 完整声学预处理管线：
     * 丢弃开机爆音 -> 80Hz高通去直流/低频震动 -> 温和静音裁剪 -> RMS/峰值归一化 -> 淡入淡出 + 首尾纯净静音填充
     */
    private fun preprocessForSenseVoice(raw: FloatArray): FloatArray {
        if (raw.size < SAMPLE_RATE / 5) return FloatArray(0)

        // 1. 丢弃前 25ms 硬件 ADC 启动爆音瞬态
        val startCut = if (raw.size > STARTUP_POP_DROP_SAMPLES + SAMPLE_RATE / 4) STARTUP_POP_DROP_SAMPLES else 0
        val clean = raw.copyOfRange(startCut, raw.size)
        raw.fill(0f)

        // 2. 80Hz 一阶高通滤波器 (R = 0.969 @ 16kHz)：消除 DC 偏置、风声与喷麦低频
        var prevX = clean[0]
        var prevY = 0f
        val alpha = 0.969f
        for (i in clean.indices) {
            val x = clean[i]
            val y = alpha * (prevY + x - prevX)
            clean[i] = y
            prevX = x
            prevY = y
        }

        // 3. 温和裁剪首尾过长静音（保留 350ms 保护区，绝不截断首尾轻声辅音）
        val trimmed = trimSilenceSafely(clean)
        clean.fill(0f)
        if (trimmed.isEmpty()) return FloatArray(0)

        // 4. 温和自适应归一化 (AGC)：仅在录音偏轻时放大（目标 RMS≈0.09, Peak≤0.88, 最大增益 6x 防止放纯底噪）
        var sumSq = 0.0
        var peak = 0f
        for (v in trimmed) {
            val av = abs(v)
            if (av > peak) peak = av
            sumSq += (v * v).toDouble()
        }
        val rms = sqrt(sumSq / trimmed.size).toFloat()
        if (peak > 0.004f && rms > 0.002f) {
            val targetRmsGain = 0.09f / rms
            val maxPeakSafeGain = 0.88f / peak
            val gain = minOf(targetRmsGain, maxPeakSafeGain, 6.0f)
            if (gain > 1.15f || peak > 0.96f) {
                val appliedGain = if (peak > 0.96f) 0.90f / peak else gain
                for (i in trimmed.indices) {
                    trimmed[i] = (trimmed[i] * appliedGain).coerceIn(-0.98f, 0.98f)
                }
            }
        }

        // 5. 30ms 首尾淡入淡出，消除切边咔嗒声
        val fadeLen = minOf(FADE_SAMPLES, trimmed.size / 4)
        for (i in 0 until fadeLen) {
            val k = i.toFloat() / fadeLen
            trimmed[i] *= k
            trimmed[trimmed.size - 1 - i] *= k
        }

        // 6. 首尾各补 250ms 纯净数字零静音，给 SenseVoice 充分的边界上下文窗口
        val padded = FloatArray(SILENCE_PAD_SAMPLES + trimmed.size + SILENCE_PAD_SAMPLES)
        System.arraycopy(trimmed, 0, padded, SILENCE_PAD_SAMPLES, trimmed.size)
        trimmed.fill(0f)
        return padded
    }

    private fun trimSilenceSafely(samples: FloatArray): FloatArray {
        if (samples.size < SAMPLE_RATE / 5) return FloatArray(0)
        val win = 400
        var firstSpeech = -1
        var lastSpeech = -1
        var idx = 0
        while (idx + win <= samples.size) {
            var sumSq = 0.0
            for (i in idx until idx + win) {
                val v = samples[i]
                sumSq += (v * v).toDouble()
            }
            val rms = sqrt(sumSq / win).toFloat()
            if (rms >= TRIM_RMS_THRESHOLD) {
                if (firstSpeech < 0) firstSpeech = idx
                lastSpeech = idx + win
            }
            idx += win
        }
        if (firstSpeech < 0 || lastSpeech <= firstSpeech) {
            return if (samples.size >= SAMPLE_RATE / 2) samples.copyOf() else FloatArray(0)
        }
        val pad = (SAMPLE_RATE * 35) / 100 // 350ms 保护缓冲
        val start = maxOf(0, firstSpeech - pad)
        val end = minOf(samples.size, lastSpeech + pad)
        return samples.copyOfRange(start, end)
    }
}
