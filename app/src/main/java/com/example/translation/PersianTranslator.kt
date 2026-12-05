package com.example.translation

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import com.example.data.awaitTask
import com.example.model.TranslationMode
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.generationConfig
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout

private const val TAG = "PersianTranslator"

data class TranslationResult(
    val persianText: String,
    val usedEngineLabel: String,
    val isOffline: Boolean,
    val networkWarning: String? = null
)

class SmartPersianTranslator(private val context: Context) {

    private val cache = object : LinkedHashMap<String, String>(200, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > 200
        }
    }

    private var mlKitTranslator: Translator? = null
    private var mlKitPrepared = false

    private val geminiModel by lazy {
        Firebase.ai.generativeModel(
            modelName = "gemini-3.5-flash-lite",
            generationConfig = generationConfig {
                temperature = 0.15f
                maxOutputTokens = 160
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

    suspend fun translate(englishText: String, mode: TranslationMode): TranslationResult {
        val normalized = englishText.trim()
        if (normalized.isEmpty()) {
            return TranslationResult("", "آماده", isOffline = true)
        }

        synchronized(cache) {
            cache[normalized]?.let { cached ->
                return TranslationResult(cached, "کش سریع", isOffline = true)
            }
        }

        return when (mode) {
            TranslationMode.OFFLINE_MLKIT -> translateOffline(normalized)
            TranslationMode.ONLINE_GEMINI -> translateOnline(normalized)
            TranslationMode.AUTO_SMART -> {
                if (isNetworkAvailable()) {
                    try {
                        translateOnline(normalized)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Online Gemini failed in AUTO_SMART, falling back to offline ML Kit", e)
                        val offline = translateOffline(normalized)
                        offline.copy(
                            networkWarning = "اتصال آنلاین ناموفق بود؛ ترجمه با مدل آفلاین انجام شد"
                        )
                    }
                } else {
                    val offline = translateOffline(normalized)
                    offline.copy(networkWarning = "اینترنت قطع است؛ ترجمه با مدل آفلاین انجام شد")
                }
            }
        }
    }

    private suspend fun translateOffline(english: String): TranslationResult {
        val translator = getOrCreateMlKit()
        if (!mlKitPrepared) {
            val ready = prepareOfflineModelIfNeeded()
            if (!ready) {
                throw IllegalStateException("مدل ترجمه آفلاین فارسی دانلود نشده است. از بخش مدیریت مدل‌ها دانلود کنید.")
            }
        }
        val translated = translator.translate(english).awaitTask().trim()
        if (translated.isNotEmpty()) {
            synchronized(cache) { cache[english] = translated }
        }
        return TranslationResult(
            persianText = translated,
            usedEngineLabel = "ML Kit آفلاین",
            isOffline = true
        )
    }

    private suspend fun translateOnline(english: String): TranslationResult {
        if (!isNetworkAvailable()) {
            throw IllegalStateException("اتصال اینترنت برقرار نیست")
        }
        val response = withTimeout(12_000L) {
            geminiModel.generateContent(
                content {
                    text(
                        "Translate the following live English subtitle into natural, fluent, concise Persian. " +
                            "Output ONLY the Persian translation without quotes, explanations, or English words unless a proper noun.\n\n" +
                            english
                    )
                }
            )
        }
        val translated = response.text?.trim().orEmpty()
        if (translated.isEmpty()) {
            throw IllegalStateException("پاسخی از سرویس ترجمه دریافت نشد")
        }
        synchronized(cache) { cache[english] = translated }
        return TranslationResult(
            persianText = translated,
            usedEngineLabel = "Gemini آنلاین",
            isOffline = false
        )
    }

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun close() {
        try {
            mlKitTranslator?.close()
        } catch (_: Exception) {
        } finally {
            mlKitTranslator = null
            mlKitPrepared = false
        }
    }
}
