package com.example.translation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import com.example.onnx.HuggingFaceUnigramTokenizer
import com.example.onnx.OnnxSeq2SeqRunner
import java.io.File
import java.nio.LongBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.min

private const val TAG = "NllbOnnxTranslator"

class NllbOnnxTranslator {

    private val mutex = Mutex()
    private var loadedModelDirPath: String? = null
    private var env: OrtEnvironment? = null
    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null
    private var seq2SeqRunner: OnnxSeq2SeqRunner? = null
    private var tokenizer: HuggingFaceUnigramTokenizer? = null
    private var eosId: Long = 2L
    private var pesArabId: Long = 256145L

    companion object {
        fun isValidModelDir(dir: File): Boolean {
            if (!dir.exists() || !dir.isDirectory) return false
            val tok = File(dir, "tokenizer.json")
            val enc = File(dir, "encoder.onnx")
            val dec = File(dir, "decoder.onnx")
            return tok.isFile && tok.length() > 1024L &&
                enc.isFile && enc.length() > 1024L &&
                dec.isFile && dec.length() > 1024L
        }
    }

    suspend fun ensureLoaded(modelDir: File): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (loadedModelDirPath == modelDir.absolutePath &&
                encoderSession != null &&
                decoderSession != null &&
                tokenizer != null
            ) {
                return@withLock true
            }
            closeLocked()
            if (!isValidModelDir(modelDir)) {
                return@withLock false
            }

            val ortEnv = OrtEnvironment.getEnvironment()
            val threads = min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(1))
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(threads)
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            }

            val tok = HuggingFaceUnigramTokenizer.fromFile(File(modelDir, "tokenizer.json"))
            val enc = ortEnv.createSession(File(modelDir, "encoder.onnx").absolutePath, opts)
            val dec = ortEnv.createSession(File(modelDir, "decoder.onnx").absolutePath, opts)
            runCatching { opts.close() }

            env = ortEnv
            tokenizer = tok
            encoderSession = enc
            decoderSession = dec
            seq2SeqRunner = OnnxSeq2SeqRunner(ortEnv, dec)
            eosId = (tok.tokenId("</s>") ?: 2).toLong()
            pesArabId = (tok.tokenId("pes_Arab")
                ?: throw IllegalStateException("توکن زبان فارسی (pes_Arab) در tokenizer.json مدل NLLB یافت نشد")).toLong()
            loadedModelDirPath = modelDir.absolutePath
            Log.i(TAG, "Loaded NLLB-200 ONNX from ${modelDir.absolutePath} (pesArabId=$pesArabId)")
            true
        }
    }

    suspend fun translate(modelDir: File, englishText: String, isQuestion: Boolean): String =
        withContext(Dispatchers.IO) {
            val loaded = ensureLoaded(modelDir)
            if (!loaded) {
                throw IllegalStateException(
                    "مدل آفلاین پیشرفته NLLB-200 دانلود یا کامل نشده است. از بخش «مدل‌ها» آن را دانلود کنید."
                )
            }

            mutex.withLock {
                val ortEnv = env ?: throw IllegalStateException("ORT محیط آماده نیست")
                val enc = encoderSession ?: throw IllegalStateException("Encoder آماده نیست")
                val runner = seq2SeqRunner ?: throw IllegalStateException("Decoder آماده نیست")
                val tok = tokenizer ?: throw IllegalStateException("Tokenizer آماده نیست")

                val inputIds = tok.encode(
                    text = englishText,
                    srcLangToken = "eng_Latn",
                    eosToken = "</s>"
                )
                if (inputIds.isEmpty()) return@withLock ""

                val seqLen = inputIds.size.toLong()
                val attentionMaskArr = LongArray(inputIds.size) { 1L }

                val inputIdsTensor = OnnxTensor.createTensor(
                    ortEnv,
                    LongBuffer.wrap(inputIds),
                    longArrayOf(1L, seqLen)
                )
                val attentionTensor = OnnxTensor.createTensor(
                    ortEnv,
                    LongBuffer.wrap(attentionMaskArr),
                    longArrayOf(1L, seqLen)
                )

                try {
                    val encInputs = HashMap<String, OnnxTensor>(2).apply {
                        put("input_ids", inputIdsTensor)
                        if ("attention_mask" in enc.inputNames) {
                            put("attention_mask", attentionTensor)
                        }
                    }

                    enc.run(encInputs).use { encResult ->
                        val hiddenTensor = (encResult.get("last_hidden_state").orElse(null)
                            ?: encResult.get(0)) as? OnnxTensor
                            ?: throw IllegalStateException("خروجی Encoder مدل NLLB نامعتبر است")

                        val maxNewTokens = (inputIds.size * 2 + 12).coerceIn(24, 96)
                        val generatedIds = runner.decodeGreedy(
                            initialDecoderIds = longArrayOf(eosId, pesArabId),
                            encoderHiddenStates = hiddenTensor,
                            encoderAttentionMask = attentionTensor,
                            eosTokenId = eosId,
                            maxNewTokens = maxNewTokens,
                            preventTrigramRepeat = true
                        )
                        val rawFa = tok.decode(generatedIds)
                        PersianPostProcessor.clean(rawFa, isQuestion)
                    }
                } finally {
                    runCatching { inputIdsTensor.close() }
                    runCatching { attentionTensor.close() }
                }
            }
        }

    private fun closeLocked() {
        loadedModelDirPath = null
        seq2SeqRunner = null
        tokenizer = null
        runCatching { decoderSession?.close() }
        decoderSession = null
        runCatching { encoderSession?.close() }
        encoderSession = null
        env = null
    }

    fun close() {
        runCatching { encoderSession?.close() }
        runCatching { decoderSession?.close() }
        loadedModelDirPath = null
        seq2SeqRunner = null
        tokenizer = null
        encoderSession = null
        decoderSession = null
        env = null
    }
}
