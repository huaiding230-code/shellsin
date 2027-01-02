/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.util.Consumer
import dev.shell.photoeditor.models.EditStatus
import dev.shell.photoeditor.models.ImageFormat
import dev.shell.photoeditor.models.ModelStorage
import dev.shell.photoeditor.ui.CanvasApp
import dev.shell.photoeditor.ui.theme.CanvasTheme
import dev.shell.photoeditor.viewmodels.EditViewModel
import dev.shell.photoeditor.viewmodels.ResultOpsViewModel

class MainActivity : ComponentActivity() {
    // System pickers, the share sheet, and the in-app model manager temporarily
    // leave this Activity in the background; keep the process for those flows.
    private var preserveProcessOnNextLeave = false

    // View models
    private val editViewModel: EditViewModel by viewModels()
    private val resultOpsViewModel: ResultOpsViewModel by viewModels()

    private val onNewIntentListener = Consumer<Intent> { intent ->
        val uri = intent.takeIf { it.action == Intent.ACTION_EDIT }?.data ?: run {
            finish()
            return@Consumer
        }

        if (ImageFormat.fromMimeTypeOrNull(contentResolver.getType(uri)) == null) {
            finish()
            return@Consumer
        }

        val isWritable = (intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0

        editViewModel.setUri(uri, isWritable)
        resultOpsViewModel.setUri(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ModelStorage.directory(this)

        onNewIntentListener.accept(intent)
        addOnNewIntentListener(onNewIntentListener)

        enableEdgeToEdge()
        setContent {
            val saveStatus by resultOpsViewModel.saveStatus.collectAsState()
            val image by resultOpsViewModel.image.collectAsState()
            val finalBitmap by editViewModel.finalResultBitmap.collectAsState()

            LaunchedEffect(saveStatus) {
                when (val status = saveStatus) {
                    is EditStatus.Saved -> {
                        setResult(RESULT_OK)
                        finish()
                    }

                    is EditStatus.Shared -> {
                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                            type = status.mimeType
                            putExtra(Intent.EXTRA_STREAM, status.uri)
                            clipData = ClipData.newUri(
                                contentResolver,
                                getString(R.string.app_name),
                                status.uri,
                            )
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        preserveProcessOnNextLeave = true
                        startActivity(Intent.createChooser(shareIntent, getString(R.string.share)))
                    }

                    else -> {}
                }
            }

            val onDocumentCreated: (Uri?, ImageFormat) -> Unit = { uri, format ->
                uri?.let { uri ->
                    editViewModel.finalResultBitmap.value?.let {
                        resultOpsViewModel.saveImageToUri(it, uri, format)
                    }
                }
            }
            val createJpegDocumentLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.CreateDocument(ImageFormat.JPEG.mimeType),
            ) { uri -> onDocumentCreated(uri, ImageFormat.JPEG) }
            val createPngDocumentLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.CreateDocument(ImageFormat.PNG.mimeType),
            ) { uri -> onDocumentCreated(uri, ImageFormat.PNG) }
            val createWebpDocumentLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.CreateDocument(ImageFormat.WEBP.mimeType),
            ) { uri -> onDocumentCreated(uri, ImageFormat.WEBP) }

            CanvasTheme {
                CanvasApp(
                    editViewModel = editViewModel,
                    onClose = {
                        setResult(RESULT_CANCELED, null)
                        finish()
                    },
                    onSave = {
                        finalBitmap?.let {
                            resultOpsViewModel.saveImage(it)
                        }
                    },
                    onSaveAs = {
                        image?.format?.let {
                            val fileName = resultOpsViewModel.suggestedFilename(it)
                            preserveProcessOnNextLeave = true
                            when (it) {
                                ImageFormat.JPEG -> createJpegDocumentLauncher.launch(fileName)
                                ImageFormat.PNG -> createPngDocumentLauncher.launch(fileName)
                                ImageFormat.WEBP -> createWebpDocumentLauncher.launch(fileName)
                            }
                        }
                    },
                    onShare = {
                        finalBitmap?.let {
                            resultOpsViewModel.shareImage(it)
                        }
                    },
                    onOpenModelManager = {
                        preserveProcessOnNextLeave = true
                        startActivity(Intent(this@MainActivity, ModelManagerActivity::class.java))
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // A result from the picker/share sheet or returning from Model Manager
        // means the editor is foreground again; the next user leave is real.
        preserveProcessOnNextLeave = false
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (preserveProcessOnNextLeave) return

        // Home / Recents / switching to another app must not leave the editor,
        // Python interpreter, OpenCV, or bitmap caches resident in the background.
        setResult(RESULT_CANCELED, null)
        finishAndRemoveTask()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun onDestroy() {
        removeOnNewIntentListener(onNewIntentListener)
        super.onDestroy()

        // Also release the process when the editing Activity is explicitly closed.
        if (isFinishing && !isChangingConfigurations) {
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}
