/*
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.shell.photoeditor.ui

internal data class PythonReferenceBatchScan(
    val thresholdBlockSize: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val labels: IntArray,
    val componentStats: IntArray,
    val componentCenters: FloatArray,
    val componentRows: Int,
    val componentLabelByHintId: Map<Int, Int>,
    val pixelCharactersByHintId: Map<Int, ReplacementPixelCharacter>,
)

internal data class PythonReferencePixelScan(
    val glyphs: List<ScannedImageGlyph>,
    val batchScan: PythonReferenceBatchScan,
    val labelsByGlyphIndex: Map<Int, VisualCharacterHint>,
    val componentCount: Int,
    val validLabelCount: Int,
    val matchedLabelCount: Int,
    val ambiguousLabelCount: Int,
    val lineCount: Int,
)
