// Copyright (c) 2026 PaddlePaddle Authors. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.paddle.ocr.engine

import android.content.Context
import android.graphics.Bitmap
import com.paddle.ocr.EngineConfig
import com.paddle.ocr.PaddleOCRConfig
import com.paddle.ocr.model.ModelConfig
import com.paddle.ocr.model.OCRError
import com.paddle.ocr.model.OCRResult
import com.paddle.ocr.model.OCRCharacter
import com.paddle.ocr.postprocess.CTCDecoder
import com.paddle.ocr.postprocess.BoxSorter
import com.paddle.ocr.postprocess.QuadTextCrop
import com.paddle.ocr.util.BitmapUtils

class OCREngine(
    context: Context,
    private val config: PaddleOCRConfig,
    engineConfig: EngineConfig,
    detModelAsset: String = "models/det/inference.onnx",
    recModelAsset: String = "models/rec/inference.onnx",
    recConfigAsset: String = "models/rec/inference.yml",
) {
    private val ortManager = ORTSessionManager(context, engineConfig)
    private val detectionEngine: DetectionEngine
    private val recognitionEngine: RecognitionEngine
    val coldLoadTimeMs: Long get() = ortManager.coldLoadTimeMs

    init {
        val configured = try {
            ortManager.loadModels(detModelAsset, recModelAsset)
            val recModelConfig = ModelConfig.parse(context, recConfigAsset)
            recModelConfig
        } catch (t: Throwable) {
            ortManager.release()
            throw t
        }
        detectionEngine = DetectionEngine(ortManager, config)
        recognitionEngine = RecognitionEngine(ortManager, configured.characterList)
    }

    fun run(bitmap: Bitmap): OCREngineResult {
        val srcMat = BitmapUtils.bitmapToBGRMat(bitmap)
        return runWithOwnedMat(srcMat)
    }

    fun run(imageBytes: ByteArray): OCREngineResult {
        val srcMat = BitmapUtils.imdecodeBGR(imageBytes)
        if (srcMat.empty()) {
            srcMat.release()
            throw OCRError.InvalidImage()
        }
        return runWithOwnedMat(srcMat)
    }

    private fun runWithOwnedMat(srcMat: org.opencv.core.Mat): OCREngineResult {
        return try {
            run(srcMat)
        } finally {
            srcMat.release()
        }
    }

    private fun run(srcMat: org.opencv.core.Mat): OCREngineResult {
        val totalStart = System.currentTimeMillis()
        val detResult = detectionEngine.detect(srcMat)
        val boxes = detResult.boxes

        if (boxes.isEmpty()) {
            val elapsed = System.currentTimeMillis() - totalStart
            return OCREngineResult(
                results = emptyList(),
                detectionTimeMs = detResult.timeMs,
                recognitionTimeMs = 0,
                totalTimeMs = elapsed,
                lineCount = 0,
                detPreprocessMs = detResult.preprocessMs,
                detInferenceMs = detResult.inferenceMs,
                detPostprocessMs = detResult.postprocessMs,
                detInputShape = detResult.inputShape,
                coldLoadTimeMs = ortManager.coldLoadTimeMs,
            )
        }

        // 2. Sort boxes
        val sortedBoxes = BoxSorter.sortInReadingOrder(boxes)

        // 3. Crop and recognize text regions
        var totalRecPreMs = 0L
        var totalRecInfMs = 0L
        var totalRecPostMs = 0L
        var totalRecMs = 0L
        val allResults = mutableListOf<OCRResult>()
        val recInputShapes = mutableListOf<List<Int>>()
        val perLineRecMs = mutableListOf<Long>()
        val batchSize = config.recBatchSize.coerceAtLeast(1)

        var i = 0
        while (i < sortedBoxes.size) {
            val batchCrops = mutableListOf<org.opencv.core.Mat>()
            val batchBoxIndices = mutableListOf<Int>()
            var next = i
            while (next < sortedBoxes.size && batchCrops.size < batchSize) {
                val crop = QuadTextCrop.crop(srcMat, sortedBoxes[next])
                if (crop.rows() > 0 && crop.cols() > 0) {
                    batchCrops.add(crop)
                    batchBoxIndices.add(next)
                } else {
                    crop.release()
                }
                next++
            }

            try {
                if (batchCrops.isNotEmpty()) {
                    val batchResult = recognitionEngine.recognize(batchCrops)
                    totalRecPreMs += batchResult.preprocessMs
                    totalRecInfMs += batchResult.inferenceMs
                    totalRecPostMs += batchResult.postprocessMs
                    totalRecMs += batchResult.timeMs
                    recInputShapes.add(batchResult.inputShape)
                    if (batchSize == 1) {
                        perLineRecMs.add(batchResult.timeMs)
                    }

                    for (j in batchResult.texts.indices) {
                        val boxIdx = batchBoxIndices[j]
                        val (text, confidence) = batchResult.texts[j]
                        if (confidence >= config.recScoreThresh) {
                            allResults.add(
                                val characterResults = buildCharacterResults(
                                    box = sortedBoxes[boxIdx],
                                    spans = batchResult.characterSpans.getOrNull(j).orEmpty(),
                                    timeSteps = batchResult.characterTimeSteps,
                                )
                                OCRResult(
                                    box = sortedBoxes[boxIdx],
                                    text = text,
                                    confidence = confidence,
                                    characterResults = characterResults,
                                )
                            )
                        }
                    }
                }
            } finally {
                batchCrops.forEach { it.release() }
            }
            i = next
        }

        val totalElapsed = System.currentTimeMillis() - totalStart
        val pipelineOverhead = totalElapsed - detResult.timeMs - totalRecMs

        return OCREngineResult(
            results = allResults,
            detectionTimeMs = detResult.timeMs,
            recognitionTimeMs = totalRecMs,
            totalTimeMs = totalElapsed,
            lineCount = allResults.size,
            detPreprocessMs = detResult.preprocessMs,
            detInferenceMs = detResult.inferenceMs,
            detPostprocessMs = detResult.postprocessMs,
            recPreprocessMs = totalRecPreMs,
            recInferenceMs = totalRecInfMs,
            recPostprocessMs = totalRecPostMs,
            pipelineOverheadMs = pipelineOverhead,
            coldLoadTimeMs = ortManager.coldLoadTimeMs,
            detInputShape = detResult.inputShape,
            recInputShapes = recInputShapes,
            perLineRecMs = perLineRecMs,
        )
    }


    private fun buildCharacterResults(
        box: com.paddle.ocr.model.OCRBox,
        spans: List<CTCDecoder.CharacterSpan>,
        timeSteps: Int,
    ): List<OCRCharacter> {
        if (spans.isEmpty() || timeSteps <= 0) return emptyList()

        data class Piece(
            val text: String,
            val centerStep: Float,
            val confidence: Float,
        )

        val pieces = spans.flatMap { span ->
            val graphemes = splitGraphemes(span.text)
            graphemes.mapIndexed { index, text ->
                val fraction = (index + 0.5f) / graphemes.size.coerceAtLeast(1)
                Piece(
                    text = text,
                    centerStep = span.startStep +
                        (span.endStepExclusive - span.startStep) * fraction,
                    confidence = span.confidence,
                )
            }
        }
        if (pieces.isEmpty()) return emptyList()

        val points = box.points
        val width = kotlin.math.hypot(
            points[1].x - points[0].x,
            points[1].y - points[0].y,
        )
        val height = kotlin.math.hypot(
            points[3].x - points[0].x,
            points[3].y - points[0].y,
        )
        val isVertical = height > width * 1.5f

        val centers = pieces.map { (it.centerStep / timeSteps).coerceIn(0f, 1f) }
        val sortedCenters = centers.sorted()
        val boundaries = FloatArray(pieces.size + 1)
        boundaries[0] = 0f
        boundaries[pieces.size] = 1f
        for (index in 1 until pieces.size) {
            boundaries[index] = (
                (sortedCenters[index - 1] + sortedCenters[index]) / 2f
            ).coerceIn(0f, 1f)
        }

        fun interpolate(
            first: android.graphics.PointF,
            second: android.graphics.PointF,
            fraction: Float,
        ) = android.graphics.PointF(
            first.x + (second.x - first.x) * fraction,
            first.y + (second.y - first.y) * fraction,
        )

        return pieces.mapIndexed { index, piece ->
            val start = boundaries[index]
            val end = boundaries[index + 1]
                .coerceAtLeast(start + 0.001f)
                .coerceAtMost(1f)
            val characterBox = if (isVertical) {
                val leftStart = interpolate(points[0], points[3], start)
                val rightStart = interpolate(points[1], points[2], start)
                val rightEnd = interpolate(points[1], points[2], end)
                val leftEnd = interpolate(points[0], points[3], end)
                com.paddle.ocr.model.OCRBox(
                    listOf(leftStart, rightStart, rightEnd, leftEnd)
                )
            } else {
                val topStart = interpolate(points[0], points[1], start)
                val topEnd = interpolate(points[0], points[1], end)
                val bottomEnd = interpolate(points[3], points[2], end)
                val bottomStart = interpolate(points[3], points[2], start)
                com.paddle.ocr.model.OCRBox(
                    listOf(topStart, topEnd, bottomEnd, bottomStart)
                )
            }
            OCRCharacter(
                text = piece.text,
                box = characterBox,
                confidence = piece.confidence,
                isVertical = isVertical,
            )
        }
    }

    private fun splitGraphemes(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val iterator = java.text.BreakIterator.getCharacterInstance(java.util.Locale.ROOT)
        iterator.setText(text)
        val result = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != java.text.BreakIterator.DONE) {
            result += text.substring(start, end)
            start = end
            end = iterator.next()
        }
        return result
    }


    fun release() {
        ortManager.release()
    }
}
