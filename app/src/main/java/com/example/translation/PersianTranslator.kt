package com.example.translation

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.example.data.ModelManager
import com.example.data.awaitTask
import com.example.model.TranslationMode
import com.example.speech.EnglishNormalizer
import com.google.firebase.Firebase
import com.google.firebase.FirebaseApp
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "PersianTranslator"

data class TranslationResult(
    val persianText: String,
    val usedEngineLabel: String,
    val isOffline: Boolean,
    val networkWarning: String? = null
)

class SmartPersianTranslator(
    private val context: Context,
    private val modelManager: ModelManager
) {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    private val cache = object : LinkedHashMap<String, String>(240, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > 240
        }
    }

    private var mlKitTranslator: Translator? = null
    private var mlKitPrepared = false
    private val nllbTranslator = NllbOnnxTranslator()

    private fun hasFirebaseApp(): Boolean {
        return runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)
    }

    private val geminiModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-2.5-flash",
            generationConfig = generationConfig {
                temperature = 0.15f
                maxOutputTokens = 180
            }
        )
    }

    private fun getOrCreateMlKit(): Translator {
        return mlKitTranslator ?: Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.PERSIAN)
                .build()
        ).also { mlKitTranslator = it }
    }

    suspend fun prepareOfflineModelIfNeeded(): Boolean {
        return try {
            val translator = getOrCreateMlKit()
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions).awaitTask()
            mlKitPrepared = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "Offline ML Kit model prepare failed", e)
            mlKitPrepared = false
            false
        }
    }

    suspend fun prepareNllbIfNeeded(): Boolean {
        return try {
            val dir = modelManager.getNllbModelDir()
            if (!modelManager.isNllbModelReady()) return false
            nllbTranslator.ensureLoaded(dir)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "OOM preparing NLLB-200 ONNX", e)
            false
        } catch (e: Exception) {
            Log.w(TAG, "NLLB-200 ONNX prepare failed", e)
            false
        }
    }

    suspend fun translate(
        englishText: String,
        mode: TranslationMode,
        geminiApiKey: String = ""
    ): TranslationResult {
        val raw = englishText.trim()
        if (raw.isEmpty()) {
            return TranslationResult("", "آماده", isOffline = true)
        }

        val normalized = EnglishNormalizer.normalizeSentence(raw).ifBlank { raw }
        val isQuestion = EnglishNormalizer.isQuestion(normalized)
        val cacheScope = when (mode) {
            TranslationMode.OFFLINE_MLKIT -> "mlkit"
            TranslationMode.OFFLINE_NLLB_ONNX -> "nllb"
            else -> "online_${mode.name}"
        }
        val cacheKey = "$cacheScope|$normalized"

        synchronized(cache) {
            cache[cacheKey]?.let { cached ->
                return TranslationResult(
                    persianText = cached,
                    usedEngineLabel = "کش سریع",
                    isOffline = !mode.sendsDataOnline
                )
            }
        }

        return when (mode) {
            TranslationMode.OFFLINE_MLKIT -> {
                translateOfflineMlKit(normalized, isQuestion, cacheKey)
            }
            TranslationMode.OFFLINE_NLLB_ONNX -> {
                translateOfflineNllb(normalized, isQuestion, cacheKey)
            }
            TranslationMode.ONLINE_FREE_WEB -> {
                translateOnlineFreeWeb(normalized, isQuestion, cacheKey)
            }
            TranslationMode.ONLINE_GEMINI -> {
                translateOnlineGemini(normalized, isQuestion, geminiApiKey, cacheKey)
            }
            TranslationMode.AUTO_SMART -> {
                if (isNetworkAvailable()) {
                    try {
                        if (geminiApiKey.isNotBlank() || hasFirebaseApp()) {
                            try {
                                translateOnlineGemini(normalized, isQuestion, geminiApiKey, cacheKey)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                translateOnlineFreeWeb(normalized, isQuestion, cacheKey)
                            }
                        } else {
                            translateOnlineFreeWeb(normalized, isQuestion, cacheKey)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Online translation failed in AUTO_SMART, falling back offline", e)
                        val offline = translateBestOffline(normalized, isQuestion)
                        offline.copy(
                            networkWarning = "اتصال آنلاین ناموفق بود؛ ترجمه با مدل آفلاین انجام شد"
                        )
                    }
                } else {
                    val offline = translateBestOffline(normalized, isQuestion)
                    offline.copy(networkWarning = "اینترنت قطع است؛ ترجمه با مدل آفلاین انجام شد")
                }
            }
        }
    }

    private suspend fun translateBestOffline(
        english: String,
        isQuestion: Boolean
    ): TranslationResult {
        if (modelManager.isNllbModelReady()) {
            try {
                return translateOfflineNllb(english, isQuestion, "nllb|$english")
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                Log.w(TAG, "NLLB OOM in fallback, using ML Kit", e)
            } catch (e: Exception) {
                Log.w(TAG, "NLLB fallback failed, using ML Kit", e)
            }
        }
        return translateOfflineMlKit(english, isQuestion, "mlkit|$english")
    }

    private suspend fun translateOfflineNllb(
        english: String,
        isQuestion: Boolean,
        cacheKey: String
    ): TranslationResult {
        val dir = modelManager.getNllbModelDir()
        if (!modelManager.isNllbModelReady()) {
            if (mlKitPrepared || modelManager.checkMlKitPersianModel()) {
                return translateOfflineMlKit(english, isQuestion, "mlkit|$english").copy(
                    networkWarning = "مدل NLLB-200 نصب نیست؛ ترجمه با ML Kit آفلاین انجام شد."
                )
            }
            throw IllegalStateException(
                "مدل ترجمه پیشرفته NLLB-200 نصب نشده است. از بخش «مدل‌ها» آن را دانلود کنید یا حالت ML Kit را برگزینید."
            )
        }
        val cleaned = try {
            nllbTranslator.translate(dir, english, isQuestion)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(TAG, "NLLB-200 failed, checking ML Kit fallback", t)
            if (mlKitPrepared || modelManager.checkMlKitPersianModel()) {
                return translateOfflineMlKit(english, isQuestion, "mlkit|$english").copy(
                    networkWarning = "خطا یا کمبود رم در NLLB-200؛ ترجمه با ML Kit آفلاین ادامه یافت."
                )
            }
            if (t is OutOfMemoryError) {
                throw IllegalStateException(
                    "حافظه RAM گوشی برای اجرای NLLB-200 کافی نیست؛ مدل سبک ML Kit را دانلود یا حالت آنلاین را انتخاب کنید.",
                    t
                )
            }
            throw IllegalStateException(
                "خطا در اجرای مدل NLLB-200 (${t.localizedMessage ?: "نامشخص"})؛ مدل ML Kit را برای پشتیبان نصب کنید.",
                t
            )
        }
        if (cleaned.isEmpty()) {
            throw IllegalStateException("خروجی ترجمه NLLB-200 خالی بود")
        }
        synchronized(cache) { cache[cacheKey] = cleaned }
        return TranslationResult(
            persianText = cleaned,
            usedEngineLabel = "NLLB-200 آفلاین",
            isOffline = true
        )
    }

    private suspend fun translateOfflineMlKit(
        english: String,
        isQuestion: Boolean,
        cacheKey: String
    ): TranslationResult {
        val translator = getOrCreateMlKit()
        if (!mlKitPrepared) {
            val ready = prepareOfflineModelIfNeeded()
            if (!ready) {
                throw IllegalStateException("مدل ترجمه آفلاین فارسی دانلود نشده است. از بخش مدیریت مدل‌ها دانلود کنید.")
            }
        }
        val rawPersian = translator.translate(english).awaitTask().trim()
        val cleaned = PersianPostProcessor.clean(rawPersian, isQuestion)
        if (cleaned.isNotEmpty()) {
            synchronized(cache) { cache[cacheKey] = cleaned }
        }
        return TranslationResult(
            persianText = cleaned,
            usedEngineLabel = "ML Kit آفلاین",
            isOffline = true
        )
    }

    private suspend fun translateOnlineFreeWeb(
        english: String,
        isQuestion: Boolean,
        cacheKey: String
    ): TranslationResult {
        if (!isNetworkAvailable()) {
            throw IllegalStateException("اتصال اینترنت برقرار نیست")
        }
        val translated = withContext(Dispatchers.IO) {
            val encoded = URLEncoder.encode(english, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=fa&dt=t&q=$encoded"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Android)")
                .get()
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful || body.isBlank()) {
                    throw IllegalStateException("خطای سرور ترجمه رایگان (کد ${response.code})")
                }
                val outer = JSONArray(body)
                val sentences = outer.getJSONArray(0)
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    val part = sentences.optJSONArray(i)?.optString(0).orEmpty()
                    sb.append(part)
                }
                sb.toString()
            }
        }
        val cleaned = PersianPostProcessor.clean(translated, isQuestion)
        if (cleaned.isEmpty()) {
            throw IllegalStateException("پاسخی از سرویس ترجمه رایگان دریافت نشد")
        }
        synchronized(cache) { cache[cacheKey] = cleaned }
        return TranslationResult(
            persianText = cleaned,
            usedEngineLabel = "آنلاین رایگان",
            isOffline = false
        )
    }

    private suspend fun translateOnlineGemini(
        english: String,
        isQuestion: Boolean,
        userApiKey: String,
        cacheKey: String
    ): TranslationResult {
        if (!isNetworkAvailable()) {
            throw IllegalStateException("اتصال اینترنت برقرار نیست")
        }
        val prompt =
            "Translate the following English subtitle sentence into natural, fluent, conversational Persian. " +
                "Output ONLY the Persian translation without quotes, explanations, or English words unless a proper noun.\n\n" +
                english

        val trimmedKey = userApiKey.trim()
        val rawTranslated = if (trimmedKey.isNotEmpty()) {
            callGeminiRestText(prompt, trimmedKey)
        } else if (hasFirebaseApp()) {
            val response = withTimeout(12_000L) {
                geminiModel.generateContent(content { text(prompt) })
            }
            response.text?.trim().orEmpty()
        } else {
            throw IllegalStateException(
                "برای حالت Gemini کلید API شخصی را در بخش «مدل‌ها» وارد کنید، یا گزینه «آنلاین سریع و رایگان» را انتخاب نمایید."
            )
        }

        val cleaned = PersianPostProcessor.clean(rawTranslated, isQuestion)
        if (cleaned.isEmpty()) {
            throw IllegalStateException("پاسخی از Gemini دریافت نشد")
        }
        synchronized(cache) { cache[cacheKey] = cleaned }
        return TranslationResult(
            persianText = cleaned,
            usedEngineLabel = "Gemini آنلاین",
            isOffline = false
        )
    }

    private suspend fun callGeminiRestText(prompt: String, apiKey: String): String {
        return withContext(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().put(
                        JSONObject().put(
                            "parts",
                            JSONArray().put(JSONObject().put("text", prompt))
                        )
                    )
                )
                put(
                    "generationConfig",
                    JSONObject()
                        .put("temperature", 0.15)
                        .put("maxOutputTokens", 180)
                )
            }
            val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey"
            val request = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build()
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val errMsg = runCatching {
                        JSONObject(body).optJSONObject("error")?.optString("message")
                    }.getOrNull()
                    throw IllegalStateException(
                        "خطای کلید یا سرویس Gemini (کد ${response.code}): ${errMsg ?: "لطفاً کلید API را بررسی کنید"}"
                    )
                }
                val root = JSONObject(body)
                root.optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text")
                    .orEmpty()
            }
        }
    }

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun close() {
        runCatching { mlKitTranslator?.close() }
        mlKitTranslator = null
        mlKitPrepared = false
        nllbTranslator.close()
    }
}
