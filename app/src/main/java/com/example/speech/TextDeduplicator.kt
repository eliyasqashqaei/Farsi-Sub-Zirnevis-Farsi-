package com.example.speech

class TextDeduplicator {
    private var lastFinalNormalized: String = ""
    private var lastPartialNormalized: String = ""
    private var lastFinalTimestampMs: Long = 0L

    fun cleanText(raw: String): String {
        return raw.trim()
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun shouldEmitPartial(text: String, antiRepeatEnabled: Boolean): String? {
        val cleaned = cleanText(text)
        if (cleaned.length < 2) return null
        val norm = cleaned.lowercase()
        if (antiRepeatEnabled) {
            if (norm == lastPartialNormalized) return null
            if (norm == lastFinalNormalized && System.currentTimeMillis() - lastFinalTimestampMs < 4000L) {
                return null
            }
        }
        lastPartialNormalized = norm
        return collapseImmediateRepeats(cleaned, antiRepeatEnabled)
    }

    fun shouldEmitFinal(text: String, antiRepeatEnabled: Boolean): String? {
        val cleaned = cleanText(text)
        if (cleaned.isEmpty()) return null
        val collapsed = collapseImmediateRepeats(cleaned, antiRepeatEnabled)
        val norm = collapsed.lowercase()
        val now = System.currentTimeMillis()

        if (antiRepeatEnabled && norm == lastFinalNormalized && (now - lastFinalTimestampMs) < 5000L) {
            return null
        }
        lastFinalNormalized = norm
        lastPartialNormalized = ""
        lastFinalTimestampMs = now
        return collapsed
    }

    private fun collapseImmediateRepeats(text: String, enabled: Boolean): String {
        if (!enabled) return text
        val words = text.split(" ")
        if (words.size <= 1) return text
        val result = ArrayList<String>(words.size)
        var consecutiveCount = 0
        var prev = ""
        for (w in words) {
            if (w.equals(prev, ignoreCase = true)) {
                consecutiveCount++
                if (consecutiveCount < 1) {
                    result.add(w)
                }
            } else {
                consecutiveCount = 0
                result.add(w)
                prev = w
            }
        }
        return result.joinToString(" ")
    }

    fun reset() {
        lastFinalNormalized = ""
        lastPartialNormalized = ""
        lastFinalTimestampMs = 0L
    }
}
