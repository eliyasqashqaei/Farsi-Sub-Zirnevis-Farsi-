package com.example.translation

import android.util.Log
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

private const val MIRRORS_TAG = "FreeTranslationMirrors"

data class FreeMirrorOutcome(
    val text: String?,
    val sourceLabel: String = "آنلاین رایگان",
    val lastErrorCode: Int? = null,
    val errorMessage: String? = null
)

object FreeTranslationMirrors {

    enum class MirrorKind(val id: String, val displayLabel: String) {
        GOOGLE_GTX("google_gtx", "آنلاین رایگان"),
        GOOGLE_CLIENTS5("google_clients5", "آنلاین رایگان (سرور ۲)"),
        GOOGLE_DICT("google_dict", "آنلاین رایگان (سرور ۳)"),
        LINGVA_ML("lingva_ml", "آنلاین Lingva"),
        MYMEMORY("mymemory", "آنلاین MyMemory")
    }

    private const val COOLDOWN_MS = 90_000L
    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    fun orderedMirrors(nowMs: Long = System.currentTimeMillis()): List<MirrorKind> {
        val active = MirrorKind.entries.filter { (cooldownUntilMs[it.id] ?: 0L) <= nowMs }
        val cooling = MirrorKind.entries.filter { (cooldownUntilMs[it.id] ?: 0L) > nowMs }
        return active + cooling
    }

    fun markRateLimited(mirrorId: String, nowMs: Long = System.currentTimeMillis()) {
        cooldownUntilMs[mirrorId] = nowMs + COOLDOWN_MS
    }

    fun clearCooldowns() {
        cooldownUntilMs.clear()
    }

    fun buildRequestUrl(mirror: MirrorKind, englishText: String): String {
        val encoded = URLEncoder.encode(englishText, "UTF-8")
        return when (mirror) {
            MirrorKind.GOOGLE_GTX ->
                "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=fa&dt=t&q=$encoded"
            MirrorKind.GOOGLE_CLIENTS5 ->
                "https://clients5.google.com/translate_a/single?client=gtx&sl=en&tl=fa&dt=t&q=$encoded"
            MirrorKind.GOOGLE_DICT ->
                "https://translate.googleapis.com/translate_a/single?client=dict-chrome-ex&sl=en&tl=fa&dt=t&q=$encoded"
            MirrorKind.LINGVA_ML -> {
                val pathEncoded = encoded.replace("+", "%20")
                "https://lingva.ml/api/v1/en/fa/$pathEncoded"
            }
            MirrorKind.MYMEMORY ->
                "https://api.mymemory.translated.net/get?q=$encoded&langpair=en|fa"
        }
    }

    fun parseResponse(mirror: MirrorKind, body: String): String {
        if (body.isBlank()) return ""
        return when (mirror) {
            MirrorKind.GOOGLE_GTX,
            MirrorKind.GOOGLE_CLIENTS5,
            MirrorKind.GOOGLE_DICT -> parseGoogleArray(body)
            MirrorKind.LINGVA_ML -> JSONObject(body).optString("translation", "").trim()
            MirrorKind.MYMEMORY -> {
                val root = JSONObject(body)
                val status = root.optInt("responseStatus", 200)
                if (status == 429) return ""
                root.optJSONObject("responseData")?.optString("translatedText", "").orEmpty().trim()
            }
        }
    }

    private fun parseGoogleArray(body: String): String {
        val trimmed = body.trim()
        if (trimmed.startsWith("{")) {
            // clients5 sometimes returns {"sentences":[{"trans":"..."}]}
            val obj = JSONObject(trimmed)
            val arr = obj.optJSONArray("sentences") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val trans = arr.optJSONObject(i)?.optString("trans").orEmpty()
                sb.append(trans)
            }
            return sb.toString().trim()
        }
        val outer = JSONArray(trimmed)
        val sentences = outer.optJSONArray(0) ?: return ""
        val sb = StringBuilder()
        for (i in 0 until sentences.length()) {
            val part = sentences.optJSONArray(i)?.optString(0).orEmpty()
            sb.append(part)
        }
        return sb.toString().trim()
    }

    fun translateWithRotation(
        httpClient: OkHttpClient,
        englishText: String
    ): FreeMirrorOutcome {
        val mirrors = orderedMirrors()
        var lastCode: Int? = null
        var lastError: String? = null

        for (mirror in mirrors) {
            try {
                val url = buildRequestUrl(mirror, englishText)
                val request = Request.Builder()
                    .url(url)
                    .header(
                        "User-Agent",
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
                    )
                    .header("Accept", "application/json, text/plain, */*")
                    .get()
                    .build()

                httpClient.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.code == 429 || response.code == 503) {
                        lastCode = response.code
                        lastError = "خطای سرور ترجمه رایگان (کد ${response.code})"
                        markRateLimited(mirror.id)
                        Log.w(MIRRORS_TAG, "Mirror ${mirror.id} returned ${response.code}, cooling down")
                        return@use
                    }
                    if (!response.isSuccessful || body.isBlank()) {
                        lastCode = response.code
                        lastError = "خطای سرور ترجمه رایگان (کد ${response.code})"
                        return@use
                    }

                    val parsed = runCatching { parseResponse(mirror, body) }.getOrDefault("")
                    if (parsed.isNotBlank() && !parsed.contains("MYMEMORY WARNING", ignoreCase = true)) {
                        return FreeMirrorOutcome(
                            text = parsed,
                            sourceLabel = mirror.displayLabel
                        )
                    } else if (parsed.contains("MYMEMORY WARNING", ignoreCase = true)) {
                        lastCode = 429
                        markRateLimited(mirror.id)
                    }
                }
            } catch (e: Exception) {
                lastError = e.localizedMessage ?: "خطای ارتباط با سرور ترجمه"
                Log.w(MIRRORS_TAG, "Mirror ${mirror.id} failed: $lastError")
            }
        }

        return FreeMirrorOutcome(
            text = null,
            lastErrorCode = lastCode,
            errorMessage = lastError ?: "خطای سرور ترجمه رایگان (کد ${lastCode ?: 429})"
        )
    }
}
