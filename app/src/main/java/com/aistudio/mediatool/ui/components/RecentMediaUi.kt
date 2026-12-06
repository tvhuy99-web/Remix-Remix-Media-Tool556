package com.aistudio.mediatool.ui.components

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aistudio.mediatool.core.RecentMediaBuffer
import com.aistudio.mediatool.core.RecentMediaEntry
import com.aistudio.mediatool.navigation.Route
import kotlinx.coroutines.launch

val LocalRecentToolNavigator = staticCompositionLocalOf<((String) -> Unit)?> { null }

private data class RecentToolTarget(
    val route: String,
    val label: String,
    val audioOnly: Boolean = false,
)

private val RECENT_TOOL_TARGETS = listOf(
    RecentToolTarget(Route.SpatialSoundstage.path, "Không gian 3D"),
    RecentToolTarget(Route.Trim.path, "Cắt audio / video"),
    RecentToolTarget(Route.VoiceCleanup.path, "Lọc ồn giọng nói"),
    RecentToolTarget(Route.Stem.path, "Tách nhạc"),
    RecentToolTarget(Route.Other.path, "Hiệu ứng và trích xuất"),
    RecentToolTarget(Route.Join.path, "Nối nhiều tệp audio", audioOnly = true),
    RecentToolTarget(Route.Mix.path, "Trộn nhiều luồng"),
    RecentToolTarget(Route.Img2Vid.path, "Tạo video từ ảnh", audioOnly = true),
    RecentToolTarget(Route.Sub.path, "Phụ đề"),
    RecentToolTarget(Route.AudioAnalyzer.path, "Phân tích âm thanh"),
)

@Composable
fun RecentMediaQuickButton(
    onSelect: (uri: Uri, displayName: String) -> Unit,
    modifier: Modifier = Modifier,
    actionLabelPrefix: String = "Dùng bài vừa làm",
    audioOnly: Boolean = false,
    enabled: Boolean = true,
) {
    val context = LocalContext.current
    LaunchedEffect(Unit) { RecentMediaBuffer.ensureLoaded(context) }
    val latest by RecentMediaBuffer.latest.collectAsStateWithLifecycle()
    val entry = latest?.takeIf { it.file.isFile && it.file.length() > 0L && (!audioOnly || !it.isVideo) } ?: return

    FilledTonalButton(
        onClick = {
            runCatching { entry.contentUri(context) }
                .onSuccess { uri -> onSelect(uri, entry.displayName) }
                .onFailure { Toast.makeText(context, "Không thể mở bài tạm gần nhất", Toast.LENGTH_SHORT).show() }
        },
        enabled = enabled,
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(
            text = "$actionLabelPrefix (${entry.sourceLabel} · ${entry.displayName})",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun ContinueWithOtherToolButton(
    isVideo: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    ensureEntry: suspend () -> RecentMediaEntry?,
) {
    val navigator = LocalRecentToolNavigator.current ?: return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showPicker by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    FilledTonalButton(
        onClick = { showPicker = true },
        enabled = enabled && !busy,
        modifier = modifier.fillMaxWidth(),
    ) {
        Text(if (busy) "Đang chuyển…" else "Xử lý tiếp ở công cụ khác")
    }

    if (showPicker) {
        val targets = remember(isVideo) {
            RECENT_TOOL_TARGETS.filter { !isVideo || !it.audioOnly }
        }
        AlertDialog(
            onDismissRequest = { if (!busy) showPicker = false },
            title = { Text("Chọn công cụ xử lý tiếp") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    targets.forEach { target ->
                        OutlinedButton(
                            onClick = {
                                if (busy) return@OutlinedButton
                                busy = true
                                scope.launch {
                                    val entry = runCatching { ensureEntry() }.getOrNull()
                                    busy = false
                                    showPicker = false
                                    if (entry != null) {
                                        RecentMediaBuffer.stageHandoff(target.route, entry)
                                        navigator(target.route)
                                    } else {
                                        Toast.makeText(context, "Không thể nạp tệp vào bộ nhớ tạm", Toast.LENGTH_SHORT).show()
                                    }
                                }
                            },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(target.label)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showPicker = false }, enabled = !busy) {
                    Text("Đóng")
                }
            },
        )
    }
}
