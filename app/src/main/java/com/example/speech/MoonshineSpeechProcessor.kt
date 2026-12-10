package com.example.speech

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.util.Log
import com.example.audio.AudioFrame
import com.example.model.SpeechConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.min

private const val TAG = "MoonshineProcessor"

internal class MoonshineTokensDecoder private constructor(
    private val tokenBytes: Map<Int, ByteArray>,
    val bosTokenId: Long,
    val eosTokenId: Long
) {
    fun decode(ids: List<Long>): String {
        if (ids.isEmpty()) return ""
        val baos = ByteArrayOutputStream(ids.size * 6)
        for (id in ids) {
            val intId = id.toInt()
            if (intId <= 2 || id == bosTokenId || id == eosTokenId) continue
            val bytes = tokenBytes[intId] ?: continue
            val preview = bytes.toString(Charsets.UTF_8)
            if (preview.startsWith("<") && preview.endsWith(">") && preview.length <= 24) {
                continue
            }
            baos.write(bytes)
        }
        return baos.toByteArray()
            .toString(Charsets.UTF_8)
            .replace('\u2581', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    companion object {
        fun fromFile(file: File): MoonshineTokensDecoder {
            return fromText(file.readText(Charsets.UTF_8))
        }

        fun fromText(content: String): MoonshineTokensDecoder {
            val rawEntries = ArrayList<Pair<String, Int>>(32768)
            content.lineSequence().forEach { rawLine ->
                val line = rawLine.trimEnd('\r', '\n')
                if (line.isBlank()) return@forEach
                val sepIdx = line.indexOfLast { it == ' ' || it == '\t' }
                if (sepIdx <= 0) return@forEach
                val tokenPart = line.substring(0, sepIdx)
                val idPart = line.substring(sepIdx + 1).trim().toIntOrNull() ?: return@forEach
                rawEntries.add(tokenPart to idPart)
            }

            // sherpa-onnx Moonshine tokens.txt encodes each token's UTF-8 bytes as Base64
            val sample = rawEntries.take(40)
            var validBase64Count = 0
            for ((tokenStr, _) in sample) {
                val decoded = decodeBase64Strict(tokenStr)
                if (decoded != null) {
                    validBase64Count++
                }
            }
            val useBase64 = sample.isNotEmpty() && (validBase64Count * 10 >= sample.size * 7)

            val map = HashMap<Int, ByteArray>(rawEntries.size)
            var detectedBos = 1L
            var detectedEos = 2L
            for ((tokenStr, id) in rawEntries) {
                val bytes = if (useBase64) {
                    decodeBase64Strict(tokenStr) ?: tokenStr.toByteArray(Charsets.UTF_8)
                } else {
                    tokenStr.toByteArray(Charsets.UTF_8)
                }
                map[id] = bytes
                val text = bytes.toString(Charsets.UTF_8)
                when (text) {
                    "<s>", "<|startoftranscript|>" -> detectedBos = id.toLong()
                    "</s>", "<|endoftext|>" -> detectedEos = id.toLong()
                }
            }
            return MoonshineTokensDecoder(map, detectedBos, detectedEos)
        }

        private fun decodeBase64Strict(input: String): ByteArray? {
            if (input.isEmpty() || input.length % 4 != 0) return null
            val out = ByteArrayOutputStream((input.length * 3) / 4)
            var i = 0
            while (i < input.length) {
                val c0 = base64Val(input[i++])
                val c1 = base64Val(input[i++])
                val ch2 = input[i++]
                val ch3 = input[i++]
                if (c0 < 0 || c1 < 0) return null

                val c2 = if (ch2 == '=') -2 else base64Val(ch2)
                val c3 = if (ch3 == '=') -2 else base64Val(ch3)
                if (c2 == -1 || c3 == -1) return null
                if (c2 == -2 && c3 != -2) return null

                val triple = (c0 shl 18) or (c1 shl 12) or
                    ((if (c2 >= 0) c2 else 0) shl 6) or
                    (if (c3 >= 0) c3 else 0)

                out.write((triple shr 16) and 0xFF)
                if (c2 >= 0) out.write((triple shr 8) and 0xFF)
                if (c3 >= 0) out.write(triple and 0xFF)
            }
            return out.toByteArray()
        }

        private fun base64Val(ch: Char): Int = when (ch) {
            in 'A'..'Z' -> ch - 'A'
            in 'a'..'z' -> ch - 'a' + 26
            in '0'..'9' -> ch - '0' + 52
            '+', '-' -> 62
            '/', '_' -> 63
            else -> -1
        }
    }
}

class MoonshineSpeechProcessor(
    modelDir: File,
    private val scope: CoroutineScope,
    private val config: SpeechConfig,
    private val deduplicator: TextDeduplicator,
    private val onEmission: suspend (SpeechEmission) -> Unit
) : StreamingSpeechProcessor {

    companion object {
        private const val SAMPLE_RATE = 16_000
        private const val PRE_ROLL_MAX_SAMPLES = 2_400 // 150ms
        private const val MIN_SPEECH_SAMPLES = 6_400 // 0.40s
        private const val MAX_CHUNK_SAMPLES = 44_000 // 2.75s
        private const val SILENCE_FLUSH_MS = 420L

        internal fun findFile(dir: File, vararg names: String): File? {
            return names.map { File(dir, it) }.firstOrNull { it.isFile && it.length() > 1024L }
        }

        fun isValidModelDir(dir: File): Boolean {
            if (!dir.exists() || !dir.isDirectory) return false
            val tokens = findFile(dir, "tokens.txt")
            val preprocess = findFile(dir, "preprocess.onnx")
            val encode = findFile(dir, "encode.onnx", "encode.int8.onnx")
            val uncached = findFile(dir, "uncached_decode.onnx", "uncached_decode.int8.onnx")
            val cached = findFile(dir, "cached_decode.onnx", "cached_decode.int8.onnx")
            return tokens != null && preprocess != null && encode != null &&
                uncached != null && cached != null
        }
    }

    private var env: OrtEnvironment? = null
    private var preprocessSession: OrtSession? = null
    private var encodeSession: OrtSession? = null
    private var uncachedDecodeSession: OrtSession? = null
    private var cachedDecodeSession: OrtSession? = null
    private var tokensDecoder: MoonshineTokensDecoder? = null

    private val inferenceMutex = Mutex()
    private val released = AtomicBoolean(false)
    private val queuedChunkSeq = AtomicLong(0L)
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

        val tokensFile = findFile(modelDir, "tokens.txt")!!
        val preprocessFile = findFile(modelDir, "preprocess.onnx")!!
        val encodeFile = findFile(modelDir, "encode.onnx", "encode.int8.onnx")!!
        val uncachedFile = findFile(modelDir, "uncached_decode.onnx", "uncached_decode.int8.onnx")!!
        val cachedFile = findFile(modelDir, "cached_decode.onnx", "cached_decode.int8.onnx")!!

        val decoder = MoonshineTokensDecoder.fromFile(tokensFile)
        val ortEnv = OrtEnvironment.getEnvironment()
        val threads = min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(threads)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }

        val prepSess = ortEnv.createSession(preprocessFile.absolutePath, opts)
        val encSess = ortEnv.createSession(encodeFile.absolutePath, opts)
        val uncachedSess = ortEnv.createSession(uncachedFile.absolutePath, opts)
        val cachedSess = ortEnv.createSession(cachedFile.absolutePath, opts)
        runCatching { opts.close() }

        env = ortEnv
        tokensDecoder = decoder
        preprocessSession = prepSess
        encodeSession = encSess
        uncachedDecodeSession = uncachedSess
        cachedDecodeSession = cachedSess

        Log.i(
            TAG,
            "Initialized Moonshine v1 ONNX (${modelDir.name}) bos=${decoder.bosTokenId} eos=${decoder.eosTokenId}"
        )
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

        val myChunkSeq = queuedChunkSeq.incrementAndGet()
        activeJob = scope.launch(Dispatchers.IO) {
            runInferenceAndEmit(chunk, myChunkSeq)
        }
    }

    private suspend fun runInferenceAndEmit(audioSamples: FloatArray, chunkSeq: Long) {
        inferenceMutex.withLock {
            if (released.get()) return
            // Drop stale intermediate chunks if speech fell 2+ chunks behind CPU inference
            if (queuedChunkSeq.get() - chunkSeq >= 2L) return
            val ortEnv = env ?: return
            val prepSess = preprocessSession ?: return
            val encSess = encodeSession ?: return
            val uncachedSess = uncachedDecodeSession ?: return
            val cachedSess = cachedDecodeSession ?: return
            val decoder = tokensDecoder ?: return

            var audioTensor: OnnxTensor? = null
            var encSeqLenTensor: OnnxTensor? = null
            val kvCaches = ArrayList<OnnxTensor>()

            try {
                val numSamples = audioSamples.size.toLong()
                audioTensor = OnnxTensor.createTensor(
                    ortEnv,
                    FloatBuffer.wrap(audioSamples),
                    longArrayOf(1L, numSamples)
                )
                val prepInputName = prepSess.inputNames.firstOrNull() ?: "args_0"

                prepSess.run(mapOf(prepInputName to audioTensor)).use { prepResult ->
                    val featuresTensor = prepResult.get(0) as? OnnxTensor ?: return
                    val featureShape = (featuresTensor.info as? TensorInfo)?.shape
                    val featureSeqLen = featureShape?.getOrNull(1) ?: 1L

                    val encInNames = encSess.inputNames.toList()
                    val encInputs = HashMap<String, OnnxTensor>(encInNames.size)
                    encInputs[encInNames[0]] = featuresTensor
                    if (encInNames.size > 1) {
                        val seqInputName = encInNames[1]
                        val seqTensor = createScalarOr1DIntTensor(
                            ortEnv = ortEnv,
                            info = encSess.inputInfo[seqInputName]?.info as? TensorInfo,
                            value = featureSeqLen
                        )
                        encSeqLenTensor = seqTensor
                        encInputs[seqInputName] = seqTensor
                    }

                    encSess.run(encInputs).use { encResult ->
                        val contextTensor = encResult.get(0) as? OnnxTensor ?: return
                        val durationSec = audioSamples.size.toDouble() / SAMPLE_RATE.toDouble()
                        val maxTokens = (durationSec * 7.0 + 5.0).toInt().coerceIn(10, 42)

                        val generated = ArrayList<Long>(maxTokens)
                        var currentLen = 1L

                        // Step 0: uncached_decode
                        var step0TokensTensor: OnnxTensor? = null
                        var step0LenTensor: OnnxTensor? = null
                        var firstNextToken = decoder.eosTokenId
                        try {
                            val uncachedInNames = uncachedSess.inputNames.toList()
                            val uncachedInputs = HashMap<String, OnnxTensor>(uncachedInNames.size)
                            for (name in uncachedInNames) {
                                val tInfo = uncachedSess.inputInfo[name]?.info as? TensorInfo
                                val rank = tInfo?.shape?.size ?: -1
                                when {
                                    rank == 2 && isIntType(tInfo?.type) -> {
                                        val t = createToken2DTensor(ortEnv, tInfo, decoder.bosTokenId)
                                        step0TokensTensor = t
                                        uncachedInputs[name] = t
                                    }
                                    rank == 3 -> {
                                        uncachedInputs[name] = contextTensor
                                    }
                                    rank <= 1 && isIntType(tInfo?.type) -> {
                                        val t = createScalarOr1DIntTensor(ortEnv, tInfo, currentLen)
                                        step0LenTensor = t
                                        uncachedInputs[name] = t
                                    }
                                }
                            }
                            // Positional fallback if graph metadata lacked explicit ranks
                            if (uncachedInNames.size >= 2 && uncachedInputs.size < uncachedInNames.size) {
                                if (!uncachedInputs.containsKey(uncachedInNames[0])) {
                                    val t = step0TokensTensor ?: createToken2DTensor(
                                        ortEnv,
                                        uncachedSess.inputInfo[uncachedInNames[0]]?.info as? TensorInfo,
                                        decoder.bosTokenId
                                    ).also { step0TokensTensor = it }
                                    uncachedInputs[uncachedInNames[0]] = t
                                }
                                if (!uncachedInputs.containsKey(uncachedInNames[1])) {
                                    uncachedInputs[uncachedInNames[1]] = contextTensor
                                }
                                if (uncachedInNames.size >= 3 && !uncachedInputs.containsKey(uncachedInNames[2])) {
                                    val t = step0LenTensor ?: createScalarOr1DIntTensor(
                                        ortEnv,
                                        uncachedSess.inputInfo[uncachedInNames[2]]?.info as? TensorInfo,
                                        currentLen
                                    ).also { step0LenTensor = it }
                                    uncachedInputs[uncachedInNames[2]] = t
                                }
                            }

                            uncachedSess.run(uncachedInputs).use { uncachedRes ->
                                val logits = uncachedRes.get(0) as? OnnxTensor ?: return
                                firstNextToken = pickNextTokenId(
                                    logitsTensor = logits,
                                    generated = generated,
                                    eosTokenId = decoder.eosTokenId
                                )
                                for (k in 1 until uncachedRes.size()) {
                                    val kv = uncachedRes.get(k) as? OnnxTensor ?: continue
                                    kvCaches.add(cloneTensor(ortEnv, kv))
                                }
                            }
                        } finally {
                            runCatching { step0TokensTensor?.close() }
                            runCatching { step0LenTensor?.close() }
                        }

                        if (firstNextToken != decoder.eosTokenId) {
                            generated.add(firstNextToken)
                            var lastToken = firstNextToken
                            val cachedInNames = cachedSess.inputNames.toList()

                            // Subsequent steps: cached_decode
                            for (step in 1 until maxTokens) {
                                if (released.get()) break
                                currentLen += 1L
                                var stepTokensTensor: OnnxTensor? = null
                                var stepLenTensor: OnnxTensor? = null
                                try {
                                    val cachedInputs = HashMap<String, OnnxTensor>(cachedInNames.size)
                                    val tokName = cachedInNames[0]
                                    stepTokensTensor = createToken2DTensor(
                                        ortEnv,
                                        cachedSess.inputInfo[tokName]?.info as? TensorInfo,
                                        lastToken
                                    )
                                    cachedInputs[tokName] = stepTokensTensor
                                    cachedInputs[cachedInNames[1]] = contextTensor
                                    val lenName = cachedInNames[2]
                                    stepLenTensor = createScalarOr1DIntTensor(
                                        ortEnv,
                                        cachedSess.inputInfo[lenName]?.info as? TensorInfo,
                                        currentLen
                                    )
                                    cachedInputs[lenName] = stepLenTensor

                                    val cacheCount = min(kvCaches.size, cachedInNames.size - 3)
                                    for (k in 0 until cacheCount) {
                                        cachedInputs[cachedInNames[k + 3]] = kvCaches[k]
                                    }

                                    var stepNextToken = decoder.eosTokenId
                                    val newCaches = ArrayList<OnnxTensor>(kvCaches.size)
                                    cachedSess.run(cachedInputs).use { cachedRes ->
                                        val logits = cachedRes.get(0) as? OnnxTensor ?: return
                                        stepNextToken = pickNextTokenId(
                                            logitsTensor = logits,
                                            generated = generated,
                                            eosTokenId = decoder.eosTokenId
                                        )
                                        if (stepNextToken != decoder.eosTokenId) {
                                            for (k in 1 until cachedRes.size()) {
                                                val kv = cachedRes.get(k) as? OnnxTensor ?: continue
                                                newCaches.add(cloneTensor(ortEnv, kv))
                                            }
                                        }
                                    }

                                    kvCaches.forEach { old -> runCatching { old.close() } }
                                    kvCaches.clear()
                                    kvCaches.addAll(newCaches)

                                    if (stepNextToken == decoder.eosTokenId) break
                                    generated.add(stepNextToken)
                                    lastToken = stepNextToken
                                } finally {
                                    runCatching { stepTokensTensor?.close() }
                                    runCatching { stepLenTensor?.close() }
                                }
                            }
                        }

                        val decoded = decoder.decode(generated).trim()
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
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Moonshine inference error", e)
            } finally {
                kvCaches.forEach { t -> runCatching { t.close() } }
                runCatching { encSeqLenTensor?.close() }
                runCatching { audioTensor?.close() }
            }
        }
    }

    private fun isIntType(type: OnnxJavaType?): Boolean {
        return type == OnnxJavaType.INT32 || type == OnnxJavaType.INT64
    }

    private fun createToken2DTensor(
        ortEnv: OrtEnvironment,
        info: TensorInfo?,
        tokenId: Long
    ): OnnxTensor {
        val shape = longArrayOf(1L, 1L)
        return if (info?.type == OnnxJavaType.INT32) {
            OnnxTensor.createTensor(ortEnv, IntBuffer.wrap(intArrayOf(tokenId.toInt())), shape)
        } else {
            OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(longArrayOf(tokenId)), shape)
        }
    }

    private fun createScalarOr1DIntTensor(
        ortEnv: OrtEnvironment,
        info: TensorInfo?,
        value: Long
    ): OnnxTensor {
        val isScalar = info?.shape?.isEmpty() == true
        val isInt32 = info?.type == OnnxJavaType.INT32
        return when {
            isScalar && isInt32 -> OnnxTensor.createTensor(ortEnv, value.toInt())
            isScalar -> OnnxTensor.createTensor(ortEnv, value)
            isInt32 -> OnnxTensor.createTensor(ortEnv, IntBuffer.wrap(intArrayOf(value.toInt())), longArrayOf(1L))
            else -> OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(longArrayOf(value)), longArrayOf(1L))
        }
    }

    private fun cloneTensor(ortEnv: OrtEnvironment, src: OnnxTensor): OnnxTensor {
        val info = src.info as TensorInfo
        return when (info.type) {
            OnnxJavaType.INT32 -> {
                val b = src.intBuffer
                b.rewind()
                val arr = IntArray(b.remaining())
                b.get(arr)
                OnnxTensor.createTensor(ortEnv, IntBuffer.wrap(arr), info.shape)
            }
            OnnxJavaType.INT64 -> {
                val b = src.longBuffer
                b.rewind()
                val arr = LongArray(b.remaining())
                b.get(arr)
                OnnxTensor.createTensor(ortEnv, LongBuffer.wrap(arr), info.shape)
            }
            else -> {
                val b = src.floatBuffer
                b.rewind()
                val arr = FloatArray(b.remaining())
                b.get(arr)
                OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(arr), info.shape)
            }
        }
    }

    private fun pickNextTokenId(
        logitsTensor: OnnxTensor,
        generated: List<Long>,
        eosTokenId: Long
    ): Long {
        val info = logitsTensor.info as TensorInfo
        val shape = info.shape
        val seqLen = if (shape.size >= 3) (shape[1].toInt().coerceAtLeast(1)) else 1
        val vocabSize = shape.lastOrNull()?.toInt() ?: return eosTokenId

        val buf: FloatBuffer = logitsTensor.floatBuffer
        val offset = (seqLen - 1) * vocabSize
        buf.position(offset)

        val bannedIds = if (generated.size >= 2) {
            val prev2 = generated[generated.size - 2]
            val prev1 = generated[generated.size - 1]
            buildSet {
                for (i in 0..generated.size - 3) {
                    if (generated[i] == prev2 && generated[i + 1] == prev1) {
                        add(generated[i + 2])
                    }
                }
                if (generated.size >= 3 &&
                    generated[generated.size - 1] == generated[generated.size - 2] &&
                    generated[generated.size - 2] == generated[generated.size - 3]
                ) {
                    add(generated.last())
                }
            }
        } else {
            emptySet()
        }

        var bestId = 0
        var bestVal = Float.NEGATIVE_INFINITY
        for (v in 0 until vocabSize) {
            val score = buf.get()
            if (v.toLong() in bannedIds) continue
            if (score > bestVal) {
                bestVal = score
                bestId = v
            }
        }
        return bestId.toLong()
    }

    override suspend fun flush() {
        if (!released.get() && hasSpeechInBuffer && activeCount >= MIN_SPEECH_SAMPLES) {
            val chunk = activeBuffer.copyOf(activeCount)
            resetActiveBuffer()
            val seq = queuedChunkSeq.incrementAndGet()
            runInferenceAndEmit(chunk, seq)
        }
    }

    override fun release() {
        released.set(true)
        activeJob?.cancel()
        activeJob = null
        resetActiveBuffer()
        preRollCount = 0
        runCatching { cachedDecodeSession?.close() }
        runCatching { uncachedDecodeSession?.close() }
        runCatching { encodeSession?.close() }
        runCatching { preprocessSession?.close() }
        cachedDecodeSession = null
        uncachedDecodeSession = null
        encodeSession = null
        preprocessSession = null
        tokensDecoder = null
        env = null
    }
}
