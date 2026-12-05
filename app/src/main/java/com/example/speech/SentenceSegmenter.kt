package com.example.speech

object EnglishNormalizer {

    private val contractions = mapOf(
        "im" to "I'm",
        "ive" to "I've",
        "ill" to "I'll",
        "id" to "I'd",
        "dont" to "don't",
        "doesnt" to "doesn't",
        "didnt" to "didn't",
        "cant" to "can't",
        "wont" to "won't",
        "wouldnt" to "wouldn't",
        "couldnt" to "couldn't",
        "shouldnt" to "shouldn't",
        "isnt" to "isn't",
        "arent" to "aren't",
        "wasnt" to "wasn't",
        "werent" to "weren't",
        "havent" to "haven't",
        "hasnt" to "hasn't",
        "hadnt" to "hadn't",
        "thats" to "that's",
        "whats" to "what's",
        "heres" to "here's",
        "theres" to "there's",
        "wheres" to "where's",
        "whos" to "who's",
        "lets" to "let's",
        "youre" to "you're",
        "youve" to "you've",
        "youll" to "you'll",
        "youd" to "you'd",
        "theyre" to "they're",
        "theyve" to "they've",
        "theyll" to "they'll",
        "weve" to "we've",
        "gonna" to "going to",
        "wanna" to "want to",
        "gotta" to "got to",
        "kinda" to "kind of",
        "sorta" to "sort of",
        "lemme" to "let me",
        "gimme" to "give me"
    )

    private val fillerWords = setOf("uh", "um", "erm", "hmm", "ah", "huh")

    private val questionStarters = setOf(
        "what", "why", "how", "where", "when", "who", "whom", "whose", "which",
        "do", "does", "did", "is", "are", "was", "were", "can", "could",
        "will", "would", "should", "have", "has", "had"
    )

    fun isQuestion(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.endsWith("?")) return true
        val firstWord = trimmed.lowercase().split(Regex("\\s+")).firstOrNull()?.trim(',', '.', '!') ?: return false
        return firstWord in questionStarters
    }

    fun normalizeSentence(raw: String): String {
        val tokens = raw.trim()
            .replace(Regex("\\s+"), " ")
            .split(" ")
            .filter { it.isNotBlank() }

        if (tokens.isEmpty()) return ""

        val cleaned = mutableListOf<String>()
        for (token in tokens) {
            val lower = token.lowercase()
            if (lower in fillerWords && tokens.size > 1) continue
            val replaced = when {
                lower == "i" -> "I"
                lower in contractions -> contractions.getValue(lower)
                else -> token
            }
            cleaned.add(replaced)
        }

        if (cleaned.isEmpty()) return ""

        val joined = cleaned.joinToString(" ").trim()
        val capitalized = joined.replaceFirstChar { ch ->
            if (ch.isLowerCase()) ch.titlecase() else ch.toString()
        }

        val lastChar = capitalized.last()
        return if (lastChar == '.' || lastChar == '?' || lastChar == '!') {
            capitalized
        } else if (isQuestion(capitalized)) {
            "$capitalized?"
        } else {
            "$capitalized."
        }
    }
}

class SentenceSegmenter(
    private val minWordsToEmitOnClause: Int = 5,
    private val maxWordsPerSentence: Int = 13,
    private val silenceFlushMs: Long = 750L
) {
    private val bufferedWords = mutableListOf<String>()
    private var lastSpeechTimestampMs: Long = 0L

    private val clauseConjunctions = setOf(
        "and", "but", "so", "because", "although", "while", "when", "if", "then", "however"
    )

    fun addUtterance(rawText: String, nowMs: Long = System.currentTimeMillis()): List<String> {
        val words = rawText.trim()
            .replace(Regex("\\s+"), " ")
            .split(" ")
            .filter { it.isNotBlank() }

        if (words.isEmpty()) return emptyList()

        lastSpeechTimestampMs = nowMs
        bufferedWords.addAll(words)

        val emitted = mutableListOf<String>()
        while (bufferedWords.size >= maxWordsPerSentence) {
            val splitIndex = findBestSplitIndex(bufferedWords, maxWordsPerSentence)
            val chunk = bufferedWords.subList(0, splitIndex).toList()
            repeat(splitIndex) { bufferedWords.removeAt(0) }
            val normalized = EnglishNormalizer.normalizeSentence(chunk.joinToString(" "))
            if (normalized.isNotBlank()) {
                emitted.add(normalized)
            }
        }
        return emitted
    }

    fun onAudioTick(isSilent: Boolean, nowMs: Long = System.currentTimeMillis()): String? {
        if (!isSilent) {
            lastSpeechTimestampMs = nowMs
            return null
        }
        if (bufferedWords.isEmpty()) return null
        if (nowMs - lastSpeechTimestampMs >= silenceFlushMs) {
            return flushAll()
        }
        return null
    }

    fun flushIfMinimumReached(): String? {
        if (bufferedWords.size >= minWordsToEmitOnClause) {
            return flushAll()
        }
        return null
    }

    fun flushAll(): String? {
        if (bufferedWords.isEmpty()) return null
        val text = bufferedWords.joinToString(" ")
        bufferedWords.clear()
        val normalized = EnglishNormalizer.normalizeSentence(text)
        return normalized.takeIf { it.isNotBlank() }
    }

    fun clear() {
        bufferedWords.clear()
        lastSpeechTimestampMs = 0L
    }

    private fun findBestSplitIndex(words: List<String>, limit: Int): Int {
        val searchStart = (limit - 6).coerceAtLeast(4)
        val searchEnd = limit.coerceAtMost(words.size)
        for (i in searchEnd - 1 downTo searchStart) {
            if (words[i].lowercase() in clauseConjunctions) {
                return i
            }
        }
        return limit.coerceAtMost(words.size)
    }
}
