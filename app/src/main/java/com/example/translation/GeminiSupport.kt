package com.example.translation

import android.util.Log
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.type.QuotaExceededException
import com.google.firebase.ai.type.RequestTimeoutException
import com.google.firebase.ai.type.ServerException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

private const val GEMINI_TAG = "GeminiSupport"

class GeminiAuthException(message: String) : IllegalStateException(message)

object FirebaseAiLogicHelper {
    const val PRIMARY_MODEL = "gemini-4-hydrogen"
    const val FALLBACK_MODEL = "gemini-3.5-flash-lite"

    private val TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:429|503|504)\\b")
    private val NON_TRANSIENT_HTTP_STATUS_REGEX = Regex("\\b(?:400|401|403)\\b")
    private val TRANSIENT_PHRASES = listOf(
        "unavailable",
        "overloaded",
        "high demand",
        "resource exhausted",
        "resource_exhausted",
        "quota",
        "rate limit",
        "too many requests",
        "deadline exceeded"
    )

    fun isTransientFailure(e: Exception): Boolean {
        if (e is RequestTimeoutException || e is QuotaExceededException) {
            return true
        }
        if (e is ServerException) {
            val msg = e.message.orEmpty().lowercase()
            if ("app check" in msg || NON_TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg)) {
                return false
            }
            return TRANSIENT_HTTP_STATUS_REGEX.containsMatchIn(msg) ||
                TRANSIENT_PHRASES.any { it in msg }
        }
        return false
    }

    suspend fun <T> runWithFallback(
        primary: GenerativeModel,
        fallback: GenerativeModel,
        primaryTimeoutMs: Long = 20_000L,
        fallbackTimeoutMs: Long = 25_000L,
        block: suspend (GenerativeModel) -> T
    ): T {
        try {
            return withTimeout(primaryTimeoutMs) { block(primary) }
        } catch (e: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            Log.w(GEMINI_TAG, "Firebase AI primary model timed out after ${primaryTimeoutMs}ms; falling back", e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isTransientFailure(e)) {
                throw e
            }
            Log.w(GEMINI_TAG, "Firebase AI primary model transient error; falling back", e)
        }
        return withTimeout(fallbackTimeoutMs) { block(fallback) }
    }
}

object GeminiRestClient {

    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta"
    private const val CACHE_TTL_MS = 15 * 60_000L

    private val FALLBACK_FLASH_MODELS = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.8-flash",
        "gemini-3.6-flash",
        "gemini-3-flash-preview",
        "gemini-3-flash",
        "gemini-4-hydrogen",
        "gemini-flash-lite-latest",
        "gemini-flash-latest"
    )

    private data class CachedModels(
        val fetchedAtMs: Long,
        val models: MutableList<String>
    )

    private val discoveredCache = ConcurrentHashMap<String, CachedModels>()

    fun rankFlashModelIds(rawModelNames: List<String>): List<String> {
        val normalized = rawModelNames
            .map { it.removePrefix("models/").trim() }
            .filter { id ->
                if (id.isEmpty()) return@filter false
                val lower = id.lowercase()
                val excluded = lower.contains("tts") ||
                    lower.contains("image") ||
                    lower.contains("imagen") ||
                    lower.contains("veo") ||
                    lower.contains("embedding") ||
                    lower.contains("robotics") ||
                    lower.contains("aqa") ||
                    lower.contains("gemma") ||
                    lower.contains("gemini-1.") ||
                    lower.contains("gemini-2.0") ||
                    lower.contains("gemini-2.5") ||
                    lower.contains("gemini-pro") ||
                    lower.endsWith("-pro") ||
                    lower.contains("-pro-")
                !excluded && (lower.contains("flash") || lower.contains("hydrogen"))
            }
            .distinct()

        val preferredOrder = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-3.6-flash",
            "gemini-4-hydrogen",
            "gemini-3-flash-preview",
            "gemini-3-flash",
            "gemini-flash-lite-latest",
            "gemini-flash-latest"
        )

        val prioritized = normalized.sortedWith(
            compareBy<String> { id ->
                val idx = preferredOrder.indexOf(id.lowercase())
                if (idx >= 0) idx else 100
            }.thenBy { id ->
                val lower = id.lowercase()
                when {
                    lower.contains("lite") -> 0
                    lower.contains("flash") -> 1
                    else -> 2
                }
            }.thenByDescending { it }
        )

        return (prioritized + FALLBACK_FLASH_MODELS).distinct()
    }

    suspend fun generateText(
        httpClient: OkHttpClient,
        apiKey: String,
        parts: JSONArray,
        responseMimeType: String? = null,
        temperature: Double = 0.2,
        maxOutputTokens: Int = 2048
    ): String = withContext(Dispatchers.IO) {
        val key = apiKey.trim()
        if (key.isEmpty()) {
            throw GeminiAuthException("کلید API جمنای وارد نشده است.")
        }

        val candidates = resolveCandidateModels(httpClient, key)
        var lastError: Exception? = null

        for (modelId in candidates) {
            try {
                return@withContext callGenerateContent(
                    httpClient = httpClient,
                    apiKey = key,
                    modelId = modelId,
                    parts = parts,
                    responseMimeType = responseMimeType,
                    temperature = temperature,
                    maxOutputTokens = maxOutputTokens,
                    includeThinkingConfig = true
                )
            } catch (e: GeminiAuthException) {
                throw e
            } catch (e: ThinkingUnsupportedException) {
                // Retry the exact same model without thinkingConfig
                try {
                    return@withContext callGenerateContent(
                        httpClient = httpClient,
                        apiKey = key,
                        modelId = modelId,
                        parts = parts,
                        responseMimeType = responseMimeType,
                        temperature = temperature,
                        maxOutputTokens = maxOutputTokens,
                        includeThinkingConfig = false
                    )
                } catch (e2: GeminiAuthException) {
                    throw e2
                } catch (e2: Exception) {
                    lastError = e2
                    demoteModel(key, modelId)
                }
            } catch (e: ModelUnavailableException) {
                Log.w(GEMINI_TAG, "Model $modelId unavailable on REST API: ${e.message}")
                demoteModel(key, modelId)
                lastError = e
            } catch (e: Exception) {
                Log.w(GEMINI_TAG, "Model $modelId transient failure: ${e.message}")
                lastError = e
                break
            }
        }

        throw lastError ?: IllegalStateException("خطای ارتباط با سرویس Gemini")
    }

    private fun resolveCandidateModels(httpClient: OkHttpClient, apiKey: String): List<String> {
        val now = System.currentTimeMillis()
        val cached = discoveredCache[apiKey]
        if (cached != null && now - cached.fetchedAtMs < CACHE_TTL_MS && cached.models.isNotEmpty()) {
            return cached.models.toList()
        }

        val discovered = runCatching { fetchGenerateContentModels(httpClient, apiKey) }
            .onFailure { Log.w(GEMINI_TAG, "ListModels discovery failed, using fallback list", it) }
            .getOrDefault(emptyList())

        val ranked = rankFlashModelIds(discovered).toMutableList()
        discoveredCache[apiKey] = CachedModels(now, ranked)
        return ranked.toList()
    }

    private fun demoteModel(apiKey: String, badModelId: String) {
        val cached = discoveredCache[apiKey] ?: return
        synchronized(cached.models) {
            cached.models.remove(badModelId)
        }
    }

    private fun fetchGenerateContentModels(httpClient: OkHttpClient, apiKey: String): List<String> {
        val request = Request.Builder()
            .url("$BASE_URL/models?key=$apiKey")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                if (response.code == 400 || response.code == 401 || response.code == 403) {
                    val errMsg = extractApiErrorMessage(body)
                    if (isAuthErrorMessage(response.code, errMsg)) {
                        throw GeminiAuthException(
                            "کلید API جمنای نامعتبر یا در این منطقه مسدود است (کد ${response.code}): ${errMsg ?: "بررسی کنید"}"
                        )
                    }
                }
                return emptyList()
            }

            val arr = JSONObject(body).optJSONArray("models") ?: return emptyList()
            val validNames = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name")
                val methods = obj.optJSONArray("supportedGenerationMethods") ?: continue
                var supportsGenerate = false
                for (m in 0 until methods.length()) {
                    if (methods.optString(m) == "generateContent") {
                        supportsGenerate = true
                        break
                    }
                }
                if (supportsGenerate && name.isNotBlank()) {
                    validNames.add(name)
                }
            }
            return validNames
        }
    }

    private fun callGenerateContent(
        httpClient: OkHttpClient,
        apiKey: String,
        modelId: String,
        parts: JSONArray,
        responseMimeType: String?,
        temperature: Double,
        maxOutputTokens: Int,
        includeThinkingConfig: Boolean
    ): String {
        val genConfig = JSONObject().apply {
            put("temperature", temperature)
            put("maxOutputTokens", maxOutputTokens)
            if (!responseMimeType.isNullOrBlank()) {
                put("responseMimeType", responseMimeType)
            }
            if (includeThinkingConfig) {
                val level = if (modelId.contains("lite", ignoreCase = true)) "MINIMAL" else "LOW"
                put("thinkingConfig", JSONObject().put("thinkingLevel", level))
            }
        }

        val payload = JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", genConfig)
        }

        val url = "$BASE_URL/models/$modelId:generateContent?key=$apiKey"
        val request = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val errMsg = extractApiErrorMessage(body)
                val lower = errMsg.orEmpty().lowercase()

                if (response.code == 400 && (lower.contains("thinking") || lower.contains("thinkingconfig") || lower.contains("thinkinglevel"))) {
                    throw ThinkingUnsupportedException(errMsg ?: "thinkingConfig unsupported")
                }
                if (isAuthErrorMessage(response.code, errMsg)) {
                    throw GeminiAuthException(
                        "خطای کلید Gemini (کد ${response.code}): ${errMsg ?: "کلید API یا دسترسی منطقه (VPN) را بررسی کنید"}"
                    )
                }
                if (response.code == 404 || response.code == 429 || response.code == 503 ||
                    lower.contains("no longer available") || lower.contains("not found")
                ) {
                    throw ModelUnavailableException("خطای مدل/سرویس Gemini (کد ${response.code}): ${errMsg ?: "مدل در دسترس نیست"}")
                }
                throw IllegalStateException("خطای موقت سرویس Gemini (کد ${response.code}): ${errMsg ?: "نامشخص"}")
            }

            val root = JSONObject(body)
            return root.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?.let { respParts ->
                    val sb = StringBuilder()
                    for (i in 0 until respParts.length()) {
                        val partObj = respParts.optJSONObject(i) ?: continue
                        if (partObj.optBoolean("thought", false)) continue
                        val txt = partObj.optString("text")
                        if (txt.isNotEmpty()) sb.append(txt)
                    }
                    sb.toString()
                }
                .orEmpty()
        }
    }

    private fun extractApiErrorMessage(body: String): String? {
        return runCatching {
            JSONObject(body).optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    private fun isAuthErrorMessage(code: Int, errMsg: String?): Boolean {
        if (code == 401 || code == 403) return true
        if (code != 400) return false
        val lower = errMsg.orEmpty().lowercase()
        return lower.contains("api key") ||
            lower.contains("api_key") ||
            lower.contains("location is not supported") ||
            lower.contains("user location")
    }

    private class ModelUnavailableException(message: String) : IllegalStateException(message)
    private class ThinkingUnsupportedException(message: String) : IllegalStateException(message)
}
