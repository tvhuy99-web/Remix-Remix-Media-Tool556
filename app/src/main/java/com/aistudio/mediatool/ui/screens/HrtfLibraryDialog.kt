package com.aistudio.mediatool.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aistudio.mediatool.core.spatial.HrtfCatalog
import com.aistudio.mediatool.core.spatial.HrtfLibrary
import com.aistudio.mediatool.core.spatial.HrtfLibraryEntry
import com.aistudio.mediatool.core.spatial.HrtfDirection
import com.aistudio.mediatool.core.spatial.HrtfStimulus
import com.aistudio.mediatool.core.spatial.HrtfTrialSpec
import com.aistudio.mediatool.core.spatial.HrtfTrialEngine
import com.aistudio.mediatool.core.spatial.HrtfTrialPlayer
import com.aistudio.mediatool.core.spatial.HrtfTrialSignals
import com.aistudio.mediatool.ui.components.CompactDropdown
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Downloads and imports are explicit, and never change the playback configuration. */
@Composable
internal fun HrtfLibraryDialog(
    currentPath: String?,
    onSelect: (String?) -> Unit,
    onPreviewStart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val library = remember(context.applicationContext) { HrtfLibrary(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val trialEngine = remember(context.applicationContext) { HrtfTrialEngine(context.applicationContext) }
    val trialPlayer = remember(context.applicationContext) { HrtfTrialPlayer(context.applicationContext) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var entries by remember { mutableStateOf<List<HrtfLibraryEntry>>(emptyList()) }
    var busy by remember { mutableStateOf(true) }
    var status by remember { mutableStateOf("Đang đọc thư viện HRTF…") }
    var showCatalog by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<HrtfLibraryEntry?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val progress = remember { MutableStateFlow(0L) }
    val received by progress.collectAsState()
    var showCalibration by remember { mutableStateOf(false) }
    var showPreview by remember { mutableStateOf(false) }
    var directionIndex by remember { mutableStateOf(0) }
    var stimulusIndex by remember { mutableStateOf(0) }
    var comparisonName by remember { mutableStateOf("") }
    var comparison by remember { mutableStateOf<Pair<HrtfTrialEngine.Clip, HrtfTrialEngine.Clip>?>(null) }
    fun spec() = HrtfTrialSpec(HrtfDirection.standard[directionIndex], HrtfStimulus.entries[stimulusIndex])

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) job?.cancel()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer); job?.cancel() }
    }

    LaunchedEffect(library) {
        try {
            entries = library.list()
            status = ""
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            status = error.message ?: "Không đọc được thư viện."
        } finally { busy = false }
    }

    fun perform(label: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = label
        progress.value = 0L
        job = scope.launch {
            try {
                action()
                entries = library.list()
            } catch (cancelled: CancellationException) {
                status = "Đã hủy. HRTF đang sử dụng không thay đổi."
                throw cancelled
            } catch (error: LinkageError) {
                status = "Không nạp được bộ kiểm tra Steam Audio: ${error.message.orEmpty()}"
            } catch (error: Exception) {
                status = error.message ?: "Không thực hiện được thao tác HRTF."
            } finally {
                busy = false
                progress.value = 0L
            }
        }
    }

    fun playTrial(label: String, data: suspend () -> FloatArray) {
        perform("Đang chuẩn bị $label…") {
            onPreviewStart()
            val samples = data()
            status = "Đang phát $label…"
            trialPlayer.play(samples)
            status = "Đã phát hết $label. Bạn có thể nghe lại."
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        perform("Đang nhập và kiểm tra SOFA…") {
            var success = 0
            val errors = mutableListOf<String>()
            // Limit one batch to avoid unbounded work if a whole directory is selected.
            for (uri in uris.take(16)) {
                progress.value = 0L
                try {
                    library.importUri(uri) { progress.value = it }
                    success++
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    errors += error.message ?: "Tệp không hợp lệ"
                }
            }
            status = "Đã xác minh $success/${uris.take(16).size} tệp. Chọn HRTF để áp dụng." +
                (if (uris.size > 16) "\nMỗi lượt nhập tối đa 16 tệp." else "") +
                (if (errors.isEmpty()) "" else "\n" + errors.take(3).joinToString("\n"))
        }
    }

    if (showCalibration) {
        HrtfCalibrationDialog(
            entries = entries,
            currentPath = currentPath,
            onPreviewStart = onPreviewStart,
            onDismiss = { showCalibration = false },
        )
        return
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Thư viện HRTF") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(max = 460.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Chọn HRTF đã kiểm tra hoặc nhập dữ liệu SOFA của bạn.")
                OutlinedButton(
                    enabled = !busy && entries.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { comparison = null; showCalibration = true },
                ) { Text("Tìm HRTF phù hợp — kiểm tra ẩn danh") }
                if (busy) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (received > 0) Text("Đã đọc ${received / 1024} KiB — sau đó kiểm tra bằng Steam Audio.")
                }
                if (status.isNotBlank()) Text(status, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                OutlinedButton(
                    onClick = { showPreview = !showPreview; if (!showPreview) comparison = null },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (showPreview) "Thu gọn nghe thử định vị" else "Nghe thử định vị HRTF") }
                if (showPreview) {
                    Text("Đeo tai nghe stereo, hạ âm lượng hệ thống trước khi phát. Nên dùng tai nghe có dây, tắt EQ và hiệu ứng không gian của thiết bị. Giữ đầu cố định.")
                    Text("Âm thử khô 48 kHz Float32, không vang phòng hoặc EQ của ứng dụng. Đây là nghe thử có chỉ dẫn, chưa phải bài kiểm tra ẩn danh.")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !busy, modifier = Modifier.weight(1f),
                            onClick = { playTrial("kênh trái") { HrtfTrialSignals.channelCheck(true) } },
                        ) { Text("Kênh trái") }
                        OutlinedButton(
                            enabled = !busy, modifier = Modifier.weight(1f),
                            onClick = { playTrial("kênh phải") { HrtfTrialSignals.channelCheck(false) } },
                        ) { Text("Kênh phải") }
                    }
                    CompactDropdown(
                        label = "Hướng nghe thử",
                        values = HrtfDirection.standard.map { it.label },
                        selectedIndex = directionIndex,
                        onSelected = { if (!busy) { directionIndex = it; comparison = null } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    CompactDropdown(
                        label = "Tín hiệu nghe thử",
                        values = HrtfStimulus.entries.map { it.label },
                        selectedIndex = stimulusIndex,
                        onSelected = { if (!busy) { stimulusIndex = it; comparison = null } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            val trial = spec()
                            playTrial("Steam Audio Default") { trialEngine.prepare(null, listOf(trial)).single().stereo }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Nghe thử Steam Audio Default") }
                    comparison?.let { pair ->
                        Text("A/B đã cân bằng RMS: A = Steam Audio Default, B = $comparisonName")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                enabled = !busy, modifier = Modifier.weight(1f),
                                onClick = { playTrial("mẫu A") { pair.first.stereo } },
                            ) { Text("Phát A") }
                            OutlinedButton(
                                enabled = !busy, modifier = Modifier.weight(1f),
                                onClick = { playTrial("mẫu B") { pair.second.stereo } },
                            ) { Text("Phát B") }
                        }
                    }
                    Text("Để so sánh A/B, chọn nút Chuẩn bị A/B bên dưới HRTF đã lưu. Mỗi mẫu chỉ phát khi bạn nhấn nút; không đổi HRTF đang dùng.")
                }

                Text("Mặc định", style = MaterialTheme.typography.titleSmall)
                OutlinedButton(
                    onClick = { onSelect(null) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (currentPath == null) "HRTF mặc định của engine (đang dùng)" else "Dùng HRTF mặc định của engine")
                }
                if (currentPath != null && entries.none { it.path == currentPath }) {
                    Text("HRTF hiện tại ngoài thư viện: ${File(currentPath).name}")
                    OutlinedButton(
                        enabled = !busy,
                        onClick = {
                            perform("Đang kiểm tra HRTF hiện tại…") {
                                library.importLegacy(File(currentPath)) { progress.value = it }
                                status = "Đã lưu bản sao đã kiểm tra. HRTF đang dùng chưa thay đổi."
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Lưu HRTF hiện tại vào thư viện") }
                }

                Text("HRTF đã lưu (${entries.size})", style = MaterialTheme.typography.titleSmall)
                if (entries.isEmpty()) Text("Chưa có SOFA đã được xác minh.")
                for (entry in entries) {
                    Text(entry.name, style = MaterialTheme.typography.bodyLarge)
                    Text("${entry.bytes / 1024} KiB · ${if (entry.validatorVersion == com.aistudio.mediatool.core.spatial.SofaNativeProbe.VERSION) "Đã kiểm tra SDK" else "Cần kiểm tra lại"}")
                    if (entry.license != null) Text(entry.license)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                perform("Đang kiểm tra tính toàn vẹn…") {
                                    val verified = library.verifyForUse(entry.id)
                                    onSelect(verified.path)
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(if (entry.path == currentPath) "Đang dùng" else "Áp dụng") }
                        TextButton(onClick = { details = entry }, enabled = !busy) { Text("Chi tiết") }
                    }
                    if (showPreview) {
                        OutlinedButton(
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val trial = spec()
                                playTrial(entry.name) { trialEngine.prepare(entry.id, listOf(trial)).single().stereo }
                            },
                        ) { Text("Nghe thử ${entry.name}") }
                        OutlinedButton(
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val trial = spec()
                                comparison = null
                                perform("Đang chuẩn bị cặp A/B…") {
                                    val pair = trialEngine.preparePair(null, entry.id, trial)
                                    comparisonName = entry.name
                                    comparison = pair
                                    status = "Đã chuẩn bị A/B với cùng hướng và mức RMS. Dùng nút Phát A/B ở phần nghe thử."
                                }
                            },
                        ) { Text("Chuẩn bị A/B — ${entry.name}") }
                    }
                }

                OutlinedButton(
                    onClick = { picker.launch(arrayOf("*/*")) },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Nhập tệp SOFA (tối đa 16 tệp/lượt)") }

                OutlinedButton(
                    onClick = { showCatalog = !showCatalog },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                ) { Text(if (showCatalog) "Thu gọn danh mục SADIE II" else "Tải HRTF đo thực tế — SADIE II (8 bộ)") }

                if (showCatalog) {
                    Text(HrtfCatalog.CREDIT)
                    Text("Giấy phép Apache 2.0. Dữ liệu 48 kHz, HRIR 256 mẫu theo tên tệp nguồn; mỗi tệp phải được kiểm tra trên thiết bị trước khi sử dụng. Không tự động tải tất cả.")
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(HrtfCatalog.SOURCE_URL))) }
                    }) { Text("Nguồn và giấy phép SADIE II") }
                    TextButton(onClick = {
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(HrtfCatalog.LICENSE_URL))) }
                    }) { Text("Đọc Apache License 2.0") }
                    for (candidate in HrtfCatalog.candidates) {
                        val installed = entries.any { it.catalogId == candidate.id }
                        OutlinedButton(
                            enabled = !busy && !installed,
                            onClick = {
                                perform("Đang tải và kiểm tra ${candidate.name}…") {
                                    library.download(candidate) { progress.value = it }
                                    status = "Đã xác minh ${candidate.name}. Hãy chọn Áp dụng nếu muốn sử dụng."
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("${candidate.code} · ${candidate.name} · " +
                                if (installed) "Đã lưu" else "Tải ~${candidate.approximateMiB} MiB")
                        }
                    }
                }
                Text("BRIR đo thực tế không được chồng thêm HRTF. Các bộ SOFA cũ vẫn được giữ để tránh làm mất tài nguyên của phiên phát và preset.")
            }
        },
        confirmButton = {
            if (busy && job?.isActive == true) {
                TextButton(onClick = { job?.cancel(); status = "Đang hủy thao tác…" }) { Text("Hủy thao tác") }
            } else {
                TextButton(onClick = onDismiss, enabled = !busy) { Text("Đóng") }
            }
        },
    )

    details?.let { entry ->
        AlertDialog(
            onDismissRequest = { details = null },
            title = { Text(entry.name) },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("SHA-256: ${entry.id}")
                    Text("Dung lượng: ${entry.bytes} byte")
                    Text("Phiên bản bộ kiểm tra: ${entry.validatorVersion}")
                    Text("Bộ kiểm tra: HRTF trực tiếp ở 44,1 / 48 / 96 kHz; giải mã Ambisonics bậc 1 và 2 ở 48 kHz.")
                    entry.attribution?.let { Text(it) }
                    entry.license?.let { Text("Giấy phép: $it") }
                    entry.sourceUrl?.let { Text("Nguồn: $it") }
                    Text("Đạt kiểm tra tương thích SDK không có nghĩa đây là HRTF phù hợp nhất với đôi tai của bạn.")
                }
            },
            confirmButton = { TextButton(onClick = { details = null }) { Text("Đóng") } },
        )
    }
}
