/*
 * SPDX-FileCopyrightText: The Photo Editor Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor

import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.shell.photoeditor.models.ModelPackageImporter
import dev.shell.photoeditor.models.ModelStorage
import dev.shell.photoeditor.ui.theme.CanvasTheme
import kotlinx.coroutines.launch
import java.io.File

class ModelManagerActivity : ComponentActivity() {
    private var preserveProcessOnNextLeave = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CanvasTheme {
                ModelManagerScreen(
                    onBack = { finish() },
                    onBeforeDocumentPicker = { preserveProcessOnNextLeave = true },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        preserveProcessOnNextLeave = false
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (preserveProcessOnNextLeave) return

        // Model Manager is the launcher entry; leaving it for Home/another app
        // must not keep the editor's native and Python runtimes resident.
        finishAndRemoveTask()
        android.os.Process.killProcess(android.os.Process.myPid())
    }

    override fun onDestroy() {
        super.onDestroy()

        // 独立从桌面进入模型管理并退出时结束进程；
        // 从编辑器内部打开时保留编辑器所在进程。
        if (isFinishing && isTaskRoot && !isChangingConfigurations) {
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }
}

@Composable
private fun ModelManagerScreen(
    onBack: () -> Unit,
    onBeforeDocumentPicker: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val modelNames = remember {
        listOf(
            "ocr_det.onnx",
            "ocr_rec.onnx",
            "ocr_rec.yml",
            "lama_fp16w.onnx",
            "garnet_512.onnx",
            "fontgpt_v2.6_fp32.onnx",
            "fontgpt_v2.6_runtime_metadata.json",
        )
    }
    var statuses by remember { mutableStateOf(emptyList<String>()) }
    var isImporting by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var launcherVisible by remember { mutableStateOf(true) }

    fun refreshStatuses() {
        val directory = ModelStorage.directory(context)
        statuses = modelNames.map { name ->
            val file = directory?.let { File(it, name) }
            when {
                file == null -> "$name：存储不可用"
                file.isDirectory -> "$name：当前位置是同名文件夹，等待导入替换"
                file.isFile && file.length() > 0L -> "$name：已安装（${file.length()} bytes）"
                else -> "$name：未安装"
            }
        }
    }

    fun setLauncherVisible(visible: Boolean) {
        val alias = ComponentName(context.packageName, "${context.packageName}.ModelManagerLauncher")
        context.packageManager.setComponentEnabledSetting(
            alias,
            if (visible) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            },
            PackageManager.DONT_KILL_APP,
        )
        launcherVisible = visible
        message = if (visible) {
            "桌面图标已显示。"
        } else {
            "桌面图标已隐藏；仍可从图片编辑界面的“模型管理”入口返回本页。"
        }
    }

    LaunchedEffect(Unit) {
        refreshStatuses()
        val alias = ComponentName(context.packageName, "${context.packageName}.ModelManagerLauncher")
        launcherVisible = context.packageManager.getComponentEnabledSetting(alias) !=
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }

    val documentPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) {
            scope.launch {
                isImporting = true
                message = "正在校验并导入模型，请勿关闭页面。"
                val result = runCatching {
                    ModelPackageImporter.importPackages(context.applicationContext, uris)
                }
                isImporting = false
                refreshStatuses()
                message = result.fold(
                    onSuccess = { imported ->
                        "导入成功：${imported.joinToString("、")}"
                    },
                    onFailure = { failure ->
                        "导入失败：${failure.message ?: failure.javaClass.simpleName}"
                    },
                )
            }
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("模型管理", style = MaterialTheme.typography.headlineMedium)
            Text(
                "选择从 GitHub 下载的模型 ZIP 压缩包。FontGPT v2.6 约 627 MiB，必须与 runtime metadata 一起导入。",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(
                onClick = {
                    onBeforeDocumentPicker()
                    documentPicker.launch(
                        arrayOf(
                            "application/zip",
                            "application/x-zip-compressed",
                            "application/octet-stream",
                            "*/*",
                        ),
                    )
                },
                enabled = !isImporting,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("选择模型 ZIP 导入（可多选）")
            }

            if (isImporting) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator()
                    Text("正在导入模型…")
                }
            }

            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodyMedium)
            }

            Text("模型文件状态", style = MaterialTheme.typography.titleMedium)
            statuses.forEach { status ->
                Text(status, style = MaterialTheme.typography.bodySmall)
            }

            Text(
                "模型目录：${ModelStorage.directory(context).absolutePath}",
                style = MaterialTheme.typography.bodySmall,
            )

            Spacer(Modifier.height(8.dp))
            Text("桌面图标", style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("隐藏桌面图标")
                    Text(
                        "隐藏后仍可从图片编辑界面顶部的“模型管理”重新进入并恢复图标。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Switch(
                    checked = !launcherVisible,
                    onCheckedChange = { hide -> setLauncherVisible(!hide) },
                )
            }

            Button(
                onClick = onBack,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("返回")
            }
        }
    }
}
