/*
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

/**
 * The ten independently verified stages of pixel-based text replacement.
 *
 * Each stage reports its input and produced evidence. A failed stage must not be
 * treated as valid input by a later stage; local-scan fallback is recorded as a
 * separate attempt rather than silently hiding a failed global scan.
 */
internal enum class TextReplacementStage(
    val number: Int,
    val title: String,
) {
    IMAGE_ANALYSIS(1, "图像分析"),
    FOREGROUND_EXTRACTION(2, "前景提取"),
    CONNECTED_COMPONENTS(3, "连通组件"),
    ORIENTATION_AND_LINES(4, "方向与行列识别"),
    CHARACTER_SEGMENTATION(5, "字符格分割"),
    OCR_ASSOCIATION(6, "字素语义关联"),
    GLYPH_ARCHIVE(7, "字形采集与档案"),
    BACKGROUND_REPAIR(8, "局部背景修复"),
    GLYPH_RENDERING(9, "替换字形绘制"),
    PIXEL_AUDIT(10, "最终像素验收"),
}

internal enum class TextReplacementStageState {
    PASS,
    FAIL,
    FALLBACK,
}

internal object TextReplacementStageTrace {
    fun record(
        diagnostics: MutableList<String>,
        stage: TextReplacementStage,
        state: TextReplacementStageState,
        input: String,
        output: String,
        detail: String? = null,
    ) {
        diagnostics += buildString {
            append("[阶段 ")
            append(stage.number)
            append("/10 ")
            append(state.name)
            append("] ")
            append(stage.title)
            append("；输入：")
            append(input)
            append("；输出：")
            append(output)
            if (!detail.isNullOrBlank()) {
                append("；证据：")
                append(detail)
            }
        }
    }
}

internal class TextReplacementStageException(
    message: String,
    val stageDiagnostics: List<String>,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)
