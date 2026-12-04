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
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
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
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saving = remember(file.absolutePath) { mutableStateOf(false) }
    val committed = remember(file.absolutePath) { mutableStateOf(false) }

    val saveLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(FileExportManager.mimeTypeFor(file)),
    ) { destination ->
        destination ?: return@rememberLauncherForActivityResult
        scope.launch {
            saving.value = true
            runCatching { FileExportManager.copyToUri(context, file, destination) }
                .onSuccess {
                    committed.value = true
                    Toast.makeText(context, "Đã lưu ${file.name}", Toast.LENGTH_SHORT).show()
                }
                .onFailure { Toast.makeText(context, "Không thể lưu: ${it.message}", Toast.LENGTH_LONG).show() }
            saving.value = false
        }
    }

    fun saveResult() {
        if (FileExportManager.hasDefaultSaveLocation(context)) {
            scope.launch {
                saving.value = true
                runCatching { FileExportManager.saveToDefaultLocation(context, file) }
                    .onSuccess {
                        committed.value = true
                        Toast.makeText(
                            context,
                            "Đã lưu ${file.name} vào thư mục mặc định",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure {
                        Toast.makeText(context, "Không thể lưu: ${it.message}", Toast.LENGTH_LONG).show()
                    }
                saving.value = false
            }
        } else {
            saveLauncher.launch(file.name)
        }
    }

    val valid = file.isFile && file.length() > 0L
    val isMedia = valid && RecentMediaBuffer.isSupportedMediaFile(file)
    LaunchedEffect(file.absolutePath, valid) {
        if (isMedia) {
            RecentMediaBuffer.saveFromFile(context, file)
        }
    }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(
            onClick = ::saveResult,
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
 * "Lưu" is a cheap commit operation: no second copy is performed. Until committed, the result is
 * deleted when its result UI is abandoned, with a persisted startup cleanup as backup.
 */
@Composable
fun PendingUriResultActions(
    uri: Uri,
    displayName: String,
    mimeType: String,
    modifier: Modifier = Modifier,
    saveLabel: String = "Lưu",
    shareLabel: String = "Chia sẻ",
    onCommitted: () -> Unit = {},
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val initiallyPending = remember(uri) { PendingExportStore.isPending(context, uri) }
    val committed = remember(uri) { mutableStateOf(!initiallyPending) }
    val valid = remember(uri) { FileExportManager.contentLength(context, uri) > 0L }

    DisposableEffect(uri) {
        onDispose {
            if (!committed.value && activity?.isChangingConfigurations != true) {
                FileExportManager.discardPendingDefaultOutput(context, uri)
            }
        }
    }

    val isMedia = valid && RecentMediaBuffer.isSupportedMediaMime(mimeType)
    LaunchedEffect(uri, valid) {
        if (isMedia) {
            RecentMediaBuffer.saveFromUri(context, uri, displayName, mimeType)
        }
    }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Button(
            onClick = {
                runCatching { FileExportManager.commitPendingDefaultOutput(context, uri) }
                    .onSuccess {
                        committed.value = true
                        onCommitted()
                        Toast.makeText(
                            context,
                            "Đã giữ lại $displayName trong thư mục mặc định",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    .onFailure {
                        Toast.makeText(context, "Không thể xác nhận lưu: ${it.message}", Toast.LENGTH_LONG).show()
                    }
            },
            modifier = Modifier.weight(1f),
            enabled = valid && !committed.value,
        ) {
            Icon(Icons.Default.Save, contentDescription = null)
            Text(if (committed.value) "Đã lưu" else saveLabel)
        }
        OutlinedButton(
            onClick = {
                runCatching { FileExportManager.shareUri(context, uri, mimeType) }
                    .onFailure { Toast.makeText(context, "Không thể chia sẻ: ${it.message}", Toast.LENGTH_LONG).show() }
            },
            modifier = Modifier.weight(1f),
            enabled = valid,
        ) {
            Icon(Icons.Default.Share, contentDescription = null)
            Text(shareLabel)
        }
    }
    if (isMedia) {
        ContinueWithOtherToolButton(
            isVideo = mimeType.startsWith("video/", ignoreCase = true),
            enabled = valid,
            ensureEntry = { RecentMediaBuffer.saveFromUri(context, uri, displayName, mimeType) },
        )
    }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
