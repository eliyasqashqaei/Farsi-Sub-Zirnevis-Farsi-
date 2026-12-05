package com.example.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.example.audio.AudioFrame
import com.example.audio.WavEncoder
import com.example.model.SpeechConfig
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer

private const val TAG = "SpeechEngine"

data class SpeechEmission(
    val englishText: String,
    val persianOverride: String? = null,
    val isPartial: Boolean,
    val engineLabel: String
)

interface StreamingSpeechProcessor {
    suspend fun processAudioFrame(frame: AudioFrame)
    suspend fun flush()
    fun release()
}

class VoskSpeechProcessor(
    modelDir: File,
    private val config: SpeechConfig,
    private val deduplicator: TextDeduplicator,
    private val onEmission: suspend (SpeechEmission) -> Unit
) : StreamingSpeechProcessor {

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var lastPartialEmitTimeMs = 0L

    init {
        val loadedModel = Model(modelDir.absolutePath)
        val loadedRecognizer = Recognizer(loadedModel, 16000.0f)
        model = loadedModel
        recognizer = loadedRecognizer
    }

    override suspend fun processAudioFrame(frame: AudioFrame) {
        val rec = recognizer ?: return
        val accepted = rec.acceptWaveForm(frame.pcmBytes, frame.bytesRead)
        if (accepted) {
            val text = parseVoskField(rec.result, "text")
            deduplicator.shouldEmitFinal(text, config.antiRepeatEnabled)?.let { finalText ->
                onEmission(
                    SpeechEmission(
                        englishText = finalText,
                        isPartial = false,
                        engineLabel = "Vosk آفلاین"
                    )
                )
            }
        } else if (config.partialResultsEnabled) {
            val now = System.currentTimeMillis()
            if (now - lastPartialEmitTimeMs >= 260L) {
                val partial = parseVoskField(rec.partialResult, "partial")
                deduplicator.shouldEmitPartial(partial, config.antiRepeatEnabled)?.let { partialText ->
                    lastPartialEmitTimeMs = now
                    onEmission(
                        SpeechEmission(
                            englishText = partialText,
                            isPartial = true,
                            engineLabel = "Vosk آفلاین"
                        )
                    )
                }
            }
        }
    }

    override suspend fun flush() {
        val rec = recognizer ?: return
        val finalText = parseVoskField(rec.finalResult, "text")
        deduplicator.shouldEmitFinal(finalText, config.antiRepeatEnabled)?.let { clean ->
            onEmission(
                SpeechEmission(
                    englishText = clean,
                    isPartial = false,
                    engineLabel = "Vosk آفلاین"
                )
            )
        }
    }

    override fun release() {
        try {
            recognizer?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing Vosk recognizer", e)
        }
        try {
            model?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing Vosk model", e)
        }
        recognizer = null
        model = null
    }

    private fun parseVoskField(jsonString: String?, field: String): String {
        if (jsonString.isNullOrBlank()) return ""
        return try {
            JSONObject(jsonString).optString(field, "")
        } catch (_: Exception) {
            ""
        }
    }
}

class GeminiAudioSpeechProcessor(
    private val scope: CoroutineScope,
    private val config: SpeechConfig,
    private val deduplicator: TextDeduplicator,
    private val onEmission: suspend (SpeechEmission) -> Unit,
    private val onError: (String) -> Unit
) : StreamingSpeechProcessor {

    private val schema = Schema.obj(
        properties = mapOf(
            "english" to Schema.string(description = "Transcribed English speech, empty string if no clear English speech"),
            "persian" to Schema.string(description = "Natural conversational Persian subtitle translation, empty string if no speech")
        )
    )

    private val model by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = schema
                temperature = 0.2f
            }
        )
    }

    private val pcmBuffer = ByteArrayOutputStream(112_000)
    private var voicedFramesCount = 0
    private var chunkStartMs = System.currentTimeMillis()
    private val inFlight = AtomicBoolean(false)
    private var currentJob: Job? = null

    override suspend fun processAudioFrame(frame: AudioFrame) {
        if (!frame.isSilent) {
            voicedFramesCount++
        }
        pcmBuffer.write(frame.pcmBytes, 0, frame.bytesRead)

        val elapsedMs = System.currentTimeMillis() - chunkStartMs
        val maxBytes = 16000 * 2 * 3 // ~3 seconds of 16kHz PCM16 mono
        if ((pcmBuffer.size() >= maxBytes || (elapsedMs >= 3200L && voicedFramesCount >= 3)) && !inFlight.get()) {
            dispatchCurrentChunk()
        } else if (pcmBuffer.size() > maxBytes * 2) {
            // Drop old silence buffer if network is busy
            pcmBuffer.reset()
            voicedFramesCount = 0
            chunkStartMs = System.currentTimeMillis()
        }
    }

    private fun dispatchCurrentChunk() {
        val bytes = pcmBuffer.toByteArray()
        val hasVoice = voicedFramesCount >= 2
        pcmBuffer.reset()
        voicedFramesCount = 0
        chunkStartMs = System.currentTimeMillis()

        if (!hasVoice || bytes.size < 8000) return
        if (!inFlight.compareAndSet(false, true)) return

        val wavBytes = WavEncoder.encodePcm16ToWav(bytes, sampleRate = 16000, channels = 1)
        currentJob = scope.launch(Dispatchers.IO) {
            try {
                val response = withTimeout(18_000L) {
                    model.generateContent(
                        content {
                            inlineData(wavBytes, "audio/wav")
                            text(
                                "Transcribe any English speech in this short audio clip and translate it into natural, concise Persian subtitles. If there is only music, noise, or silence, return empty strings."
                            )
                        }
                    )
                }
                val raw = response.text ?: return@launch
                val json = JSONObject(raw)
                val en = deduplicator.shouldEmitFinal(json.optString("english", ""), config.antiRepeatEnabled)
                val fa = json.optString("persian", "").trim()
                if (!en.isNullOrBlank() && fa.isNotBlank()) {
                    onEmission(
                        SpeechEmission(
                            englishText = en,
                            persianOverride = fa,
                            isPartial = false,
                            engineLabel = "Gemini صوتی"
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Gemini audio processing error", e)
                onError("خطا در ارتباط با سرویس صوتی آنلاین: ${e.localizedMessage ?: "بررسی اینترنت"}")
            } finally {
                inFlight.set(false)
            }
        }
    }

    override suspend fun flush() {
        if (voicedFramesCount >= 2 && pcmBuffer.size() >= 8000 && !inFlight.get()) {
            dispatchCurrentChunk()
        }
    }

    override fun release() {
        currentJob?.cancel()
        pcmBuffer.reset()
    }
}

class AndroidSystemSpeechEngine(
    private val context: Context,
    private val config: SpeechConfig,
    private val deduplicator: TextDeduplicator,
    private val onEmission: (SpeechEmission) -> Unit,
    private val onRmsChanged: (Float) -> Unit,
    private val onFatalError: (String) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var isStopped = false
    private var lastPartialEmitMs = 0L
    private var consecutiveErrors = 0

    fun start() {
        isStopped = false
        consecutiveErrors = 0
        mainHandler.post {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                onFatalError("سرویس تشخیص گفتار گوگل/اندروید روی این دستگاه فعال نیست؛ از موتور Vosk آفلاین استفاده کنید.")
                return@post
            }
            createAndListen()
        }
    }

    private fun createAndListen() {
        if (isStopped) return
        try {
            recognizer?.destroy()
            val sr = SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = sr
            sr.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    onRmsChanged(norm)
                }
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}

                override fun onError(error: Int) {
                    if (isStopped) return
                    when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            onFatalError("مجوز میکروفون برای تشخیص گفتار سیستم داده نشده است")
                            return
                        }
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED,
                        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                            onFatalError("بسته زبان انگلیسی در تشخیص گفتار سیستم نصب نیست؛ از موتور Vosk آفلاین استفاده کنید.")
                            return
                        }
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            consecutiveErrors = 0
                            mainHandler.postDelayed({ startListeningInternal() }, 150L)
                            return
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            consecutiveErrors++
                            if (consecutiveErrors > 5) {
                                onFatalError("موتور گفتار سیستم اندروید مشغول یا مسدود است؛ لطفاً Vosk آفلاین را انتخاب کنید.")
                                return
                            }
                            mainHandler.postDelayed({ startListeningInternal() }, 500L)
                            return
                        }
                        else -> {
                            consecutiveErrors++
                            if (consecutiveErrors >= 3) {
                                onFatalError("خطای مکرر در تشخیص گفتار سیستم (کد $error). پیشنهاد می‌شود مدل Vosk آفلاین را دانلود و انتخاب کنید.")
                                return
                            }
                            mainHandler.postDelayed({ startListeningInternal() }, 700L)
                        }
                    }
                }

                override fun onResults(results: Bundle?) {
                    consecutiveErrors = 0
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    deduplicator.shouldEmitFinal(text, config.antiRepeatEnabled)?.let { clean ->
                        onEmission(
                            SpeechEmission(
                                englishText = clean,
                                isPartial = false,
                                engineLabel = "سیستم اندروید"
                            )
                        )
                    }
                    if (!isStopped) {
                        mainHandler.postDelayed({ startListeningInternal() }, 80L)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    consecutiveErrors = 0
                    if (!config.partialResultsEnabled) return
                    val now = System.currentTimeMillis()
                    if (now - lastPartialEmitMs < 240L) return
                    val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    deduplicator.shouldEmitPartial(text, config.antiRepeatEnabled)?.let { clean ->
                        lastPartialEmitMs = now
                        onEmission(
                            SpeechEmission(
                                englishText = clean,
                                isPartial = true,
                                engineLabel = "سیستم اندروید"
                            )
                        )
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
            startListeningInternal()
        } catch (e: Exception) {
            onFatalError("خطا در راه‌اندازی تشخیص گفتار سیستم: ${e.localizedMessage ?: "نامشخص"}")
        }
    }

    private fun startListeningInternal() {
        if (isStopped) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, config.partialResultsEnabled)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }
        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed startListening", e)
        }
    }

    fun stop() {
        isStopped = true
        mainHandler.post {
            try {
                recognizer?.cancel()
                recognizer?.destroy()
            } catch (_: Exception) {
            } finally {
                recognizer = null
            }
        }
    }
}
