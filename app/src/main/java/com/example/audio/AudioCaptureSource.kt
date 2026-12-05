package com.example.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

private const val TAG = "AudioCaptureSource"

data class AudioFrame(
    val pcmBytes: ByteArray,
    val bytesRead: Int,
    val rmsNormalized: Float,
    val isSilent: Boolean
)

interface AudioCaptureSource {
    suspend fun captureLoop(
        silenceThresholdRms: Float,
        onFrame: suspend (AudioFrame) -> Unit,
        onProlongedSilence: (Boolean) -> Unit
    )
    fun release()
}

private fun calculateRmsNormalized(buffer: ByteArray, bytesRead: Int): Float {
    if (bytesRead < 2) return 0f
    var sumSquares = 0.0
    val sampleCount = bytesRead / 2
    var i = 0
    while (i + 1 < bytesRead) {
        val low = buffer[i].toInt() and 0xFF
        val high = buffer[i + 1].toInt()
        val sample = ((high shl 8) or low).toShort().toDouble() / 32768.0
        sumSquares += sample * sample
        i += 2
    }
    return sqrt(sumSquares / sampleCount.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f)
}

@RequiresApi(Build.VERSION_CODES.Q)
class InternalAudioCaptureSource(
    private val mediaProjection: MediaProjection
) : AudioCaptureSource {

    private var audioRecord: AudioRecord? = null

    @SuppressLint("MissingPermission")
    override suspend fun captureLoop(
        silenceThresholdRms: Float,
        onFrame: suspend (AudioFrame) -> Unit,
        onProlongedSilence: (Boolean) -> Unit
    ) = withContext(Dispatchers.IO) {
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val captureConfig = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()

        val audioFormat = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()

        val recorder = AudioRecord.Builder()
            .setAudioFormat(audioFormat)
            .setBufferSizeInBytes(minBuf * 2)
            .setAudioPlaybackCaptureConfig(captureConfig)
            .build()

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw IllegalStateException("خطا در راه‌اندازی ضبط صدای داخلی (AudioRecord)")
        }

        audioRecord = recorder
        val buffer = ByteArray(3200) // ~100ms at 16kHz 16-bit mono
        var lastNonSilentMs = System.currentTimeMillis()
        var silenceNotified = false

        try {
            recorder.startRecording()
            while (currentCoroutineContext().isActive) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val rms = calculateRmsNormalized(buffer, read)
                    val isSilent = rms < silenceThresholdRms
                    val now = System.currentTimeMillis()
                    if (!isSilent) {
                        lastNonSilentMs = now
                        if (silenceNotified) {
                            silenceNotified = false
                            onProlongedSilence(false)
                        }
                    } else if (!silenceNotified && now - lastNonSilentMs > 6500L) {
                        silenceNotified = true
                        onProlongedSilence(true)
                    }
                    onFrame(
                        AudioFrame(
                            pcmBytes = buffer.copyOf(read),
                            bytesRead = read,
                            rmsNormalized = rms,
                            isSilent = isSilent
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
        onFrame: suspend (AudioFrame) -> Unit,
        onProlongedSilence: (Boolean) -> Unit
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
            while (currentCoroutineContext().isActive) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    val rms = calculateRmsNormalized(buffer, read)
                    val isSilent = rms < silenceThresholdRms
                    val now = System.currentTimeMillis()
                    if (!isSilent) {
                        lastNonSilentMs = now
                        if (silenceNotified) {
                            silenceNotified = false
                            onProlongedSilence(false)
                        }
                    } else if (!silenceNotified && now - lastNonSilentMs > 8000L) {
                        silenceNotified = true
                        onProlongedSilence(true)
                    }
                    onFrame(
                        AudioFrame(
                            pcmBytes = buffer.copyOf(read),
                            bytesRead = read,
                            rmsNormalized = rms,
                            isSilent = isSilent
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
