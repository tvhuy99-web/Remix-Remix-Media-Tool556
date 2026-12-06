package com.aistudio.mediatool.ui.screens

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aistudio.mediatool.core.spatial.HrtfCalibrationScoring
import com.aistudio.mediatool.core.spatial.HrtfDirection
import com.aistudio.mediatool.core.spatial.HrtfLibrary
import com.aistudio.mediatool.core.spatial.HrtfLibraryEntry
import com.aistudio.mediatool.core.spatial.HrtfProfile
import com.aistudio.mediatool.core.spatial.HrtfProfileSnapshot
import com.aistudio.mediatool.core.spatial.HrtfProfileStore
import com.aistudio.mediatool.core.spatial.HrtfSelection
import com.aistudio.mediatool.core.spatial.HrtfTrialEngine
import com.aistudio.mediatool.core.spatial.HrtfTrialPlayer
import com.aistudio.mediatool.core.spatial.HrtfTrialSpec
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private data class CalibrationLaunch(val previous: HrtfProfile?, val path: String?, val draftId: String = UUID.randomUUID().toString(), val startedAt: Long = System.currentTimeMillis())

/** One entry point for profiles, calibration and the optional technical library. */
@Composable
internal fun HrtfProfilesDialog(
    currentPath: String?,
    onSelect: suspend (String?) -> Unit,
    onPreviewStart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    val library = remember(app) { HrtfLibrary(app) }
    val store = remember(app) { HrtfProfileStore(app) }
    val player = remember(app) { HrtfTrialPlayer(app) }
    val engine = remember(app) { HrtfTrialEngine(app) }

    var snapshot by remember { mutableStateOf(HrtfProfileSnapshot()) }
    var entries by remember { mutableStateOf<List<HrtfLibraryEntry>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var route by remember { mutableStateOf<HrtfTrialPlayer.RouteSnapshot?>(null) }
    var showLibrary by remember { mutableStateOf(false) }
    var calibration by remember { mutableStateOf<CalibrationLaunch?>(null) }
    var detailId by remember { mutableStateOf<String?>(null) }
    var renaming by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    var showScoreDetails by remember { mutableStateOf(false) }

    suspend fun refreshRoute() {
        route = try { player.captureRoute() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
    }

    LaunchedEffect(showLibrary, calibration) {
        if (!showLibrary && calibration == null) {
            try {
                snapshot = store.load()
                entries = library.list()
                loaded = true
                refreshRoute()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { loaded = false; status = e.message ?: "Không đọc được hồ sơ." }
        }
    }

    DisposableEffect(owner, app, showLibrary, calibration) {
        val manager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                scope.launch { refreshRoute() }
            }
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                scope.launch { refreshRoute() }
            }
        }
        val watching = !showLibrary && calibration == null &&
            runCatching { manager.registerAudioDeviceCallback(callback, Handler(Looper.getMainLooper())) }.isSuccess
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) job?.cancel()
            else if (event == Lifecycle.Event.ON_RESUME && !showLibrary && calibration == null) scope.launch { refreshRoute() }
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            if (watching) runCatching { manager.unregisterAudioDeviceCallback(callback) }
            job?.cancel()
        }
    }

    fun perform(message: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true; status = message
        job = scope.launch {
            try { action() }
            catch (e: CancellationException) { status = "Đã dừng thao tác."; throw e }
            catch (e: LinkageError) { status = "Không nạp được bộ xử lý HRTF." }
            catch (e: Exception) { status = e.message ?: "Không thực hiện được thao tác." }
            finally { busy = false }
        }
    }

    fun hrtfName(id: String?): String = if (id == null) "Steam Audio Default"
        else entries.firstOrNull { it.id == id }?.name ?: "SOFA không còn khả dụng"

    fun isSelected(profile: HrtfProfile): Boolean {
        if (snapshot.selectedId != profile.id) return false
        if (profile.sofaId == null) return currentPath == HrtfSelection.STEAM_DEFAULT
        return entries.any { it.id == profile.sofaId && it.path == currentPath }
    }
    suspend fun verifiedPath(id: String?): String = id?.let { library.verifyForUse(it).path } ?: HrtfSelection.STEAM_DEFAULT

    fun apply(profile: HrtfProfile) {
        perform("Đang kiểm tra HRTF…") {
            val path = verifiedPath(profile.sofaId)
            // User pressed Use; do not switch while the existing audio is playing.
            onPreviewStart()
            snapshot = store.select(profile.id)
            onSelect(path)
        }
    }
    fun startCalibration(previous: HrtfProfile? = null) {
        if (entries.isEmpty()) {
            status = "Thêm ít nhất một SOFA trong thư viện."
            showLibrary = true
            return
        }
        perform("Đang chuẩn bị…") {
            val path = if (previous == null) currentPath else verifiedPath(previous.sofaId)
            if (HrtfSelection.isFile(path) && entries.none { it.path == path }) {
                status = "Lưu HRTF hiện tại vào thư viện trước khi hiệu chuẩn."
                showLibrary = true
                return@perform
            }
            calibration = CalibrationLaunch(previous, path)
            status = ""
        }
    }

    if (showLibrary) {
        HrtfLibraryDialog(
            currentPath = currentPath,
            onSelect = { path ->
                // The library owns the busy state and cancellation until selection completes.
                if (loaded) snapshot = store.select(null)
                onPreviewStart()
                onSelect(path)
            },
            onPreviewStart = onPreviewStart,
            onDismiss = { showLibrary = false },
        )
        return
    }
    val launch = calibration
    if (launch != null) {
        HrtfCalibrationDialog(
            entries = entries,
            currentPath = launch.path,
            initialName = launch.previous?.name,
            onPreviewStart = onPreviewStart,
            onSave = { name, calibratedRoute, result, use ->
                val profile = HrtfProfile.fromResult(name, calibratedRoute, result, launch.previous,
                    now = launch.startedAt, newId = launch.draftId)
                val path = verifiedPath(profile.sofaId)
                if (use) {
                    val actual = player.captureRoute()
                    require(actual.id == calibratedRoute.id && actual.type == calibratedRoute.type &&
                        actual.productName == calibratedRoute.productName) {
                        "Tai nghe đã thay đổi. Bạn vẫn có thể chỉ lưu hồ sơ."
                    }
                    onPreviewStart()
                }
                snapshot = store.save(profile, replacing = launch.previous != null, select = use)
                status = "Đã lưu hồ sơ."
                // Keep the calibration coroutine alive until the suspend apply
                // completes; closing its composition first could cancel selection.
                if (use) onSelect(path)
                calibration = null
                detailId = null
            },
            onDismiss = { calibration = null },
        )
        return
    }

    val detail = snapshot.profiles.firstOrNull { it.id == detailId }
    val suggestions = snapshot.profiles.filter { it.matches(route) && !isSelected(it) &&
        (it.sofaId == null || entries.any { entry -> entry.id == it.sofaId }) }
    fun close() {
        if (busy) job?.cancel()
        else if (detail != null) { detailId = null; showScoreDetails = false }
        else onDismiss()
    }

    HrtfFullScreen(title = detail?.name ?: "HRTF cá nhân",
        onClose = ::close, closeLabel = if (busy) "Hủy" else if (detail != null) "Quay lại" else "Đóng") {
        if (busy || !loaded && status.isBlank()) LinearProgressIndicator(Modifier.fillMaxWidth())
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (status.isNotBlank()) Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (detail == null) {
                if (!loaded) {
                    if (status.isNotBlank()) OutlinedButton(onClick = {
                        perform("Đang đọc hồ sơ…") {
                            snapshot = store.load(); entries = library.list(); loaded = true; refreshRoute(); status = ""
                        }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Thử lại") }
                } else {
                    if (suggestions.size == 1) {
                        val suggested = suggestions.single()
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("Gợi ý theo tai nghe", style = MaterialTheme.typography.titleMedium)
                                Text(suggested.name)
                                TextButton(onClick = { apply(suggested) }, enabled = !busy) { Text("Sử dụng") }
                            }
                        }
                    } else if (suggestions.size > 1) Text("Có ${suggestions.size} hồ sơ có thể phù hợp với tai nghe này.")
                    if (snapshot.profiles.isEmpty()) Text("Chưa có hồ sơ. Hiệu chuẩn tai nghe để tìm HRTF phù hợp.")
                    for (profile in snapshot.profiles) {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(profile.name, style = MaterialTheme.typography.titleMedium)
                                        Text(hrtfName(profile.sofaId), style = MaterialTheme.typography.bodyMedium)
                                        if (isSelected(profile)) Text("Đang chọn", color = MaterialTheme.colorScheme.primary)
                                    }
                                    TextButton(onClick = { detailId = profile.id; status = "" }, enabled = !busy,
                                        modifier = Modifier.semantics { contentDescription = "Chi tiết hồ sơ ${profile.name}" }) { Text("Chi tiết") }
                                }
                                if (!isSelected(profile)) OutlinedButton(onClick = { apply(profile) }, enabled = !busy,
                                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Sử dụng hồ sơ ${profile.name}" }) { Text("Sử dụng") }
                            }
                        }
                    }
                    OutlinedButton(onClick = {
                        perform("Đang áp dụng…") {
                            onPreviewStart(); snapshot = store.select(null); onSelect(null)
                        }
                    }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                        Text(if (currentPath == null && snapshot.profiles.none(::isSelected)) "HRTF mặc định · Đang chọn" else "HRTF mặc định")
                    }
                    TextButton(onClick = { showLibrary = true; status = "" }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth()) { Text("Thư viện HRTF") }
                }
            } else {
                Text(hrtfName(detail.sofaId), style = MaterialTheme.typography.headlineSmall)
                if (isSelected(detail)) Text("Đang chọn", color = MaterialTheme.colorScheme.primary)
                Text(String.format(Locale.US, "%.1f/100", detail.score.score * 100), style = MaterialTheme.typography.headlineMedium)
                Text("Hiệu chuẩn: " + DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(detail.calibratedAt)),
                    style = MaterialTheme.typography.bodyMedium)
                if (detail.protocol != HrtfCalibrationScoring.VERSION) Text("Nên hiệu chuẩn lại với giao thức mới.")
                TextButton(onClick = { showScoreDetails = !showScoreDetails }) {
                    Text(if (showScoreDetails) "Thu gọn" else "Chi tiết hiệu chuẩn")
                }
                if (showScoreDetails) {
                    HrtfScoreRows(detail.referenceScore, detail.score)
                    Text("Phiên bản ${detail.protocol} · ${detail.answered} mẫu")
                    Text("Điểm nghe thử, không phải phép đo HRTF riêng.")
                }
                OutlinedButton(onClick = {
                    perform("Đang chuẩn bị âm thử…") {
                        onPreviewStart()
                        val clip = engine.prepare(detail.sofaId, listOf(HrtfTrialSpec(HrtfDirection.standard[1]))).single()
                        status = ""
                        player.play(clip.stereo)
                        status = "Đã phát hết."
                    }
                }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Nghe thử") }
                OutlinedButton(onClick = { startCalibration(detail) }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth()) { Text("Hiệu chuẩn lại") }
                TextButton(onClick = { newName = detail.name; renaming = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth()) { Text("Đổi tên hồ sơ") }
                TextButton(onClick = { deleting = true }, enabled = !busy,
                    modifier = Modifier.fillMaxWidth()) { Text("Xóa hồ sơ", color = MaterialTheme.colorScheme.error) }
            }
        }
        if (detail == null) {
            Button(onClick = { startCalibration() }, enabled = !busy && loaded,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Tạo hồ sơ mới") }
        } else {
            Button(onClick = { apply(detail) }, enabled = !busy && !isSelected(detail),
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text(if (isSelected(detail)) "Đang chọn" else "Sử dụng hồ sơ") }
        }
    }
    if (renaming && detail != null) AlertDialog(
        onDismissRequest = { renaming = false },
        title = { Text("Đổi tên hồ sơ") },
        text = { OutlinedTextField(value = newName, onValueChange = { newName = it.take(80) }, singleLine = true, label = { Text("Tên hồ sơ") }) },
        confirmButton = { TextButton(enabled = newName.isNotBlank() && !busy, onClick = {
            val name = newName
            renaming = false
            perform("Đang lưu…") { snapshot = store.rename(detail.id, name); status = "" }
        }) { Text("Lưu") } },
        dismissButton = { TextButton(onClick = { renaming = false }) { Text("Hủy") } },
    )
    if (deleting && detail != null) AlertDialog(
        onDismissRequest = { deleting = false },
        title = { Text("Xóa hồ sơ?") },
        text = { Text("Tệp SOFA và HRTF đang dùng vẫn được giữ.") },
        confirmButton = { TextButton(onClick = {
            deleting = false
            perform("Đang xóa…") {
                snapshot = store.delete(detail.id); detailId = null; status = "Đã xóa hồ sơ."
            }
        }) { Text("Xóa") } },
        dismissButton = { TextButton(onClick = { deleting = false }) { Text("Hủy") } },
    )
}
