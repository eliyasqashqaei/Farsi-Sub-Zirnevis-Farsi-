package com.example.speech

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import com.example.audio.AudioFrame
import com.example.model.SpeechConfig
import com.example.onnx.HuggingFaceBpeDecoder
import com.example.onnx.OnnxSeq2SeqRunner
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import kotlin.math.min

private const val TAG = "MoonshineProcessor"

class MoonshineSpeechProcessor(
    modelDir: File,
    private val scope: CoroutineScope,
    private val config: SpeechConfig,
    private val deduplicator: TextDeduplicator,
    private val onEmission: suspend (SpeechEmission) -> Unit
) : StreamingSpeechProcessor {

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val PRE_ROLL_MAX_SAMPLES = 3_200 // 200ms
        private const val MIN_SPEECH_SAMPLES = 8_800 // 0.55s
        private const val MAX_CHUNK_SAMPLES = 88_000 // 5.5s
        private const val SILENCE_FLUSH_MS = 650L

        fun isValidModelDir(dir: File): Boolean {
            if (!dir.exists() || !dir.isDirectory) return false
            val tok = File(dir, "tokenizer.json")
            val enc = File(dir, "encoder.onnx")
            val dec = File(dir, "decoder.onnx")
            return tok.isFile && tok.length() > 1024L &&
                enc.isFile && enc.length() > 1024L &&
                dec.isFile && dec.length() > 1024L
        }
    }

    private var env: OrtEnvironment? = null
    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null
    private var seq2SeqRunner: OnnxSeq2SeqRunner? = null
    private var bpeDecoder: HuggingFaceBpeDecoder? = null
    private var bosTokenId: Long = 1L
    private var eosTokenId: Long = 2L

    private val inferenceMutex = Mutex()
    private val released = AtomicBoolean(false)
    private var activeJob: Job? = null

    private var preRoll = FloatArray(PRE_ROLL_MAX_SAMPLES)
    private var preRollCount = 0

    private var activeBuffer = FloatArray(MAX_CHUNK_SAMPLES + 8192)
    private var activeCount = 0
    private var hasSpeechInBuffer = false
    private var lastVoiceMs = 0L

    init {
        if (!isValidModelDir(modelDir)) {
            throw IllegalStateException("فایل‌های مدل Moonshine ONNX کامل نیستند")
        }
        val configFile = File(modelDir, "config.json")
        if (configFile.isFile) {
            runCatching {
                val json = JSONObject(configFile.readText(Charsets.UTF_8))
                val decStart = json.optLong("decoder_start_token_id", -1L)
                val bos = json.optLong("bos_token_id", -1L)
                val eos = json.optLong("eos_token_id", -1L)
                bosTokenId = when {
                    decStart >= 0L -> decStart
                    bos >= 0L -> bos
                    else -> 1L
                }
                if (eos >= 0L) eosTokenId = eos
            }
        }

        val ortEnv = OrtEnvironment.getEnvironment()
        val threads = min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }

        val bpe = HuggingFaceBpeDecoder.fromFile(File(modelDir, "tokenizer.json"))
        val enc = ortEnv.createSession(File(modelDir, "encoder.onnx").absolutePath, opts)
        val dec = ortEnv.createSession(File(modelDir, "decoder.onnx").absolutePath, opts)
        runCatching { opts.close() }

        env = ortEnv
        bpeDecoder = bpe
        encoderSession = enc
        decoderSession = dec
        seq2SeqRunner = OnnxSeq2SeqRunner(ortEnv, dec)
        Log.i(TAG, "Initialized Moonshine ONNX from ${modelDir.name} (bos=$bosTokenId, eos=$eosTokenId)")
    }

    override suspend fun processAudioFrame(frame: AudioFrame) {
        if (released.get()) return
        val sampleCount = frame.bytesRead / 2
        if (sampleCount <= 0) return

        val samples = FloatArray(sampleCount)
        var i = 0
        var s = 0
        while (i + 1 < frame.bytesRead) {
            val low = frame.pcmBytes[i].toInt() and 0xFF
            val high = frame.pcmBytes[i + 1].toInt()
            val pcm16 = ((high shl 8) or low).toShort()
            samples[s++] = pcm16 / 32768.0f
            i += 2
        }

        val now = System.currentTimeMillis()
        if (!frame.isSilent) {
            if (!hasSpeechInBuffer) {
                hasSpeechInBuffer = true
                // Prepend brief pre-roll so onset consonants are preserved
                if (preRollCount > 0) {
                    appendToActive(preRoll, preRollCount)
                    preRollCount = 0
                }
            }
            lastVoiceMs = now
            appendToActive(samples, sampleCount)
        } else {
            if (!hasSpeechInBuffer) {
                appendToPreRoll(samples, sampleCount)
            } else {
                appendToActive(samples, sampleCount)
                val silenceDuration = now - lastVoiceMs
                if (silenceDuration >= SILENCE_FLUSH_MS && activeCount >= MIN_SPEECH_SAMPLES) {
                    dispatchActiveBuffer()
                } else if (silenceDuration >= SILENCE_FLUSH_MS * 2 && activeCount < MIN_SPEECH_SAMPLES) {
                    // Discard tiny noise blips
                    resetActiveBuffer()
                }
            }
        }

        if (activeCount >= MAX_CHUNK_SAMPLES && hasSpeechInBuffer) {
            dispatchActiveBuffer()
        }
    }

    private fun appendToPreRoll(samples: FloatArray, count: Int) {
        if (count >= PRE_ROLL_MAX_SAMPLES) {
            System.arraycopy(samples, count - PRE_ROLL_MAX_SAMPLES, preRoll, 0, PRE_ROLL_MAX_SAMPLES)
            preRollCount = PRE_ROLL_MAX_SAMPLES
            return
        }
        val overflow = (preRollCount + count) - PRE_ROLL_MAX_SAMPLES
        if (overflow > 0) {
            val keep = preRollCount - overflow
            if (keep > 0) {
                System.arraycopy(preRoll, overflow, preRoll, 0, keep)
            }
            preRollCount = keep.coerceAtLeast(0)
        }
        System.arraycopy(samples, 0, preRoll, preRollCount, count)
        preRollCount += count
    }

    private fun appendToActive(samples: FloatArray, count: Int) {
        val needed = activeCount + count
        if (needed > activeBuffer.size) {
            activeBuffer = activeBuffer.copyOf(needed.coerceAtLeast(activeBuffer.size * 2))
        }
        System.arraycopy(samples, 0, activeBuffer, activeCount, count)
        activeCount += count
    }

    private fun resetActiveBuffer() {
        activeCount = 0
        hasSpeechInBuffer = false
    }

    private fun dispatchActiveBuffer() {
        if (activeCount < MIN_SPEECH_SAMPLES) {
            resetActiveBuffer()
            return
        }
        val chunk = activeBuffer.copyOf(activeCount)
        resetActiveBuffer()

        activeJob = scope.launch(Dispatchers.IO) {
            runInferenceAndEmit(chunk)
        }
    }

    private suspend fun runInferenceAndEmit(audioSamples: FloatArray) {
        inferenceMutex.withLock {
            if (released.get()) return
            val ortEnv = env ?: return
            val enc = encoderSession ?: return
            val runner = seq2SeqRunner ?: return
            val decoder = bpeDecoder ?: return

            var inputValuesTensor: OnnxTensor? = null
            var attentionTensor: OnnxTensor? = null
            try {
                val numSamples = audioSamples.size.toLong()
                inputValuesTensor = OnnxTensor.createTensor(
                    ortEnv,
                    FloatBuffer.wrap(audioSamples),
                    longArrayOf(1L, numSamples)
                )
                val encInputs = HashMap<String, OnnxTensor>(2)
                val audioInputName = if ("input_values" in enc.inputNames) {
                    "input_values"
                } else {
                    enc.inputNames.firstOrNull() ?: "input_values"
                }
                encInputs[audioInputName] = inputValuesTensor

                if ("attention_mask" in enc.inputNames) {
                    val mask = LongArray(audioSamples.size) { 1L }
                    val maskTensor = OnnxTensor.createTensor(
                        ortEnv,
                        LongBuffer.wrap(mask),
                        longArrayOf(1L, numSamples)
                    )
                    attentionTensor = maskTensor
                    encInputs["attention_mask"] = maskTensor
                }

                enc.run(encInputs).use { encResult ->
                    val hiddenTensor = (encResult.get("last_hidden_state").orElse(null)
                        ?: encResult.get(0)) as? OnnxTensor ?: return
                    val durationSec = audioSamples.size.toDouble() / SAMPLE_RATE.toDouble()
                    val maxTokens = (durationSec * 8.0 + 8.0).toInt().coerceIn(16, 72)

                    val ids = runner.decodeGreedy(
                        initialDecoderIds = longArrayOf(bosTokenId),
                        encoderHiddenStates = hiddenTensor,
                        encoderAttentionMask = null,
                        eosTokenId = eosTokenId,
                        maxNewTokens = maxTokens,
                        preventTrigramRepeat = true
                    )
                    val decoded = decoder.decode(ids).trim()
                    if (decoded.isBlank()) return

                    val clean = deduplicator.shouldEmitFinal(decoded, config.antiRepeatEnabled)
                    if (!clean.isNullOrBlank()) {
                        val output = if (config.sentenceModeEnabled) {
                            EnglishNormalizer.normalizeSentence(clean).ifBlank { clean }
                        } else {
                            clean
                        }
                        onEmission(
                            SpeechEmission(
                                englishText = output,
                                isPartial = false,
                                engineLabel = "Moonshine ONNX"
                            )
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Moonshine inference error", e)
            } finally {
                runCatching { inputValuesTensor?.close() }
                runCatching { attentionTensor?.close() }
            }
        }
    }

    override suspend fun flush() {
        if (!released.get() && hasSpeechInBuffer && activeCount >= MIN_SPEECH_SAMPLES) {
            val chunk = activeBuffer.copyOf(activeCount)
            resetActiveBuffer()
            runInferenceAndEmit(chunk)
        }
    }

    override fun release() {
        released.set(true)
        activeJob?.cancel()
        activeJob = null
        resetActiveBuffer()
        preRollCount = 0
        runCatching { decoderSession?.close() }
        runCatching { encoderSession?.close() }
        decoderSession = null
        encoderSession = null
        seq2SeqRunner = null
        bpeDecoder = null
        env = null
    }
}
