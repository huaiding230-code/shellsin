/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

/** Source-pixel label map produced only after independent pixel segmentation. */
internal data class PythonReferenceBatchScan(
    val thresholdBlockSize: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val labels: IntArray,
    val componentStats: IntArray,
    val componentCenters: FloatArray,
    val componentRows: Int,
    val componentLabelByOcrId: Map<Int, Int>,
    val pixelCharactersByOcrId: Map<Int, OcrCharacterRegion>,
)

internal data class PythonReferencePixelScan(
    val glyphs: List<ScannedImageGlyph>,
    val batchScan: PythonReferenceBatchScan,
    val labelsByGlyphIndex: Map<Int, OcrCharacterRegion>,
    val componentCount: Int,
    val validLabelCount: Int,
    val matchedLabelCount: Int,
    val ambiguousLabelCount: Int,
    val lineCount: Int,
)
