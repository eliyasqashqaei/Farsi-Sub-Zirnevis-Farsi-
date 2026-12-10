package com.example.onnx

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.LongBuffer

data class PastKvSpec(
    val inputName: String,
    val presentName: String,
    val numHeads: Long,
    val headDim: Long,
    val isEncoderKv: Boolean
)

class OnnxSeq2SeqRunner(
    private val env: OrtEnvironment,
    private val decoderSession: OrtSession
) {
    private val inputNames = decoderSession.inputNames
    private val hasUseCacheBranch = "use_cache_branch" in inputNames
    private val useCacheIsScalar = (decoderSession.inputInfo["use_cache_branch"]?.info as? TensorInfo)
        ?.shape?.isEmpty() == true
    private val hasEncoderAttentionMask = "encoder_attention_mask" in inputNames
    private val hasEncoderHiddenStates = "encoder_hidden_states" in inputNames

    private val pastKvSpecs: List<PastKvSpec> = decoderSession.inputInfo
        .filterKeys { it.startsWith("past_key_values.") }
        .mapNotNull { (name, nodeInfo) ->
            val tInfo = nodeInfo.info as? TensorInfo ?: return@mapNotNull null
            val shape = tInfo.shape
            val heads = shape.getOrNull(1)?.takeIf { it > 0 } ?: 8L
            val headDim = shape.getOrNull(3)?.takeIf { it > 0 } ?: 64L
            val presentName = name.replaceFirst("past_key_values.", "present.")
            PastKvSpec(
                inputName = name,
                presentName = presentName,
                numHeads = heads,
                headDim = headDim,
                isEncoderKv = name.contains(".encoder.")
            )
        }

    fun decodeGreedy(
        initialDecoderIds: LongArray,
        encoderHiddenStates: OnnxTensor,
        encoderAttentionMask: OnnxTensor? = null,
        eosTokenId: Long,
        maxNewTokens: Int = 64,
        preventTrigramRepeat: Boolean = true
    ): List<Long> {
        val generated = ArrayList<Long>(maxNewTokens)
        val allTokens = initialDecoderIds.toMutableList()
        var currentKv = HashMap<String, OnnxTensor>()

        try {
            for (step in 0 until maxNewTokens) {
                val stepInputIds = if (hasUseCacheBranch && step > 0) {
                    longArrayOf(generated.last())
                } else {
                    allTokens.toLongArray()
                }

                val stepTensorsToClose = ArrayList<OnnxTensor>()
                val inputs = HashMap<String, OnnxTensor>()
                try {
                    val idsTensor = OnnxTensor.createTensor(
                        env,
                        LongBuffer.wrap(stepInputIds),
                        longArrayOf(1L, stepInputIds.size.toLong())
                    )
                    stepTensorsToClose.add(idsTensor)
                    inputs["input_ids"] = idsTensor

                    if (hasEncoderHiddenStates) {
                        inputs["encoder_hidden_states"] = encoderHiddenStates
                    }
                    if (hasEncoderAttentionMask && encoderAttentionMask != null) {
                        inputs["encoder_attention_mask"] = encoderAttentionMask
                    }

                    if (hasUseCacheBranch) {
                        val useCacheVal = step > 0
                        val boolTensor = if (useCacheIsScalar) {
                            OnnxTensor.createTensor(env, useCacheVal)
                        } else {
                            OnnxTensor.createTensor(env, booleanArrayOf(useCacheVal))
                        }
                        stepTensorsToClose.add(boolTensor)
                        inputs["use_cache_branch"] = boolTensor
                    }

                    for (spec in pastKvSpecs) {
                        val existing = currentKv[spec.inputName]
                        if (existing != null) {
                            inputs[spec.inputName] = existing
                        } else {
                            val emptyKv = OnnxTensor.createTensor(
                                env,
                                FloatBuffer.allocate(0),
                                longArrayOf(1L, spec.numHeads, 0L, spec.headDim)
                            )
                            stepTensorsToClose.add(emptyKv)
                            inputs[spec.inputName] = emptyKv
                        }
                    }

                    decoderSession.run(inputs).use { result ->
                        val logitsTensor = result.get(0) as? OnnxTensor ?: return generated
                        val nextId = pickNextTokenId(
                            logitsTensor = logitsTensor,
                            generated = generated,
                            eosTokenId = eosTokenId,
                            preventTrigramRepeat = preventTrigramRepeat
                        )

                        if (nextId == eosTokenId) {
                            return generated
                        }
                        generated.add(nextId)
                        allTokens.add(nextId)

                        if (hasUseCacheBranch && pastKvSpecs.isNotEmpty()) {
                            val nextKv = HashMap<String, OnnxTensor>(pastKvSpecs.size)
                            for (spec in pastKvSpecs) {
                                if (spec.isEncoderKv) {
                                    val prevEncoder = currentKv.remove(spec.inputName)
                                    if (prevEncoder != null) {
                                        nextKv[spec.inputName] = prevEncoder
                                        continue
                                    }
                                }
                                val presentOpt = result.get(spec.presentName)
                                val presentTensor = presentOpt.orElse(null) as? OnnxTensor
                                val presentSeqLen = (presentTensor?.info as? TensorInfo)?.shape?.getOrNull(2) ?: 0L
                                if (presentTensor != null && presentSeqLen > 0L) {
                                    // Copy tensor data so we can safely close OrtSession.Result
                                    val copied = cloneFloatTensor(presentTensor)
                                    nextKv[spec.inputName] = copied
                                }
                            }
                            // Close superseded KV tensors
                            currentKv.values.forEach { old -> runCatching { old.close() } }
                            currentKv = nextKv
                        }
                    }
                } finally {
                    stepTensorsToClose.forEach { t -> runCatching { t.close() } }
                }
            }
        } finally {
            currentKv.values.forEach { t -> runCatching { t.close() } }
        }

        return generated
    }

    private fun cloneFloatTensor(src: OnnxTensor): OnnxTensor {
        val info = src.info as TensorInfo
        val srcBuf = src.floatBuffer
        srcBuf.rewind()
        val copyArr = FloatArray(srcBuf.remaining())
        srcBuf.get(copyArr)
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(copyArr), info.shape)
    }

    private fun pickNextTokenId(
        logitsTensor: OnnxTensor,
        generated: List<Long>,
        eosTokenId: Long,
        preventTrigramRepeat: Boolean
    ): Long {
        val info = logitsTensor.info as TensorInfo
        val shape = info.shape
        val seqLen = shape.getOrNull(1)?.toInt() ?: 1
        val vocabSize = shape.getOrNull(2)?.toInt() ?: return eosTokenId

        val buf: FloatBuffer = logitsTensor.floatBuffer
        val offset = (seqLen - 1) * vocabSize
        buf.position(offset)

        val bannedIds = if (preventTrigramRepeat && generated.size >= 2) {
            val prev2 = generated[generated.size - 2]
            val prev1 = generated[generated.size - 1]
            buildSet {
                for (i in 0..generated.size - 3) {
                    if (generated[i] == prev2 && generated[i + 1] == prev1) {
                        add(generated[i + 2])
                    }
                }
                // Also avoid 4x identical consecutive token spam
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
}
