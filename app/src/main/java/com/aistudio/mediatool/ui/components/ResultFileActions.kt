package com.aistudio.mediatool.ui.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.PendingExportStore
import com.aistudio.mediatool.core.RecentMediaBuffer
import kotlinx.coroutines.launch
import java.io.File

@Composable
fun ResultFileActions(
    file: File,
    modifier: Modifier = Modifier,
    saveLabel: String = "Lưu",
    shareLabel: String = "Chia sẻ",
    promptFileName: Boolean = true,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saving = remember(file.absolutePath) { mutableStateOf(false) }
    val committed = remember(file.absolutePath) { mutableStateOf(false) }
    var showRenameDialog by remember(file.absolutePath) { mutableStateOf(false) }
    var pendingDisplayName by remember(file.absolutePath) { mutableStateOf(file.name) }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(FileExportManager.mimeTypeFor(file)),
    ) { destination ->
        destination ?: return@rememberLauncherForActivityResult
        scope.launch {
            saving.value = true
            runCatching { FileExportManager.copyToUri(context, file, destination) }
                .onSuccess {
                    committed.value = true
                    Toast.makeText(context, "Đã lưu $pendingDisplayName", Toast.LENGTH_SHORT).show()
                }
                .onFailure { Toast.makeText(context, "Không thể lưu: ${it.message}", Toast.LENGTH_LONG).show() }
            saving.value = false
        }
    }

    fun performSave(targetFileName: String) {
        val finalName = FileExportManager.buildSaveFileName(targetFileName, file.extension)
        pendingDisplayName = finalName
        if (FileExportManager.hasDefaultSaveLocation(context)) {
            scope.launch {
                saving.value = true
                runCatching { FileExportManager.saveToDefaultLocation(context, file, customFileName = finalName) }
                    .onSuccess {
                        committed.value = true
                        Toast.makeText(
                            context,
                            "Đã lưu $finalName vào thư mục mặc định",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure {
                        Toast.makeText(context, "Không thể lưu: ${it.message}", Toast.LENGTH_LONG).show()
                    }
                saving.value = false
            }
        } else {
            saveLauncher.launch(finalName)
        }
    }

    fun onSaveClick() {
        if (promptFileName) {
            showRenameDialog = true
        } else {
            performSave(file.name)
        }
    }

    val valid = file.isFile && file.length() > 0L
    val isMedia = valid && RecentMediaBuffer.isSupportedMediaFile(file)
    LaunchedEffect(file.absolutePath, valid) {
        if (isMedia) {
            RecentMediaBuffer.saveFromFile(context, file)
        }
    }

    if (showRenameDialog) {
        SaveFileNameDialog(
            initialBaseName = file.nameWithoutExtension,
            extension = file.extension,
            onDismiss = { showRenameDialog = false },
            onConfirm = { chosenBaseName ->
                showRenameDialog = false
                performSave(chosenBaseName)
            },
        )
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = ::onSaveClick,
                modifier = Modifier.weight(1f),
                enabled = valid && !saving.value && !committed.value,
            ) {
                Icon(Icons.Default.Save, contentDescription = null)
                Text(
                    when {
                        committed.value -> "Đã lưu"
                        saving.value -> "Đang lưu…"
                        else -> saveLabel
                    },
                )
            }
            OutlinedButton(
                onClick = {
                    runCatching { FileExportManager.shareFile(context, file) }
                        .onFailure { Toast.makeText(context, "Không thể chia sẻ: ${it.message}", Toast.LENGTH_LONG).show() }
                },
                modifier = Modifier.weight(1f),
                enabled = valid && !saving.value,
            ) {
                Icon(Icons.Default.Share, contentDescription = null)
                Text(shareLabel)
            }
        }
        if (isMedia) {
            ContinueWithOtherToolButton(
                isVideo = FileExportManager.mimeTypeFor(file).startsWith("video/", ignoreCase = true),
                enabled = valid && !saving.value,
                ensureEntry = { RecentMediaBuffer.saveFromFile(context, file) },
            )
        }
    }
}

/**
 * Actions for a result that has already been written directly into the configured SAF folder.
 * "Lưu" commits (and optionally renames) the pending file without making a second copy.
 */
@Composable
fun PendingUriResultActions(
    uri: Uri,
    displayName: String,
    mimeType: String,
    modifier: Modifier = Modifier,
    saveLabel: String = "Lưu",
    shareLabel: String = "Chia sẻ",
    promptFileName: Boolean = true,
    onCommitted: () -> Unit = {},
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val activity = remember(context) { context.findActivity() }
    val initiallyPending = remember(uri) { PendingExportStore.isPending(context, uri) }
    val committed = remember(uri) { mutableStateOf(!initiallyPending) }
    val saving = remember(uri) { mutableStateOf(false) }
    var activeUri by remember(uri) { mutableStateOf(uri) }
    var showRenameDialog by remember(uri) { mutableStateOf(false) }
    val valid = remember(uri) { FileExportManager.contentLength(context, uri) > 0L }

    DisposableEffect(uri) {
        onDispose {
            if (!committed.value && activity?.isChangingConfigurations != true) {
                FileExportManager.discardPendingDefaultOutput(context, activeUri)
            }
        }
    }

    val isMedia = valid && RecentMediaBuffer.isSupportedMediaMime(mimeType)
    LaunchedEffect(uri, valid) {
        if (isMedia) {
            RecentMediaBuffer.saveFromUri(context, uri, displayName, mimeType)
        }
    }

    val ext = displayName.substringAfterLast('.', "").takeIf { it != displayName }.orEmpty()
    val baseName = if (ext.isNotEmpty()) displayName.dropLast(ext.length + 1) else displayName

    fun commitWithName(chosenBaseName: String) {
        val finalName = FileExportManager.buildSaveFileName(chosenBaseName, ext)
        scope.launch {
            saving.value = true
            runCatching {
                FileExportManager.renameAndCommitPendingDefaultOutput(context, activeUri, finalName)
            }.onSuccess { finalUri ->
                activeUri = finalUri
                committed.value = true
                onCommitted()
                Toast.makeText(
                    context,
                    "Đã lưu $finalName trong thư mục mặc định",
                    Toast.LENGTH_SHORT,
                ).show()
            }.onFailure {
                Toast.makeText(context, "Không thể xác nhận lưu: ${it.message}", Toast.LENGTH_LONG).show()
            }
            saving.value = false
        }
    }

    if (showRenameDialog) {
        SaveFileNameDialog(
            initialBaseName = baseName,
            extension = ext,
            onDismiss = { showRenameDialog = false },
            onConfirm = { chosenBaseName ->
                showRenameDialog = false
                commitWithName(chosenBaseName)
            },
        )
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(
                onClick = {
                    if (promptFileName) {
                        showRenameDialog = true
                    } else {
                        commitWithName(baseName)
                    }
                },
                modifier = Modifier.weight(1f),
                enabled = valid && !saving.value && !committed.value,
            ) {
                Icon(Icons.Default.Save, contentDescription = null)
                Text(
                    when {
                        committed.value -> "Đã lưu"
                        saving.value -> "Đang lưu…"
                        else -> saveLabel
                    },
                )
            }
            OutlinedButton(
                onClick = {
                    runCatching { FileExportManager.shareUri(context, activeUri, mimeType) }
                        .onFailure { Toast.makeText(context, "Không thể chia sẻ: ${it.message}", Toast.LENGTH_LONG).show() }
                },
                modifier = Modifier.weight(1f),
                enabled = valid && !saving.value,
            ) {
                Icon(Icons.Default.Share, contentDescription = null)
                Text(shareLabel)
            }
        }
        if (isMedia) {
            ContinueWithOtherToolButton(
                isVideo = mimeType.startsWith("video/", ignoreCase = true),
                enabled = valid && !saving.value,
                ensureEntry = { RecentMediaBuffer.saveFromUri(context, activeUri, displayName, mimeType) },
            )
        }
    }
}

@Composable
private fun SaveFileNameDialog(
    initialBaseName: String,
    extension: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var nameInput by remember(initialBaseName) { mutableStateOf("") }
    val cleanExt = extension.trim().trimStart('.')
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Đặt tên tệp lưu") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("Tên tệp lưu (để trống dùng tên mặc định)") },
                    placeholder = { Text(initialBaseName) },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Tên tệp lưu, để trống sẽ tự dùng tên mặc định" },
                )
                if (cleanExt.isNotEmpty()) {
                    Text(
                        text = "Định dạng giữ nguyên: .$cleanExt",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(nameInput.trim().ifBlank { initialBaseName }) },
            ) {
                Text("Lưu")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Hủy")
            }
        },
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
