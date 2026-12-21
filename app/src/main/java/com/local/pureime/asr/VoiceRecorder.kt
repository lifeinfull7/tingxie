package com.local.pureime.asr

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

class VoiceRecorder {

    companion object {
        const val SAMPLE_RATE = 16000
        private const val MAX_SECONDS = 90
        private const val MAX_SAMPLES = SAMPLE_RATE * MAX_SECONDS
        private const val SPEECH_RMS_THRESHOLD = 0.008f
        private const val TRIM_RMS_THRESHOLD = 0.004f
        private const val AUTO_STOP_SILENCE_MS = 3500L
        private const val MIN_SPEECH_MS_BEFORE_AUTO_STOP = 900L
    }

    private val isRecording = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var audioRecord: AudioRecord? = null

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

        val recorder = tryCreateRecorder(MediaRecorder.AudioSource.MIC, minBufBytes)
            ?: tryCreateRecorder(MediaRecorder.AudioSource.VOICE_RECOGNITION, minBufBytes)

        if (recorder == null) {
            isRecording.set(false)
            onError("麦克风未就绪，请检查录音权限")
            return false
        }

        synchronized(lock) {
            pcmBuffer = FloatArray(SAMPLE_RATE * 15)
            sampleCount = 0
        }

        audioRecord = recorder
        workerThread = Thread({
            val chunk = ShortArray(1600)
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
                    val level = (rms * 10f).coerceIn(0f, 1f)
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
        return trimSilenceSafely(raw)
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

    private fun trimSilenceSafely(samples: FloatArray): FloatArray {
        if (samples.size < SAMPLE_RATE / 4) return FloatArray(0)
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
            return if (samples.size >= SAMPLE_RATE / 2) samples else FloatArray(0)
        }
        val pad = (SAMPLE_RATE * 2) / 5
        val start = maxOf(0, firstSpeech - pad)
        val end = minOf(samples.size, lastSpeech + pad)
        return samples.copyOfRange(start, end)
    }
}
