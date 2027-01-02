/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * FontGPT v2.6 cache-aware ONNX runtime.
 * The model is imported separately; model weights are never packaged in the APK.
 */
package dev.shell.photoeditor.models

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.LongBuffer

/**
 * Owns the cache tensors used by one generated glyph. The prefill result is
 * retained because it also owns the immutable text-context mask and cross-KV
 * tensors. Only the current self-attention KV result is replaced per token.
 */
internal class FontGptDecodeState internal constructor(
    internal val persistentResult: OrtSession.Result,
    internal var currentResult: OrtSession.Result,
    internal var position: Long,
    internal var logits: FloatArray,
    internal var penOutputName: String,
    internal var startOutputName: String,
) : AutoCloseable {
    private var closed = false

    internal fun replaceCurrent(
        next: OrtSession.Result,
        nextPosition: Long,
        nextLogits: FloatArray,
    ) {
        check(!closed) { "FONTGPT_CACHE_STATE_ALREADY_CLOSED" }
        if (currentResult !== persistentResult) currentResult.close()
        currentResult = next
        position = nextPosition
        logits = nextLogits
        penOutputName = "pen_xy_out"
        startOutputName = "start_xy_out"
    }

    override fun close() {
        if (closed) return
        closed = true
        if (currentResult !== persistentResult) currentResult.close()
        persistentResult.close()
    }
}

/**
 * Opens either the cache-aware prefill/decode pair or a legacy full-prefix
 * graph. New packages use the two-graph path: one prefill for the reference
 * prefix and one incremental graph call per generated token.
 */
internal class FontGptOnnxRuntime private constructor(
    private val environment: OrtEnvironment,
    private val fullSession: OrtSession?,
    private val prefillSession: OrtSession?,
    private val decodeSession: OrtSession?,
) : AutoCloseable {

    companion object {
        const val MODEL_FILE_NAME = "fontgpt_v2.6_fp32.onnx"
        const val PREFILL_FILE_NAME = "fontgpt_v2.6_fp32_prefill.onnx"
        const val DECODE_FILE_NAME = "fontgpt_v2.6_fp32_decode.onnx"
        const val SHARED_WEIGHTS_FILE_NAME = "fontgpt_v2.6_fp32.weights"
        const val TEXT_CONTEXT_LENGTH = 65
        const val VOCABULARY_SIZE = 1710

        private const val MODEL_MIN_BYTES = 400_000_000L
        private const val MODEL_MAX_BYTES = 700_000_000L
        private const val CACHE_GRAPH_MAX_BYTES = 256_000_000L
        private const val MAX_PREFIX_TOKENS = 2560
        private const val CACHE_LAYER_COUNT = 18

        suspend fun create(context: Context): FontGptOnnxRuntime =
            withContext(Dispatchers.IO) {
                val directory = ModelStorage.directory(context.applicationContext)
                val prefillFile = File(directory, PREFILL_FILE_NAME)
                val decodeFile = File(directory, DECODE_FILE_NAME)
                val weightsFile = File(directory, SHARED_WEIGHTS_FILE_NAME)
                val hasAnyCachePart = prefillFile.exists() || decodeFile.exists() || weightsFile.exists()
                val hasCompleteCachePair =
                    prefillFile.isFile && decodeFile.isFile && weightsFile.isFile

                require(!hasAnyCachePart || hasCompleteCachePair) {
                    "FONTGPT_CACHE_PACKAGE_INCOMPLETE: prefill, decode and shared weights must be imported together"
                }

                val environment = OrtEnvironment.getEnvironment()
                val options = OrtSession.SessionOptions().apply {
                    // The exporter has already folded constants. Avoid the very
                    // expensive full-graph ALL_OPT pass on the phone at startup.
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                    setIntraOpNumThreads(4)
                    setInterOpNumThreads(1)
                }

                if (hasCompleteCachePair) {
                    require(weightsFile.length() in MODEL_MIN_BYTES..MODEL_MAX_BYTES) {
                        "FONTGPT_SHARED_WEIGHTS_SIZE_INVALID: \${weightsFile.length()} bytes"
                    }
                    require(
                        prefillFile.length() in 1L..CACHE_GRAPH_MAX_BYTES &&
                            decodeFile.length() in 1L..CACHE_GRAPH_MAX_BYTES
                    ) {
                        "FONTGPT_CACHE_GRAPH_SIZE_INVALID: prefill=\${prefillFile.length()} decode=\${decodeFile.length()}"
                    }

                    var prefill: OrtSession? = null
                    try {
                        prefill = environment.createSession(prefillFile.absolutePath, options)
                        val decode = environment.createSession(decodeFile.absolutePath, options)
                        try {
                            validateCacheSessions(prefill, decode)
                            FontGptOnnxRuntime(environment, null, prefill, decode)
                        } catch (failure: Throwable) {
                            decode.close()
                            throw failure
                        }
                    } catch (failure: Throwable) {
                        prefill?.close()
                        throw failure
                    } finally {
                        options.close()
                    }
                } else {
                    val modelFile = File(directory, MODEL_FILE_NAME)
                    require(modelFile.isFile) {
                        "FONTGPT_MODEL_MISSING: expected cache-aware package or \${modelFile.absolutePath}"
                    }
                    require(modelFile.length() in MODEL_MIN_BYTES..MODEL_MAX_BYTES) {
                        "FONTGPT_MODEL_SIZE_INVALID: \${modelFile.length()} bytes"
                    }
                    try {
                        val session = environment.createSession(modelFile.absolutePath, options)
                        try {
                            val requiredInputs = setOf("tokens", "text_context")
                            val missingInputs = requiredInputs - session.inputNames
                            require(missingInputs.isEmpty()) {
                                "FONTGPT_ONNX_INPUTS_MISSING: \${missingInputs.joinToString()}"
                            }
                            require("next_token_logits" in session.outputNames) {
                                "FONTGPT_ONNX_OUTPUT_MISSING: next_token_logits"
                            }
                            FontGptOnnxRuntime(environment, session, null, null)
                        } catch (failure: Throwable) {
                            session.close()
                            throw failure
                        }
                    } finally {
                        options.close()
                    }
                }
            }

        private fun validateCacheSessions(prefill: OrtSession, decode: OrtSession) {
            val prefillInputs = setOf("tokens", "text_context")
            val prefillOutputs = mutableSetOf(
                "next_token_logits", "context_mask", "cross_key", "cross_value",
                "target_label", "pen_xy", "start_xy",
            )
            val decodeInputs = mutableSetOf(
                "token", "position", "pen_xy", "start_xy", "target_label",
                "context_mask", "cross_key", "cross_value", "self_mask",
            )
            val decodeOutputs = mutableSetOf(
                "next_token_logits", "pen_xy_out", "start_xy_out",
            )
            repeat(CACHE_LAYER_COUNT) { index ->
                prefillOutputs += "cache_$index"
                decodeInputs += "past_cache_$index"
                decodeOutputs += "cache_$index"
            }
            val missingPrefillInputs = prefillInputs - prefill.inputNames
            val missingPrefillOutputs = prefillOutputs - prefill.outputNames
            val missingDecodeInputs = decodeInputs - decode.inputNames
            val missingDecodeOutputs = decodeOutputs - decode.outputNames
            require(
                missingPrefillInputs.isEmpty() && missingPrefillOutputs.isEmpty() &&
                    missingDecodeInputs.isEmpty() && missingDecodeOutputs.isEmpty()
            ) {
                "FONTGPT_CACHE_GRAPH_IO_MISMATCH: " +
                    "prefillInputs=$missingPrefillInputs; prefillOutputs=$missingPrefillOutputs; " +
                    "decodeInputs=$missingDecodeInputs; decodeOutputs=$missingDecodeOutputs"
            }
        }
    }

    val supportsKvCache: Boolean
        get() = prefillSession != null && decodeSession != null

    private val inferenceLock = Any()

    private fun outputTensor(result: OrtSession.Result, name: String): OnnxTensor =
        result.get(name).orElseThrow {
            IllegalStateException("FONTGPT_ONNX_OUTPUT_MISSING: $name")
        } as? OnnxTensor ?: error("FONTGPT_ONNX_OUTPUT_NOT_TENSOR: $name")

    private fun readLogits(result: OrtSession.Result): FloatArray {
        val tensor = outputTensor(result, "next_token_logits")
        val buffer = tensor.floatBuffer.duplicate()
        buffer.rewind()
        require(buffer.remaining() == VOCABULARY_SIZE) {
            "FONTGPT_ONNX_LOGITS_SIZE_INVALID: \${buffer.remaining()}"
        }
        return FloatArray(buffer.remaining()) { buffer.get() }
    }

    private fun longTensor(values: LongArray, shape: LongArray): OnnxTensor =
        OnnxTensor.createTensor(environment, LongBuffer.wrap(values), shape)

    /**
     * One full-prefix pass. It returns next-token logits plus persistent
     * text-context tensors and the 18 self-attention KV buffers.
     */
    fun prefill(tokens: LongArray, textContext: LongArray): FontGptDecodeState {
        val session = prefillSession ?: error("FONTGPT_CACHE_PREFILL_NOT_AVAILABLE")
        require(tokens.isNotEmpty()) { "FONTGPT_PREFIX_EMPTY" }
        require(tokens.size <= MAX_PREFIX_TOKENS) { "FONTGPT_PREFIX_TOO_LONG: \${tokens.size}" }
        require(textContext.size == TEXT_CONTEXT_LENGTH) {
            "FONTGPT_TEXT_CONTEXT_LENGTH_INVALID: \${textContext.size}"
        }
        require(tokens.all { it in 0 until VOCABULARY_SIZE.toLong() }) {
            "FONTGPT_TOKEN_ID_OUT_OF_RANGE"
        }
        require(textContext.all { it in 0 until 258L }) {
            "FONTGPT_TEXT_TOKEN_ID_OUT_OF_RANGE"
        }

        return synchronized(inferenceLock) {
            val tokenTensor = longTensor(tokens, longArrayOf(1L, tokens.size.toLong()))
            val contextTensor = longTensor(
                textContext,
                longArrayOf(1L, TEXT_CONTEXT_LENGTH.toLong()),
            )
            var result: OrtSession.Result? = null
            try {
                result = session.run(
                    mapOf(
                        "tokens" to tokenTensor,
                        "text_context" to contextTensor,
                    ),
                )
                FontGptDecodeState(
                    persistentResult = result,
                    currentResult = result,
                    position = tokens.size.toLong(),
                    logits = readLogits(result),
                    penOutputName = "pen_xy",
                    startOutputName = "start_xy",
                )
            } catch (failure: Throwable) {
                result?.close()
                throw failure
            } finally {
                contextTensor.close()
                tokenTensor.close()
            }
        }
    }

    /**
     * Consume exactly one generated token and extend each KV cache by one
     * position. The immutable text/cross-attention tensors remain from prefill.
     */
    fun decode(state: FontGptDecodeState, token: Long): FontGptDecodeState {
        val session = decodeSession ?: error("FONTGPT_CACHE_DECODE_NOT_AVAILABLE")
        require(token in 0 until VOCABULARY_SIZE.toLong()) {
            "FONTGPT_TOKEN_ID_OUT_OF_RANGE: $token"
        }
        require(state.position in 1 until MAX_PREFIX_TOKENS.toLong()) {
            "FONTGPT_CACHE_POSITION_INVALID: \${state.position}"
        }

        return synchronized(inferenceLock) {
            val tokenTensor = longTensor(longArrayOf(token), longArrayOf(1L, 1L))
            val positionTensor = longTensor(longArrayOf(state.position), longArrayOf(1L))
            val maskLength = state.position.toInt() + 1
            val maskBuffer = ByteBuffer.allocateDirect(maskLength).order(ByteOrder.nativeOrder())
            repeat(maskLength) { maskBuffer.put(1) }
            maskBuffer.flip()
            val maskTensor = OnnxTensor.createTensor(
                environment,
                maskBuffer,
                longArrayOf(1L, 1L, 1L, maskLength.toLong()),
                OnnxJavaType.BOOL,
            )

            var nextResult: OrtSession.Result? = null
            try {
                val inputs = linkedMapOf<String, OnnxTensorLike>(
                    "token" to tokenTensor,
                    "position" to positionTensor,
                    "pen_xy" to outputTensor(state.currentResult, state.penOutputName),
                    "start_xy" to outputTensor(state.currentResult, state.startOutputName),
                    "target_label" to outputTensor(state.persistentResult, "target_label"),
                    "context_mask" to outputTensor(state.persistentResult, "context_mask"),
                    "cross_key" to outputTensor(state.persistentResult, "cross_key"),
                    "cross_value" to outputTensor(state.persistentResult, "cross_value"),
                    "self_mask" to maskTensor,
                )
                repeat(CACHE_LAYER_COUNT) { index ->
                    inputs["past_cache_$index"] = outputTensor(state.currentResult, "cache_$index")
                }

                nextResult = session.run(inputs)
                state.replaceCurrent(
                    next = nextResult,
                    nextPosition = state.position + 1L,
                    nextLogits = readLogits(nextResult),
                )
                nextResult = null // ownership transferred to the cache state
                state
            } catch (failure: Throwable) {
                nextResult?.close()
                throw failure
            } finally {
                maskTensor.close()
                positionTensor.close()
                tokenTensor.close()
            }
        }
    }

    /**
     * Legacy full-context fallback for previously imported packages. New
     * cache-aware packages never call this in their autoregressive loop.
     */
    fun nextTokenLogits(tokens: LongArray, textContext: LongArray): FloatArray {
        val session = fullSession ?: error("FONTGPT_FULL_PREFIX_GRAPH_NOT_AVAILABLE")
        require(tokens.isNotEmpty()) { "FONTGPT_PREFIX_EMPTY" }
        require(tokens.size <= MAX_PREFIX_TOKENS) {
            "FONTGPT_PREFIX_TOO_LONG: \${tokens.size}"
        }
        require(textContext.size == TEXT_CONTEXT_LENGTH) {
            "FONTGPT_TEXT_CONTEXT_LENGTH_INVALID: \${textContext.size}"
        }
        require(tokens.all { it in 0 until VOCABULARY_SIZE.toLong() }) {
            "FONTGPT_TOKEN_ID_OUT_OF_RANGE"
        }
        require(textContext.all { it in 0 until 258L }) {
            "FONTGPT_TEXT_TOKEN_ID_OUT_OF_RANGE"
        }

        return synchronized(inferenceLock) {
            val tokenTensor = longTensor(tokens, longArrayOf(1L, tokens.size.toLong()))
            val contextTensor = longTensor(
                textContext,
                longArrayOf(1L, TEXT_CONTEXT_LENGTH.toLong()),
            )
            var result: OrtSession.Result? = null
            try {
                result = session.run(
                    mapOf(
                        "tokens" to tokenTensor,
                        "text_context" to contextTensor,
                    ),
                )
                readLogits(result)
            } finally {
                result?.close()
                contextTensor.close()
                tokenTensor.close()
            }
        }
    }

    override fun close() {
        decodeSession?.close()
        prefillSession?.close()
        fullSession?.close()
    }
}
