/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui.navigation

import dev.shell.photoeditor.models.EditMode

/**
 * App screen.
 */
sealed interface Screen {
    /**
     * Home screen.
     */
    data object Home : Screen

    /**
     * Edit screen.
     */
    data class Edit(val editMode: EditMode) : Screen
}
