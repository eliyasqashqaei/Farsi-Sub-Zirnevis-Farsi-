package com.example.onnx

import android.util.JsonReader
import android.util.JsonToken
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import kotlin.math.min

class HuggingFaceUnigramTokenizer private constructor(
    private val pieces: List<String>,
    private val pieceToIdAndScore: Map<String, Pair<Int, Double>>,
    private val addedTokenIds: Map<String, Int>,
    private val idToAddedContent: Map<Int, String>,
    private val specialIds: Set<Int>,
    private val unkId: Int,
    private val maxPieceLen: Int
) {
    fun tokenId(content: String): Int? {
        return addedTokenIds[content] ?: pieceToIdAndScore[content]?.first
    }

    fun encode(
        text: String,
        srcLangToken: String = "eng_Latn",
        eosToken: String = "</s>"
    ): LongArray {
        val cleaned = text.trim().replace(Regex("\\s+"), " ")
        if (cleaned.isEmpty()) return longArrayOf()

        val metaspace = "\u2581" + cleaned.replace(" ", "\u2581")
        val n = metaspace.length
        val bestScore = DoubleArray(n + 1) { Double.NEGATIVE_INFINITY }
        val prevIdx = IntArray(n + 1) { -1 }
        val tokenAt = IntArray(n + 1) { unkId }
        bestScore[0] = 0.0

        for (i in 0 until n) {
            val baseScore = bestScore[i]
            if (baseScore == Double.NEGATIVE_INFINITY) continue

            var matchedSingle = false
            val maxLen = min(maxPieceLen, n - i)
            for (len in 1..maxLen) {
                val sub = metaspace.substring(i, i + len)
                val entry = pieceToIdAndScore[sub]
                if (entry != null) {
                    if (len == 1) matchedSingle = true
                    val candidate = baseScore + entry.second
                    val end = i + len
                    if (candidate > bestScore[end]) {
                        bestScore[end] = candidate
                        prevIdx[end] = i
                        tokenAt[end] = entry.first
                    }
                }
            }

            if (!matchedSingle) {
                val end = i + 1
                val fallback = baseScore - 100.0
                if (fallback > bestScore[end]) {
                    bestScore[end] = fallback
                    prevIdx[end] = i
                    tokenAt[end] = unkId
                }
            }
        }

        val reversed = ArrayList<Long>(n)
        var cursor = n
        while (cursor > 0) {
            val prev = prevIdx[cursor]
            if (prev < 0) break
            reversed.add(tokenAt[cursor].toLong())
            cursor = prev
        }
        reversed.reverse()

        val result = ArrayList<Long>(reversed.size + 2)
        addedTokenIds[srcLangToken]?.let { result.add(it.toLong()) }
        result.addAll(reversed)
        val eosId = addedTokenIds[eosToken] ?: pieceToIdAndScore[eosToken]?.first ?: 2
        result.add(eosId.toLong())
        return result.toLongArray()
    }

    fun decode(ids: List<Long>): String {
        val sb = StringBuilder()
        for (rawId in ids) {
            val id = rawId.toInt()
            if (id in specialIds) continue
            val piece = when {
                id in idToAddedContent -> idToAddedContent[id]
                id in pieces.indices -> pieces[id]
                else -> null
            } ?: continue
            if (piece.startsWith("<") && piece.endsWith(">")) continue
            sb.append(piece)
        }
        return sb.toString()
            .replace('\u2581', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    companion object {
        fun fromFile(file: File): HuggingFaceUnigramTokenizer {
            val pieces = ArrayList<String>(260_000)
            val pieceMap = HashMap<String, Pair<Int, Double>>(260_000)
            val addedMap = HashMap<String, Int>()
            val idToAdded = HashMap<Int, String>()
            val specialSet = HashSet<Int>(setOf(0, 1, 2, 3))
            var unkId = 3
            var maxLen = 1

            JsonReader(BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 64 * 1024)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "added_tokens" -> {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                var id = -1
                                var content = ""
                                var special = true
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "id" -> id = reader.nextInt()
                                        "content" -> content = reader.nextString()
                                        "special" -> special = reader.nextBoolean()
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                                if (id >= 0 && content.isNotEmpty()) {
                                    addedMap[content] = id
                                    idToAdded[id] = content
                                    if (special || content.contains("_")) {
                                        specialSet.add(id)
                                    }
                                }
                            }
                            reader.endArray()
                        }
                        "model" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "unk_id" -> unkId = reader.nextInt()
                                    "vocab" -> {
                                        reader.beginArray()
                                        var idx = 0
                                        while (reader.hasNext()) {
                                            reader.beginArray()
                                            val piece = reader.nextString()
                                            val score = if (reader.peek() == JsonToken.NUMBER) reader.nextDouble() else 0.0
                                            while (reader.hasNext()) reader.skipValue()
                                            reader.endArray()

                                            pieces.add(piece)
                                            pieceMap[piece] = idx to score
                                            if (piece.length > maxLen) maxLen = piece.length
                                            idx++
                                        }
                                        reader.endArray()
                                    }
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }

            return HuggingFaceUnigramTokenizer(
                pieces = pieces,
                pieceToIdAndScore = pieceMap,
                addedTokenIds = addedMap,
                idToAddedContent = idToAdded,
                specialIds = specialSet,
                unkId = unkId,
                maxPieceLen = maxLen.coerceAtMost(32)
            )
        }
    }
}

class HuggingFaceBpeDecoder private constructor(
    private val idToPiece: Map<Int, String>,
    private val specialIds: Set<Int>,
    private val isByteLevel: Boolean
) {
    fun decode(ids: List<Long>): String {
        val pieces = ArrayList<String>(ids.size)
        for (rawId in ids) {
            val id = rawId.toInt()
            if (id in specialIds) continue
            val piece = idToPiece[id] ?: continue
            if (piece.startsWith("<|") && piece.endsWith("|>")) continue
            pieces.add(piece)
        }
        val joined = pieces.joinToString("")
        if (joined.isEmpty()) return ""

        return if (isByteLevel) {
            decodeGpt2ByteLevel(joined).replace('\u2581', ' ').replace(Regex("\\s+"), " ").trim()
        } else {
            decodeHexBytes(joined).replace('\u2581', ' ').replace(Regex("\\s+"), " ").trim()
        }
    }

    private fun decodeGpt2ByteLevel(text: String): String {
        val out = ByteArrayOutputStream(text.length)
        for (ch in text) {
            val b = GPT2_CHAR_TO_BYTE[ch]
            if (b != null) {
                out.write(b)
            } else {
                out.write(ch.toString().toByteArray(Charsets.UTF_8))
            }
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun decodeHexBytes(text: String): String {
        if (!text.contains("<0x")) return text
        return text.replace(Regex("<0x([0-9A-Fa-f]{2})>")) { match ->
            val byteVal = match.groupValues[1].toInt(16).toByte()
            String(byteArrayOf(byteVal), Charsets.ISO_8859_1)
        }
    }

    companion object {
        private val GPT2_CHAR_TO_BYTE: Map<Char, Int> by lazy {
            val bs = mutableListOf<Int>()
            for (b in 33..126) bs.add(b)
            for (b in 161..172) bs.add(b)
            for (b in 174..255) bs.add(b)
            val cs = bs.toMutableList()
            var n = 0
            for (b in 0..255) {
                if (b !in bs) {
                    bs.add(b)
                    cs.add(256 + n)
                    n++
                }
            }
            val map = HashMap<Char, Int>(256)
            for (i in bs.indices) {
                map[cs[i].toChar()] = bs[i]
            }
            map
        }

        fun fromFile(file: File): HuggingFaceBpeDecoder {
            val idToPiece = HashMap<Int, String>(40_000)
            val specialSet = HashSet<Int>()
            var isByteLevel = false

            JsonReader(BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8), 64 * 1024)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "added_tokens" -> {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                var id = -1
                                var content = ""
                                var special = true
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "id" -> id = reader.nextInt()
                                        "content" -> content = reader.nextString()
                                        "special" -> special = reader.nextBoolean()
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                                if (id >= 0) {
                                    idToPiece[id] = content
                                    if (special) specialSet.add(id)
                                }
                            }
                            reader.endArray()
                        }
                        "decoder" -> {
                            val raw = readJsonNodeSummary(reader)
                            if (raw.contains("ByteLevel", ignoreCase = true)) {
                                isByteLevel = true
                            }
                        }
                        "model" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "vocab" -> {
                                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                            reader.beginObject()
                                            while (reader.hasNext()) {
                                                val token = reader.nextName()
                                                val id = reader.nextInt()
                                                idToPiece[id] = token
                                            }
                                            reader.endObject()
                                        } else if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                            reader.beginArray()
                                            var idx = 0
                                            while (reader.hasNext()) {
                                                reader.beginArray()
                                                val token = reader.nextString()
                                                while (reader.hasNext()) reader.skipValue()
                                                reader.endArray()
                                                idToPiece[idx] = token
                                                idx++
                                            }
                                            reader.endArray()
                                        } else {
                                            reader.skipValue()
                                        }
                                    }
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }

            // Detect GPT2 ByteLevel marker if decoder block was omitted
            if (!isByteLevel && idToPiece.values.any { it.startsWith("\u0120") }) {
                isByteLevel = true
            }

            return HuggingFaceBpeDecoder(
                idToPiece = idToPiece,
                specialIds = specialSet,
                isByteLevel = isByteLevel
            )
        }

        private fun readJsonNodeSummary(reader: JsonReader): String {
            val sb = StringBuilder()
            fun walk() {
                when (reader.peek()) {
                    JsonToken.BEGIN_OBJECT -> {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            sb.append(reader.nextName()).append(':')
                            walk()
                        }
                        reader.endObject()
                    }
                    JsonToken.BEGIN_ARRAY -> {
                        reader.beginArray()
                        while (reader.hasNext()) walk()
                        reader.endArray()
                    }
                    JsonToken.STRING -> sb.append(reader.nextString()).append(',')
                    else -> reader.skipValue()
                }
            }
            walk()
            return sb.toString()
        }
    }
}
