/*
 * SPDX-License-Identifier: Apache-2.0
 *
 * FontGPT v2.6 ONNX next-token runtime.
 * The model is imported separately; the 658 MB weights are never packaged in the APK.
 */
package dev.shell.photoeditor.models

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.LongBuffer

/**
 * Opens the verified FontGPT v2.6 FP32 ONNX graph through the app's existing
 * ONNX Runtime dependency.
 *
 * This is the model execution boundary only: callers provide pen-walk token
 * prefixes and the encoded text context, then receive next-token logits.
 * Raster-glyph vectorization, greedy decoding, pen-walk reconstruction and
 * local image compositing remain separate pipeline stages.
 */
internal class FontGptOnnxRuntime private constructor(
    private val environment: OrtEnvironment,
    private val session: OrtSession,
) : AutoCloseable {

    companion object {
        const val MODEL_FILE_NAME = "fontgpt_v2.6_fp32.onnx"
        const val QUANTIZED_MODEL_FILE_NAME = "fontgpt_v2.6_int8.onnx"
        const val TEXT_CONTEXT_LENGTH = 65
        const val VOCABULARY_SIZE = 1710

        private const val FP32_MODEL_MIN_BYTES = 650_000_000L
        private const val INT8_MODEL_MIN_BYTES = 250_000_000L
        private const val MODEL_MAX_BYTES = 700_000_000L
        private const val MAX_PREFIX_TOKENS = 2560

        suspend fun create(context: Context): FontGptOnnxRuntime =
            withContext(Dispatchers.IO) {
                val modelDirectory = ModelStorage.directory(context.applicationContext)
                // Prefer the dynamically quantized mobile package when present.
                // Keep FP32 as a compatibility path for already-imported packages.
                val int8Model = File(modelDirectory, QUANTIZED_MODEL_FILE_NAME)
                val fp32Model = File(modelDirectory, MODEL_FILE_NAME)
                val modelFile = int8Model.takeIf { it.isFile } ?: fp32Model
                require(modelFile.isFile) {
                    "FONTGPT_MODEL_MISSING: expected ${QUANTIZED_MODEL_FILE_NAME} or ${MODEL_FILE_NAME} in ${modelDirectory.absolutePath}"
                }
                val minimumBytes = if (modelFile.name == QUANTIZED_MODEL_FILE_NAME) {
                    INT8_MODEL_MIN_BYTES
                } else {
                    FP32_MODEL_MIN_BYTES
                }
                require(modelFile.length() in minimumBytes..MODEL_MAX_BYTES) {
                    "FONTGPT_MODEL_SIZE_INVALID: file=${modelFile.name}; bytes=${modelFile.length()}; minimum=${minimumBytes}"
                }
                // ZIP import already verifies the entry size and CRC32. Do not pin
                // this separately generated model artifact to one build's SHA-256.

                val environment = OrtEnvironment.getEnvironment()
                val options = OrtSession.SessionOptions().apply {
                    // The graph has 18 transformer layers and 164M parameters.
                    // ALL_OPT performs an expensive full-graph optimization on
                    // every cold start on mobile; the exporter already folds
                    // constants and INT8 weights are quantized offline.
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                    setIntraOpNumThreads(4)
                    setInterOpNumThreads(1)
                }
                val session = try {
                    environment.createSession(modelFile.absolutePath, options)
                } finally {
                    options.close()
                }

                try {
                    val requiredInputs = setOf("tokens", "text_context")
                    val missingInputs = requiredInputs - session.inputNames
                    require(missingInputs.isEmpty()) {
                        "FONTGPT_ONNX_INPUTS_MISSING: ${missingInputs.joinToString()}"
                    }
                    require("next_token_logits" in session.outputNames) {
                        "FONTGPT_ONNX_OUTPUT_MISSING: next_token_logits"
                    }
                    FontGptOnnxRuntime(environment, session)
                } catch (failure: Throwable) {
                    session.close()
                    throw failure
                }
            }


    }

    private val inferenceLock = Any()

    /**
     * Evaluate the next-token distribution for a complete prefix.
     *
     * tokens: one-dimensional pen-walk token prefix; vocabulary size is 1,710.
     * textContext: 65 ByteTokenizer IDs prepared with FontGPT's own tokenizer.
     * Returns 1,710 FP32 logits. The host decoder chooses a token and appends it
     * before asking for the next step.
     */
    fun nextTokenLogits(
        tokens: LongArray,
        textContext: LongArray,
    ): FloatArray {
        require(tokens.isNotEmpty()) { "FONTGPT_PREFIX_EMPTY" }
        require(tokens.size <= MAX_PREFIX_TOKENS) {
            "FONTGPT_PREFIX_TOO_LONG: ${tokens.size}"
        }
        require(textContext.size == TEXT_CONTEXT_LENGTH) {
            "FONTGPT_TEXT_CONTEXT_LENGTH_INVALID: ${textContext.size}"
        }
        require(tokens.all { it in 0 until VOCABULARY_SIZE.toLong() }) {
            "FONTGPT_TOKEN_ID_OUT_OF_RANGE"
        }
        require(textContext.all { it in 0 until 258L }) {
            "FONTGPT_TEXT_TOKEN_ID_OUT_OF_RANGE"
        }

        return synchronized(inferenceLock) {
            val tokenTensor = OnnxTensor.createTensor(
                environment,
                LongBuffer.wrap(tokens),
                longArrayOf(1L, tokens.size.toLong()),
            )
            val contextTensor = OnnxTensor.createTensor(
                environment,
                LongBuffer.wrap(textContext),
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
                val logits = result.get("next_token_logits")
                    .orElseThrow { IllegalStateException("FONTGPT_ONNX_LOGITS_MISSING") }
                    as? OnnxTensor
                    ?: error("FONTGPT_ONNX_LOGITS_NOT_TENSOR")
                val buffer = logits.floatBuffer.duplicate()
                buffer.rewind()
                require(buffer.remaining() == VOCABULARY_SIZE) {
                    "FONTGPT_ONNX_LOGITS_SIZE_INVALID: ${buffer.remaining()}"
                }
                FloatArray(buffer.remaining()) { buffer.get() }
            } finally {
                result?.close()
                contextTensor.close()
                tokenTensor.close()
            }
        }
    }

    override fun close() {
        session.close()
    }
}
