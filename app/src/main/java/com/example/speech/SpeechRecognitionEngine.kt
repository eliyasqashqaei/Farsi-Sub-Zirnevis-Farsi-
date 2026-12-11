package com.example.speech

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.Log
import com.example.audio.AudioFrame
import com.example.audio.WavEncoder
import com.example.model.SpeechConfig
import com.example.translation.FirebaseAiLogicHelper
import com.example.translation.GeminiAuthException
import com.example.translation.GeminiRestClient
import com.example.translation.PersianPostProcessor
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.ThinkingLevel
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.firebase.ai.type.thinkingConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONArray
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
    private var lastFinalizedTimeMs = System.currentTimeMillis()
    private val segmenter = SentenceSegmenter()

    init {
        val loadedModel = Model(modelDir.absolutePath)
        val loadedRecognizer = Recognizer(loadedModel, 16000.0f)
        model = loadedModel
        recognizer = loadedRecognizer
    }

    override suspend fun processAudioFrame(frame: AudioFrame) {
        val rec = recognizer ?: return
        val now = System.currentTimeMillis()
        val accepted = rec.acceptWaveForm(frame.pcmBytes, frame.bytesRead)
        if (accepted) {
            lastFinalizedTimeMs = now
            val text = parseVoskField(rec.result, "text")
            emitVoskResultText(text, frame.isSilent)
        } else if (config.partialResultsEnabled) {
            if (now - lastPartialEmitTimeMs >= 220L) {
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
        } else if (config.sentenceModeEnabled && !frame.isSilent && now - lastFinalizedTimeMs >= 3000L) {
            // Break up continuous non-stop monologues (e.g. YouTube narration) every ~3s once a full clause forms
            val partial = parseVoskField(rec.partialResult, "partial")
            val wordCount = partial.trim().split(Regex("\\s+")).count { it.isNotBlank() }
            if (wordCount >= 6) {
                lastFinalizedTimeMs = now
                val committed = parseVoskField(rec.finalResult, "text").ifBlank { partial }
                emitVoskResultText(committed, isSilent = false)
            }
        }

        if (config.sentenceModeEnabled && !config.partialResultsEnabled) {
            segmenter.onAudioTick(frame.isSilent)?.let { finishedSentence ->
                onEmission(
                    SpeechEmission(
                        englishText = finishedSentence,
                        isPartial = false,
                        engineLabel = "Vosk آفلاین"
                    )
                )
            }
        }
    }

    private suspend fun emitVoskResultText(text: String, isSilent: Boolean) {
        val clean = deduplicator.shouldEmitFinal(text, config.antiRepeatEnabled)
        if (clean.isNullOrBlank()) return
        if (config.sentenceModeEnabled && !config.partialResultsEnabled) {
            val sentences = segmenter.addUtterance(clean)
            for (sentence in sentences) {
                onEmission(
                    SpeechEmission(
                        englishText = sentence,
                        isPartial = false,
                        engineLabel = "Vosk آفلاین"
                    )
                )
            }
            if (isSilent) {
                segmenter.flushIfMinimumReached()?.let { flushed ->
                    onEmission(
                        SpeechEmission(
                            englishText = flushed,
                            isPartial = false,
                            engineLabel = "Vosk آفلاین"
                        )
                    )
                }
            }
        } else {
            val output = if (config.sentenceModeEnabled) {
                EnglishNormalizer.normalizeSentence(clean).ifBlank { clean }
            } else {
                clean
            }
            onEmission(
                SpeechEmission(
                    englishText = output,
                    isPartial = false,
                    engineLabel = "Vosk آفلاین"
                )
            )
        }
    }

    override suspend fun flush() {
        val rec = recognizer ?: return
        val finalText = parseVoskField(rec.finalResult, "text")
        val clean = deduplicator.shouldEmitFinal(finalText, config.antiRepeatEnabled)
        if (config.sentenceModeEnabled && !config.partialResultsEnabled) {
            if (!clean.isNullOrBlank()) {
                segmenter.addUtterance(clean).forEach { sentence ->
                    onEmission(
                        SpeechEmission(
                            englishText = sentence,
                            isPartial = false,
                            engineLabel = "Vosk آفلاین"
                        )
                    )
                }
            }
            segmenter.flushAll()?.let { remainder ->
                onEmission(
                    SpeechEmission(
                        englishText = remainder,
                        isPartial = false,
                        engineLabel = "Vosk آفلاین"
                    )
                )
            }
        } else if (!clean.isNullOrBlank()) {
            val output = if (config.sentenceModeEnabled) {
                EnglishNormalizer.normalizeSentence(clean).ifBlank { clean }
            } else {
                clean
            }
            onEmission(
                SpeechEmission(
                    englishText = output,
                    isPartial = false,
                    engineLabel = "Vosk آفلاین"
                )
            )
        }
    }

    override fun release() {
        segmenter.clear()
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
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: SpeechConfig,
    private val apiKeyProvider: () -> String,
    private val deduplicator: TextDeduplicator,
    private val onEmission: suspend (SpeechEmission) -> Unit,
    private val onFatalError: (String) -> Unit
) : StreamingSpeechProcessor {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val schema = Schema.obj(
        properties = mapOf(
            "english" to Schema.string(description = "Transcribed English speech, empty string if no clear English speech"),
            "persian" to Schema.string(description = "Natural conversational Persian subtitle translation, empty string if no speech")
        )
    )

    private fun hasFirebaseApp(): Boolean {
        return runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)
    }

    private fun createFirebaseModel(modelName: String, level: ThinkingLevel): GenerativeModel {
        return Firebase.ai.generativeModel(
            modelName = modelName,
            generationConfig = generationConfig {
                responseMimeType = "application/json"
                responseSchema = schema
                maxOutputTokens = 4096
                temperature = 0.2f
                thinkingConfig = thinkingConfig {
                    thinkingLevel = level
                }
            }
        )
    }

    private val primaryModel by lazy {
        createFirebaseModel(FirebaseAiLogicHelper.FALLBACK_MODEL, ThinkingLevel.MINIMAL)
    }

    private val fallbackModel by lazy {
        createFirebaseModel(FirebaseAiLogicHelper.PRIMARY_MODEL, ThinkingLevel.LOW)
    }

    private val pcmBuffer = ByteArrayOutputStream(96_000)
    private var voicedFramesCount = 0
    private var chunkStartMs = System.currentTimeMillis()
    private val inFlight = AtomicBoolean(false)
    private val fatalStopped = AtomicBoolean(false)
    private var hasSucceededOnce = false
    private var consecutiveErrors = 0
    private var currentJob: Job? = null

    init {
        if (apiKeyProvider().isBlank() && !hasFirebaseApp()) {
            fatalStopped.set(true)
            onFatalError(
                "موتور صوتی آنلاین Gemini نیاز به کلید API دارد. برای استفاده رایگان بدون کلید، موتور گفتار را روی Vosk یا Moonshine و ترجمه را روی «آنلاین سریع و رایگان» بگذارید."
            )
        }
    }

    override suspend fun processAudioFrame(frame: AudioFrame) {
        if (fatalStopped.get()) return
        if (!frame.isSilent) {
            voicedFramesCount++
        }
        pcmBuffer.write(frame.pcmBytes, 0, frame.bytesRead)

        val elapsedMs = System.currentTimeMillis() - chunkStartMs
        val maxBytes = 16000 * 2 * 2 + 4000 // ~2.12 seconds of 16kHz PCM16 mono
        if ((pcmBuffer.size() >= maxBytes || (elapsedMs >= 2150L && voicedFramesCount >= 3)) && !inFlight.get()) {
            dispatchCurrentChunk()
        } else if (pcmBuffer.size() > maxBytes * 2) {
            pcmBuffer.reset()
            voicedFramesCount = 0
            chunkStartMs = System.currentTimeMillis()
        }
    }

    private fun dispatchCurrentChunk() {
        if (fatalStopped.get()) return
        val bytes = pcmBuffer.toByteArray()
        val hasVoice = voicedFramesCount >= 2
        pcmBuffer.reset()
        voicedFramesCount = 0
        chunkStartMs = System.currentTimeMillis()

        if (!hasVoice || bytes.size < 8000) return
        if (!inFlight.compareAndSet(false, true)) return

        val wavBytes = WavEncoder.encodePcm16ToWav(bytes, sampleRate = 16000, channels = 1)
        val userKey = apiKeyProvider().trim()
        currentJob = scope.launch(Dispatchers.IO) {
            try {
                val raw = if (userKey.isNotEmpty()) {
                    callGeminiRestAudio(wavBytes, userKey)
                } else if (hasFirebaseApp()) {
                    val promptContent = content {
                        inlineData(wavBytes, "audio/wav")
                        text(
                            "Transcribe any English speech in this short audio clip and translate it into natural, concise Persian subtitles. If there is only music, noise, or silence, return empty strings."
                        )
                    }
                    FirebaseAiLogicHelper.runWithFallback(
                        primary = primaryModel,
                        fallback = fallbackModel,
                        primaryTimeoutMs = 20_000L,
                        fallbackTimeoutMs = 25_000L
                    ) { model ->
                        val buffer = StringBuilder()
                        model.generateContentStream(promptContent).collect { chunk ->
                            val delta = chunk.text
                            if (!delta.isNullOrEmpty()) {
                                buffer.append(delta)
                            }
                        }
                        buffer.toString()
                    }
                } else {
                    if (fatalStopped.compareAndSet(false, true)) {
                        onFatalError(
                            "موتور صوتی Gemini در این نسخه بدون کلید API فعال نیست. از «Vosk یا Moonshine» + «ترجمه آنلاین رایگان» استفاده کنید."
                        )
                    }
                    return@launch
                }

                hasSucceededOnce = true
                consecutiveErrors = 0
                val jsonText = extractJsonObject(raw)
                if (jsonText.isBlank()) return@launch
                val json = JSONObject(jsonText)
                val rawEn = json.optString("english", "")
                val en = deduplicator.shouldEmitFinal(rawEn, config.antiRepeatEnabled)
                val normalizedEn = if (!en.isNullOrBlank()) {
                    EnglishNormalizer.normalizeSentence(en).ifBlank { en }
                } else {
                    ""
                }
                val rawFa = json.optString("persian", "").trim()
                val fa = PersianPostProcessor.clean(rawFa, EnglishNormalizer.isQuestion(normalizedEn))
                if (normalizedEn.isNotBlank() && fa.isNotBlank()) {
                    onEmission(
                        SpeechEmission(
                            englishText = normalizedEn,
                            persianOverride = fa,
                            isPartial = false,
                            engineLabel = "Gemini صوتی"
                        )
                    )
                }
            } catch (e: TimeoutCancellationException) {
                consecutiveErrors++
                Log.w(TAG, "Gemini audio timed out (#$consecutiveErrors)", e)
                if (!hasSucceededOnce && consecutiveErrors >= 2 && fatalStopped.compareAndSet(false, true)) {
                    onFatalError(
                        "پاسخ سرور Gemini طولانی شد (Timeout). اینترنت یا VPN را بررسی کنید، یا ترکیب «Vosk + ترجمه آنلاین رایگان» را بزنید."
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: GeminiAuthException) {
                Log.e(TAG, "Gemini audio auth/key error", e)
                if (fatalStopped.compareAndSet(false, true)) {
                    onFatalError(e.message ?: "خطای کلید API جمنای")
                }
            } catch (e: Exception) {
                consecutiveErrors++
                Log.w(TAG, "Gemini chunk error #$consecutiveErrors", e)
                val threshold = if (userKey.isEmpty() && e.message.orEmpty().contains("403")) 1 else 2
                if (!hasSucceededOnce && consecutiveErrors >= threshold && fatalStopped.compareAndSet(false, true)) {
                    val rawDetail = e.localizedMessage ?: "خطای ارتباط با سرور"
                    val friendly = if (userKey.isEmpty() && (rawDetail.contains("403") || rawDetail.contains("App Check", ignoreCase = true))) {
                        "اتصال بدون کلید Gemini در این فایل نصب (APK) توسط App Check تأیید نشد؛ کلید API شخصی بزنید یا از ترکیب رایگان «Vosk/Moonshine + ترجمه آنلاین رایگان» استفاده کنید."
                    } else {
                        "اتصال به Gemini برقرار نشد (${rawDetail.take(100)}). در صورت نیاز VPN یا کلید API را بررسی کنید."
                    }
                    onFatalError(friendly)
                }
            } finally {
                inFlight.set(false)
            }
        }
    }

    private suspend fun callGeminiRestAudio(wavBytes: ByteArray, apiKey: String): String {
        val base64Audio = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val prompt =
            "Transcribe any English speech in this short audio clip and translate it into natural, concise Persian subtitles. " +
                "Return JSON with keys \"english\" and \"persian\". If there is only music, noise, or silence, return empty strings for both."

        val parts = JSONArray()
            .put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", "audio/wav")
                        .put("data", base64Audio)
                )
            )
            .put(JSONObject().put("text", prompt))

        return GeminiRestClient.generateText(
            httpClient = httpClient,
            apiKey = apiKey,
            parts = parts,
            responseMimeType = "application/json",
            temperature = 0.2,
            maxOutputTokens = 2048
        )
    }

    private fun extractJsonObject(raw: String): String {
        val cleaned = raw
            .replace("```json", "", ignoreCase = true)
            .replace("```", "")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        return if (start >= 0 && end > start) cleaned.substring(start, end + 1) else ""
    }

    override suspend fun flush() {
        if (!fatalStopped.get() && voicedFramesCount >= 2 && pcmBuffer.size() >= 8000 && !inFlight.get()) {
            dispatchCurrentChunk()
        }
    }

    override fun release() {
        fatalStopped.set(true)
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
                        val normalized = if (config.sentenceModeEnabled) {
                            EnglishNormalizer.normalizeSentence(clean).ifBlank { clean }
                        } else {
                            clean
                        }
                        onEmission(
                            SpeechEmission(
                                englishText = normalized,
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
