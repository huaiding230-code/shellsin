/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui.navigation

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntRect
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import dev.shell.photoeditor.R
import dev.shell.photoeditor.ext.brightnessColorFilter
import dev.shell.photoeditor.ext.contrastColorFilter
import dev.shell.photoeditor.ext.saturationColorFilter
import dev.shell.photoeditor.ext.tintColorFilter
import dev.shell.photoeditor.ext.warmthColorFilter
import dev.shell.photoeditor.models.Action
import dev.shell.photoeditor.models.EditMode
import dev.shell.photoeditor.ui.LocalSharedTransitionScope
import dev.shell.photoeditor.ui.screens.HomeScreen
import dev.shell.photoeditor.ui.screens.CropScreen
import dev.shell.photoeditor.ui.screens.ImageAdjustmentScreen
import dev.shell.photoeditor.ui.screens.FiltersScreen
import dev.shell.photoeditor.ui.screens.EraserScreen
import dev.shell.photoeditor.ui.screens.HighlighterScreen
import dev.shell.photoeditor.ui.screens.MarkerScreen
import dev.shell.photoeditor.ui.screens.MosaicScreen
import dev.shell.photoeditor.ui.screens.RotationScreen
import dev.shell.photoeditor.ui.screens.TextScreen
import dev.shell.photoeditor.ui.screens.ReplacementScreen
import dev.shell.photoeditor.ui.ReplacementInstruction
import dev.shell.photoeditor.ui.ReplacementSearchResult
import dev.shell.photoeditor.ui.VisualCharacterHint

@Composable
internal fun CanvasNavDisplay(
    navigationBackStack: SnapshotStateList<Screen>,
    bitmapWithOverlayActions: ImageBitmap,
    finalResultBitmap: ImageBitmap,
    cropRect: IntRect,
    onAddAction: (Action) -> Unit,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    currentCategory: EditMode.Category?,
    onCategorySelected: (EditMode.Category?) -> Unit,
    onFindReplacementTargets: suspend (String, String, ImageBitmap) -> ReplacementSearchResult,
    onApplyTextReplacement: (ImageBitmap, ReplacementInstruction, List<VisualCharacterHint>, List<VisualCharacterHint>) -> Unit,
    isReplacementProcessing: Boolean,
    modifier: Modifier = Modifier,
) {
    val entryProvider = entryProvider {
        entry<Screen.Home> {
            HomeScreen(
                imageBitmap = finalResultBitmap,
                cropRect = cropRect,
                canUndo = canUndo,
                canRedo = canRedo,
                onUndo = onUndo,
                onRedo = onRedo,
                currentCategory = currentCategory,
                onCategorySelected = onCategorySelected,
                onEditModeSelected = { editMode ->
                    navigationBackStack.add(Screen.Edit(editMode))
                },
            )
        }

        entry<Screen.Edit> {
            when (it.editMode) {
                EditMode.CROP -> CropScreen(
                    imageBitmap = bitmapWithOverlayActions,
                    initialCropRect = cropRect,
                    onConfirm = { action ->
                        action?.let(onAddAction)
                        navigationBackStack.removeLastOrNull()
                    },
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.ROTATION -> RotationScreen(
                    imageBitmap = bitmapWithOverlayActions,
                    cropRect = cropRect,
                    onConfirm = { actions ->
                        actions.forEach(onAddAction)
                        navigationBackStack.removeLastOrNull()
                    },
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.MARKER -> MarkerScreen(
                    imageBitmap = finalResultBitmap,
                    onAddAction = onAddAction,
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.MOSAIC -> MosaicScreen(
                    imageBitmap = finalResultBitmap,
                    onAddAction = onAddAction,
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.ERASER -> EraserScreen(
                    imageBitmap = finalResultBitmap,
                    onAddAction = onAddAction,
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.HIGHLIGHTER -> HighlighterScreen(
                    imageBitmap = finalResultBitmap,
                    onAddAction = onAddAction,
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.TEXT -> TextScreen(
                    imageBitmap = finalResultBitmap,
                    cropRect = cropRect,
                    onAddAction = onAddAction,
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.REPLACE_TEXT -> ReplacementScreen(
                    imageBitmap = finalResultBitmap,
                    onFindTargets = { sourceText, replacementText ->
                        onFindReplacementTargets(sourceText, replacementText, finalResultBitmap)
                    },
                    onApply = { instruction, selected, references ->
                        onApplyTextReplacement(finalResultBitmap, instruction, selected, references)
                    },
                    isProcessing = isReplacementProcessing,
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.BRIGHTNESS -> ImageAdjustmentScreen(
                    imageBitmap = bitmapWithOverlayActions,
                    cropRect = cropRect,
                    label = R.string.edit_mode_brightness,
                    valueRange = -1f..1f,
                    neutralValue = 0f,
                    colorFilter = ::brightnessColorFilter,
                    toAction = Action.Adjustment::Brightness,
                    onConfirm = { action ->
                        action?.let(onAddAction)
                        navigationBackStack.removeLastOrNull()
                    },
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.CONTRAST -> ImageAdjustmentScreen(
                    imageBitmap = bitmapWithOverlayActions,
                    cropRect = cropRect,
                    label = R.string.edit_mode_contrast,
                    valueRange = 0f..2f,
                    neutralValue = 1f,
                    colorFilter = ::contrastColorFilter,
                    toAction = Action.Adjustment::Contrast,
                    onConfirm = { action ->
                        action?.let(onAddAction)
                        navigationBackStack.removeLastOrNull()
                    },
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.SATURATION -> ImageAdjustmentScreen(
                    imageBitmap = bitmapWithOverlayActions,
                    cropRect = cropRect,
                    label = R.string.edit_mode_saturation,
                    valueRange = 0f..2f,
                    neutralValue = 1f,
                    colorFilter = ::saturationColorFilter,
                    toAction = Action.Adjustment::Saturation,
                    onConfirm = { action ->
                        action?.let(onAddAction)
                        navigationBackStack.removeLastOrNull()
                    },
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.WARMTH -> ImageAdjustmentScreen(
                    imageBitmap = bitmapWithOverlayActions,
                    cropRect = cropRect,
                    label = R.string.edit_mode_warmth,
                    valueRange = -1f..1f,
                    neutralValue = 0f,
                    colorFilter = ::warmthColorFilter,
                    toAction = Action.Adjustment::Warmth,
                    onConfirm = { action ->
                        action?.let(onAddAction)
                        navigationBackStack.removeLastOrNull()
                    },
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.TINT -> ImageAdjustmentScreen(
                    imageBitmap = bitmapWithOverlayActions,
                    cropRect = cropRect,
                    label = R.string.edit_mode_tint,
                    valueRange = -1f..1f,
                    neutralValue = 0f,
                    colorFilter = ::tintColorFilter,
                    toAction = Action.Adjustment::Tint,
                    onConfirm = { action ->
                        action?.let(onAddAction)
                        navigationBackStack.removeLastOrNull()
                    },
                    onCancel = navigationBackStack::removeLastOrNull,
                )

                EditMode.FILTERS -> FiltersScreen(
                    imageBitmap = bitmapWithOverlayActions,
                    cropRect = cropRect,
                    onConfirm = { action ->
                        action?.let(onAddAction)
                        navigationBackStack.removeLastOrNull()
                    },
                    onCancel = navigationBackStack::removeLastOrNull,
                )
            }
        }
    }

    NavDisplay(
        backStack = navigationBackStack,
        modifier = modifier,
        sharedTransitionScope = LocalSharedTransitionScope.current,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        popTransitionSpec = { fadeIn() togetherWith fadeOut() },
        predictivePopTransitionSpec = { fadeIn() togetherWith fadeOut() },
        entryProvider = entryProvider,
    )
}
