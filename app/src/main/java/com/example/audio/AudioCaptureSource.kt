package com.example.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val TAG = "AudioCaptureSource"

data class AudioFrame(
    val pcmBytes: ByteArray,
    val bytesRead: Int,
    val rmsNormalized: Float,
    val isSilent: Boolean,
    val isAllZeros: Boolean = false
)

interface AudioCaptureSource {
    suspend fun captureLoop(
        silenceThresholdRms: Float,
        isPausedProvider: () -> Boolean = { false },
        onFrame: suspend (AudioFrame) -> Unit,
        onProlongedSilence: (isSilent: Boolean, allZeros: Boolean) -> Unit
    )
    fun release()
}

internal object AudioPcmResampler {
    private const val TARGET_RATE = 16_000

    /**
     * Converts 16-bit little-endian PCM frames from [sourceSampleRate] and [channelCount] (1 or 2)
     * into 16 kHz mono 16-bit little-endian PCM suitable for Vosk, Moonshine, and Gemini WAV chunks.
     */
    fun resampleTo16kMono(
        pcmBytes: ByteArray,
        bytesRead: Int,
        sourceSampleRate: Int,
        channelCount: Int
    ): ByteArray {
        val channels = channelCount.coerceIn(1, 2)
        val frameByteWidth = 2 * channels
        val frameCount = bytesRead / frameByteWidth
        if (frameCount <= 0) return ByteArray(0)

        if (sourceSampleRate == TARGET_RATE && channels == 1) {
            return pcmBytes.copyOf(frameCount * 2)
        }

        val mono = IntArray(frameCount)
        var offset = 0
        if (channels == 1) {
            for (f in 0 until frameCount) {
                val low = pcmBytes[offset].toInt() and 0xFF
                val high = pcmBytes[offset + 1].toInt()
                mono[f] = ((high shl 8) or low).toShort().toInt()
                offset += 2
            }
        } else {
            for (f in 0 until frameCount) {
                val lLow = pcmBytes[offset].toInt() and 0xFF
                val lHigh = pcmBytes[offset + 1].toInt()
                val left = ((lHigh shl 8) or lLow).toShort().toInt()
                val rLow = pcmBytes[offset + 2].toInt() and 0xFF
                val rHigh = pcmBytes[offset + 3].toInt()
                val right = ((rHigh shl 8) or rLow).toShort().toInt()
                mono[f] = (left + right) / 2
                offset += 4
            }
        }

        if (sourceSampleRate == TARGET_RATE) {
            return encodeMonoPcm16(mono, frameCount)
        }

        if (sourceSampleRate > TARGET_RATE && sourceSampleRate % TARGET_RATE == 0) {
            val ratio = sourceSampleRate / TARGET_RATE
            val outCount = frameCount / ratio
            if (outCount <= 0) return ByteArray(0)
            val down = IntArray(outCount)
            var inIdx = 0
            for (o in 0 until outCount) {
                var sum = 0
                for (k in 0 until ratio) {
                    sum += mono[inIdx++]
                }
                down[o] = (sum / ratio).coerceIn(-32768, 32767)
            }
            return encodeMonoPcm16(down, outCount)
        }

        val outCount = ((frameCount.toLong() * TARGET_RATE.toLong()) / sourceSampleRate.coerceAtLeast(1))
            .toInt()
            .coerceAtLeast(1)
        val resampled = IntArray(outCount)
        val step = sourceSampleRate.toDouble() / TARGET_RATE.toDouble()
        val maxIdx = (frameCount - 1).coerceAtLeast(0)
        for (o in 0 until outCount) {
            val pos = (o * step).coerceAtMost(maxIdx.toDouble())
            val i0 = pos.toInt()
            val i1 = (i0 + 1).coerceAtMost(maxIdx)
            val frac = pos - i0
            val sample = (mono[i0] * (1.0 - frac) + mono[i1] * frac).toInt().coerceIn(-32768, 32767)
            resampled[o] = sample
        }
        return encodeMonoPcm16(resampled, outCount)
    }

    private fun encodeMonoPcm16(samples: IntArray, count: Int): ByteArray {
        val out = ByteArray(count * 2)
        var outIdx = 0
        for (i in 0 until count) {
            val s = samples[i]
            out[outIdx++] = (s and 0xFF).toByte()
            out[outIdx++] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }
}

private data class AudioStats(
    val rmsNormalized: Float,
    val isAllZeros: Boolean
)

private fun calculateAudioStats(buffer: ByteArray, bytesRead: Int): AudioStats {
    if (bytesRead < 2) return AudioStats(0f, true)
    var sumSquares = 0.0
    var maxAbs = 0
    val sampleCount = bytesRead / 2
    var i = 0
    while (i + 1 < bytesRead) {
        val low = buffer[i].toInt() and 0xFF
        val high = buffer[i + 1].toInt()
        val sampleInt = ((high shl 8) or low).toShort().toInt()
        val absVal = abs(sampleInt)
        if (absVal > maxAbs) maxAbs = absVal
        val normalized = sampleInt.toDouble() / 32768.0
        sumSquares += normalized * normalized
        i += 2
    }
    val rms = sqrt(sumSquares / sampleCount.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
    return AudioStats(rmsNormalized = rms, isAllZeros = maxAbs <= 2)
}

@RequiresApi(Build.VERSION_CODES.Q)
class InternalAudioCaptureSource(
    private val context: Context,
    private val mediaProjection: MediaProjection
) : AudioCaptureSource {

    private var audioRecord: AudioRecord? = null

    private data class CaptureConfig(
        val sampleRate: Int,
        val channelMask: Int,
        val channelCount: Int
    )

    @SuppressLint("MissingPermission")
    override suspend fun captureLoop(
        silenceThresholdRms: Float,
        isPausedProvider: () -> Boolean,
        onFrame: suspend (AudioFrame) -> Unit,
        onProlongedSilence: (isSilent: Boolean, allZeros: Boolean) -> Unit
    ) = withContext(Dispatchers.IO) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val nativeRate = audioManager
            ?.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
            ?.toIntOrNull()
            ?.takeIf { it in 16_000..96_000 }
            ?: 48_000

        // Prefer device native rate (usually 48kHz Stereo) because Samsung/modern AudioFlinger HALs
        // frequently output all-zero buffers on AudioPlaybackCapture when opened directly at 16kHz Mono.
        val candidates = listOf(
            CaptureConfig(nativeRate, AudioFormat.CHANNEL_IN_STEREO, 2),
            CaptureConfig(48_000, AudioFormat.CHANNEL_IN_STEREO, 2),
            CaptureConfig(44_100, AudioFormat.CHANNEL_IN_STEREO, 2),
            CaptureConfig(48_000, AudioFormat.CHANNEL_IN_MONO, 1),
            CaptureConfig(16_000, AudioFormat.CHANNEL_IN_MONO, 1)
        ).distinctBy { it.sampleRate to it.channelMask }

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        var initializedRecorder: AudioRecord? = null
        var selectedConfig: CaptureConfig? = null

        for (candidate in candidates) {
            val minBuf = AudioRecord.getMinBufferSize(
                candidate.sampleRate,
                candidate.channelMask,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) continue

            val audioFormat = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(candidate.sampleRate)
                .setChannelMask(candidate.channelMask)
                .build()

            val recorder = runCatching {
                AudioRecord.Builder()
                    .setAudioFormat(audioFormat)
                    .setBufferSizeInBytes((minBuf * 2).coerceAtLeast(8192))
                    .setAudioPlaybackCaptureConfig(captureConfig)
                    .build()
            }.getOrNull()

            if (recorder != null && recorder.state == AudioRecord.STATE_INITIALIZED) {
                initializedRecorder = recorder
                selectedConfig = candidate
                break
            } else {
                runCatching { recorder?.release() }
            }
        }

        val recorder = initializedRecorder
            ?: throw IllegalStateException("خطا در راه‌اندازی ضبط صدای داخلی (AudioRecord)")
        val activeConfig = selectedConfig!!

        Log.i(
            TAG,
            "InternalAudio initialized at ${activeConfig.sampleRate}Hz ch=${activeConfig.channelCount} -> resampling to 16kHz mono"
        )

        audioRecord = recorder
        val framesPerChunk = ((activeConfig.sampleRate / 10) / 3).coerceAtLeast(160) * 3
        val rawChunkBytes = framesPerChunk * activeConfig.channelCount * 2
        val rawBuffer = ByteArray(rawChunkBytes)

        var lastNonSilentMs = System.currentTimeMillis()
        var lastNonZeroMs = System.currentTimeMillis()
        var silenceNotified = false
        var allZerosNotified = false

        try {
            recorder.startRecording()
            var pausedLocally = false
            while (currentCoroutineContext().isActive) {
                if (isPausedProvider()) {
                    if (!pausedLocally) {
                        pausedLocally = true
                        runCatching {
                            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                recorder.stop()
                            }
                        }
                    }
                    delay(90L)
                    continue
                } else if (pausedLocally) {
                    pausedLocally = false
                    runCatching {
                        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                            recorder.startRecording()
                        }
                    }
                    lastNonSilentMs = System.currentTimeMillis()
                    lastNonZeroMs = lastNonSilentMs
                }

                val read = recorder.read(rawBuffer, 0, rawBuffer.size)
                if (read > 0) {
                    val mono16kBytes = AudioPcmResampler.resampleTo16kMono(
                        pcmBytes = rawBuffer,
                        bytesRead = read,
                        sourceSampleRate = activeConfig.sampleRate,
                        channelCount = activeConfig.channelCount
                    )
                    if (mono16kBytes.isEmpty()) continue

                    val stats = calculateAudioStats(mono16kBytes, mono16kBytes.size)
                    val isSilent = stats.rmsNormalized < silenceThresholdRms
                    val now = System.currentTimeMillis()

                    if (!stats.isAllZeros) {
                        lastNonZeroMs = now
                    }
                    if (!isSilent) {
                        lastNonSilentMs = now
                        if (silenceNotified) {
                            silenceNotified = false
                            allZerosNotified = false
                            onProlongedSilence(false, false)
                        }
                    } else if (now - lastNonSilentMs > 6000L) {
                        val isMediaPlaying = audioManager?.isMusicActive == true
                        val stuckZero = isMediaPlaying && (now - lastNonZeroMs > 6500L)
                        if (!silenceNotified || (stuckZero != allZerosNotified)) {
                            silenceNotified = true
                            allZerosNotified = stuckZero
                            onProlongedSilence(true, stuckZero)
                        }
                    }

                    onFrame(
                        AudioFrame(
                            pcmBytes = mono16kBytes,
                            bytesRead = mono16kBytes.size,
                            rmsNormalized = stats.rmsNormalized,
                            isSilent = isSilent,
                            isAllZeros = stats.isAllZeros
                        )
                    )
                } else if (read < 0) {
                    Log.w(TAG, "AudioRecord.read returned error code: $read")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            release()
        }
    }

    override fun release() {
        try {
            audioRecord?.let {
                if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    it.stop()
                }
                it.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing internal AudioRecord", e)
        } finally {
            audioRecord = null
        }
    }
}

class MicrophoneAudioCaptureSource : AudioCaptureSource {

    private var audioRecord: AudioRecord? = null

    @SuppressLint("MissingPermission")
    override suspend fun captureLoop(
        silenceThresholdRms: Float,
        isPausedProvider: () -> Boolean,
        onFrame: suspend (AudioFrame) -> Unit,
        onProlongedSilence: (isSilent: Boolean, allZeros: Boolean) -> Unit
    ) = withContext(Dispatchers.IO) {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        var recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("دسترسی به میکروفون دستگاه برقرار نشد")
        }

        audioRecord = recorder
        val buffer = ByteArray(3200)
        var lastNonSilentMs = System.currentTimeMillis()
        var silenceNotified = false

        try {
            recorder.startRecording()
            var pausedLocally = false
            while (currentCoroutineContext().isActive) {
                if (isPausedProvider()) {
                    if (!pausedLocally) {
                        pausedLocally = true
                        runCatching {
                            if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                                recorder.stop()
                            }
                        }
                    }
                    delay(90L)
                    continue
                } else if (pausedLocally) {
                    pausedLocally = false
                    runCatching {
                        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                            recorder.startRecording()
                        }
                    }
                    lastNonSilentMs = System.currentTimeMillis()
                }

                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val stats = calculateAudioStats(buffer, read)
                    val isSilent = stats.rmsNormalized < silenceThresholdRms
                    val now = System.currentTimeMillis()
                    if (!isSilent) {
                        lastNonSilentMs = now
                        if (silenceNotified) {
                            silenceNotified = false
                            onProlongedSilence(false, false)
                        }
                    } else if (!silenceNotified && now - lastNonSilentMs > 8000L) {
                        silenceNotified = true
                        onProlongedSilence(true, stats.isAllZeros)
                    }
                    onFrame(
                        AudioFrame(
                            pcmBytes = buffer.copyOf(read),
                            bytesRead = read,
                            rmsNormalized = stats.rmsNormalized,
                            isSilent = isSilent,
                            isAllZeros = stats.isAllZeros
                        )
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            release()
        }
    }

    override fun release() {
        try {
            audioRecord?.let {
                if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    it.stop()
                }
                it.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing microphone AudioRecord", e)
        } finally {
            audioRecord = null
        }
    }
}
