/*
 * SPDX-FileCopyrightText: The Photo Editor Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.models

import android.content.Context
import java.io.File

/**
 * Single model location for import and all inference engines.
 * Internal app storage is always writable by the owning application and does not
 * depend on Android/data external-storage directory state.
 */
object ModelStorage {
    fun directory(context: Context): File {
        val directory = File(context.applicationContext.filesDir, "models")
        check(directory.isDirectory || directory.mkdirs()) {
            "无法创建应用内部模型目录：${directory.absolutePath}"
        }
        check(directory.canWrite()) {
            "应用内部模型目录不可写：${directory.absolutePath}"
        }
        return directory
    }
}
