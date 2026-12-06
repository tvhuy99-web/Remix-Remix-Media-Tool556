package com.aistudio.mediatool.ui.screens

import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aistudio.mediatool.core.spatial.HrtfCalibrationScoring
import com.aistudio.mediatool.core.spatial.HrtfCalibrationSession
import com.aistudio.mediatool.core.spatial.HrtfDirection
import com.aistudio.mediatool.core.spatial.HrtfLibraryEntry
import com.aistudio.mediatool.core.spatial.HrtfSelection
import com.aistudio.mediatool.core.spatial.HrtfTrialEngine
import com.aistudio.mediatool.core.spatial.HrtfTrialPlayer
import com.aistudio.mediatool.core.spatial.HrtfTrialSignals
import com.aistudio.mediatool.ui.components.CompactDropdown
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Full-screen guided calibration. The protocol and signal engine remain unchanged. */
@Composable
internal fun HrtfCalibrationDialog(
    entries: List<HrtfLibraryEntry>,
    currentPath: String?,
    onPreviewStart: () -> Unit,
    initialName: String? = null,
    onSave: suspend (String, HrtfTrialPlayer.RouteSnapshot, HrtfCalibrationSession.Result, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    val engine = remember(context.applicationContext) { HrtfTrialEngine(context.applicationContext) }
    val player = remember(context.applicationContext) { HrtfTrialPlayer(context.applicationContext) }
    val currentEntry = entries.firstOrNull { it.path == currentPath }
    val legacy = HrtfSelection.isFile(currentPath) && currentEntry == null
    val reference = currentEntry?.id
    // Default to at most 4 SOFA candidates (+ default) to keep session length manageable
    // while still allowing the user to expand up to 8 SOFAs explicitly.
    var selected by remember(entries, reference) {
        mutableStateOf((listOfNotNull(reference) + entries.map { it.id }).distinct().take(4).toSet())
    }
    var route by remember { mutableStateOf<HrtfTrialPlayer.RouteSnapshot?>(null) }
    var checkedLeft by remember { mutableStateOf(false) }
    var checkedRight by remember { mutableStateOf(false) }
    var channelsConfirmed by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<HrtfCalibrationSession?>(null) }
    var sessionTotal by remember { mutableStateOf(0) }
    // Session is mutable, so publish a revision after every transition.
    var revision by remember { mutableStateOf(0) }
    var loadedGroup by remember { mutableStateOf(-1) }
    var clips by remember { mutableStateOf<List<HrtfTrialEngine.Clip>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var status by remember { mutableStateOf("") }
    var answerIndex by remember { mutableStateOf(-1) }
    var outside by remember { mutableStateOf(0) }
    var naturalness by remember { mutableStateOf(0) }
    var confirmExit by remember { mutableStateOf(false) }
    var showCandidates by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }
    var profileName by remember { mutableStateOf(initialName.orEmpty()) }
    var restartRequired by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()

    fun resetAnswers() { answerIndex = -1; outside = 0; naturalness = 0 }
    fun reset() {
        session = null
        sessionTotal = 0
        revision++
        route = null
        checkedLeft = false
        checkedRight = false
        channelsConfirmed = false
        loadedGroup = -1
        clips = emptyList()
        resetAnswers()
        restartRequired = false
        status = "Kiểm tra lại hai kênh."
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                job?.cancel()
                // A background interruption can alter routing/volume. Do not
                // silently resume a previously calibrated session.
                if (session?.result == null) {
                    session?.invalidatePlayback()
                    if (session != null) {
                        restartRequired = true
                        status = "Phiên bị gián đoạn. Hãy kiểm tra lại từ đầu."
                    }
                    revision++
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer); job?.cancel() }
    }

    fun perform(message: String, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        status = message
        job = scope.launch {
            try { action() }
            catch (cancelled: CancellationException) {
                status = if (session?.result != null) "Đã dừng thao tác. Kiểm tra hồ sơ đã lưu." else "Đã dừng âm thử."
                throw cancelled
            } catch (error: LinkageError) {
                status = "Không nạp được engine kiểm tra HRTF."
            } catch (error: Exception) {
                // Avoid exposing a candidate name or file path during a blind session.
                status = if (session?.result != null || session == null) error.message ?: "Không thể thực hiện thao tác."
                    else if (restartRequired) "Tai nghe hoặc âm lượng đã thay đổi. Hãy làm lại."
                    else "Chưa phát xong. Kiểm tra tai nghe hoặc RAM rồi thử lại."
            } finally { busy = false }
        }
    }

    fun checkChannel(left: Boolean) {
        channelsConfirmed = false
        if (left) checkedLeft = false else checkedRight = false
        perform("") {
            onPreviewStart()
            val snapshot = player.captureRoute()
            if (route != snapshot) {
                checkedLeft = false
                checkedRight = false
                route = snapshot
            }
            status = ""
            player.play(HrtfTrialSignals.channelCheck(left), snapshot)
            if (left) checkedLeft = true else checkedRight = true
            status = "Đã phát hết mẫu kiểm tra kênh."
        }
    }

    fun start() {
        val ids = listOf<String?>(null) + selected.sorted()
        val calibratedRoute = route ?: return
        if (legacy || ids.size !in 2..9 || !channelsConfirmed || reference !in ids) return
        perform("Đang kiểm tra điều kiện hiệu chuẩn…") {
            check(player.captureRoute() == calibratedRoute) { "Tai nghe hoặc âm lượng đã thay đổi. Kiểm tra lại hai kênh." }
            onPreviewStart()
            if (profileName.isBlank()) profileName = calibratedRoute.productName.ifBlank { "Tai nghe" }.take(80)
            session = HrtfCalibrationSession(ids, reference, Random.nextInt())
            sessionTotal = ids.size * 4 + minOf(ids.size, 4) * 4 + 12
            clips = emptyList()
            loadedGroup = -1
            resetAnswers()
            revision++
            status = "Nhấn Phát mẫu khi đã sẵn sàng."
        }
    }

    suspend fun requireSameRoute(expected: HrtfTrialPlayer.RouteSnapshot) {
        val actual = try { player.captureRoute() } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        if (actual != expected) {
            restartRequired = true
            session?.invalidatePlayback()
            revision++
            error("Tai nghe hoặc âm lượng đã thay đổi.")
        }
    }

    fun playCurrent() {
        val active = session ?: return
        val group = active.currentGroup ?: return
        val trialIndex = active.currentIndex
        val calibratedRoute = route ?: return
        if (restartRequired) return
        val needsRender = loadedGroup != group.number
        active.invalidatePlayback()
        resetAnswers()
        revision++
        // Avoid triggering a TalkBack liveRegion announcement when the clip is already ready to play.
        perform(if (needsRender) "Đang chuẩn bị mẫu ẩn danh…" else "") {
            requireSameRoute(calibratedRoute)
            onPreviewStart()
            if (loadedGroup != group.number) {
                clips = emptyList()
                loadedGroup = -1
                clips = engine.prepareGroup(group.candidateIds, group.spec)
                loadedGroup = group.number
            }
            // No live-region announcement during sound playback; the user's
            // explicit button is the trigger. Never reveal target or candidate.
            status = ""
            try {
                player.play(clips[trialIndex].stereo, calibratedRoute)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                // Any interruption invalidates this trial; a route change requires restart.
                requireSameRoute(calibratedRoute)
                throw error
            }
            active.markPlayed(group.number, trialIndex)
            revision++
            status = "Đã phát hết. Hãy chọn câu trả lời."
        }
    }

    fun submit() {
        val active = session ?: return
        if (restartRequired || !active.played || answerIndex < 0 || outside !in 1..5 || naturalness !in 1..5 || busy) return
        val heard = HrtfDirection.standard.getOrNull(answerIndex)
        val before = active.currentGroup?.number
        val calibratedRoute = route ?: return
        perform("Đang ghi nhận…") {
            requireSameRoute(calibratedRoute)
            active.submit(HrtfCalibrationScoring.Answer(heard, outside, naturalness))
            resetAnswers()
            if (active.currentGroup?.number != before) { clips = emptyList(); loadedGroup = -1 }
            revision++
            status = if (active.result == null) "Nhấn Phát mẫu tiếp theo khi đã sẵn sàng." else ""
        }
    }

    val active = session
    // Read revision so changes to the protocol state trigger recomposition.
    val state = remember(active, revision) { active?.stage }
    val result = active?.result
    fun name(id: String?): String = if (id == null) "Steam Audio Default" else entries.firstOrNull { it.id == id }?.name ?: "SOFA"
    fun requestExit() {
        if (busy) { job?.cancel(); return }
        if (active != null) confirmExit = true else onDismiss()
    }

    val previewTotal = (selected.size + 1) * 4 + minOf(selected.size + 1, 4) * 4 + 12
    val total = if (active != null && sessionTotal > 0) sessionTotal else previewTotal
    val estimatedMinutes = (total * 8 + 59) / 60
    val stageLabel = when (state) {
        HrtfCalibrationSession.Stage.SCREEN -> "1/3 · Sàng lọc"
        HrtfCalibrationSession.Stage.REFINE -> "2/3 · Chọn ứng viên"
        HrtfCalibrationSession.Stage.CONFIRM -> "3/3 · Xác nhận"
        else -> ""
    }
    val trialKey = remember(active, revision) { active?.answered ?: 0 }
    LaunchedEffect(active, state, trialKey) { scroll.scrollTo(0) }

    HrtfFullScreen(
        title = when { result != null -> "Kết quả hiệu chuẩn"; active == null -> "Hiệu chuẩn tai nghe"; else -> "Kiểm tra định vị" },
        onClose = ::requestExit,
        closeLabel = if (busy) "Hủy" else "Đóng",
    ) {
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (active != null && result == null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(stageLabel, style = MaterialTheme.typography.labelLarge)
                Text("${active.answered + 1}/$total", style = MaterialTheme.typography.labelLarge)
            }
            LinearProgressIndicator(progress = { active.answered.toFloat() / total }, modifier = Modifier.fillMaxWidth())
        }

        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (status.isNotBlank()) Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium)
            when {
                active == null -> {
                    Text("Âm thanh của riêng bạn", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                    Text("Đeo tai nghe, hạ âm lượng và tắt hiệu ứng âm thanh bên ngoài. Giữ đầu cố định.")
                    if (legacy) Text("Hãy nhập HRTF đang dùng vào thư viện trước.", color = MaterialTheme.colorScheme.error)
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { checkChannel(true) }, enabled = !busy,
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                            Text(if (checkedLeft) "Tai trái ✓" else "Tai trái")
                        }
                        OutlinedButton(onClick = { checkChannel(false) }, enabled = !busy,
                            modifier = Modifier.weight(1f).heightIn(min = 52.dp)) {
                            Text(if (checkedRight) "Tai phải ✓" else "Tai phải")
                        }
                    }
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                        value = channelsConfirmed, enabled = !busy && checkedLeft && checkedRight,
                        role = Role.Checkbox, onValueChange = { channelsConfirmed = it }),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Checkbox(checked = channelsConfirmed, onCheckedChange = null, enabled = !busy && checkedLeft && checkedRight)
                        Text("Tôi nghe đúng hai kênh, âm lượng dễ chịu.")
                    }
                    Text("Ứng viên: ${selected.size + 1} · $total mẫu (~$estimatedMinutes phút)", style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { showCandidates = !showCandidates }, enabled = !busy) {
                        Text(if (showCandidates) "Thu gọn" else "Chọn HRTF tham gia")
                    }
                    if (showCandidates) {
                        Text("Mốc: ${name(reference)}")
                        Text("Mặc định luôn tham gia. Tối đa 8 SOFA.")
                        for (entry in entries) {
                            val enabled = !busy && entry.id != reference && (entry.id in selected || selected.size < 8)
                            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(
                                value = entry.id in selected, enabled = enabled, role = Role.Checkbox,
                                onValueChange = { checked ->
                                    if (checked && selected.size < 8) selected = selected + entry.id
                                    else if (!checked && entry.id != reference) selected = selected - entry.id
                                }), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Checkbox(checked = entry.id in selected, onCheckedChange = null, enabled = enabled)
                                Text(entry.name + if (entry.id == reference) " (mốc)" else "")
                            }
                        }
                    }
                }
                result != null -> {
                    val chosen = if (result.decision.recommend) result.finalist else result.reference
                    val score = if (result.decision.recommend) result.finalistScore else result.referenceScore
                    Text(if (result.decision.recommend) "HRTF được đề xuất" else "Giữ HRTF tham chiếu",
                        style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                    Text(name(chosen), style = MaterialTheme.typography.headlineSmall)
                    if (chosen == null) Text(
                        if (currentPath == null) "Steam Audio Default khác mặc định OpenAL. Chỉ lưu nếu muốn giữ cấu hình hiện tại."
                        else "Hồ sơ dùng Steam Audio Default.",
                        style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Tham chiếu")
                            Text(fmt(result.referenceScore.score * 100), style = MaterialTheme.typography.headlineMedium)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("Đề xuất")
                            Text(fmt(score.score * 100), style = MaterialTheme.typography.headlineMedium)
                        }
                    }
                    Text(if (result.decision.recommend) "Thắng ${result.decision.pairedWins}/6 cặp xác nhận."
                        else "Chưa đủ bằng chứng để đổi HRTF tham chiếu.")
                    HrtfScoreRows(result.referenceScore, score)
                    TextButton(onClick = { showDetails = !showDetails }) { Text(if (showDetails) "Thu gọn" else "Chi tiết kết quả") }
                    if (showDetails) {
                        Text("Ứng viên cuối: ${name(result.finalist)} · ${result.answered} mẫu.")
                        Text("Điểm nghe thử theo giao thức v${HrtfCalibrationScoring.VERSION}, không phải phép đo HRTF cá nhân. Hồ sơ dùng đúng bộ Steam Audio hoặc SOFA đã kiểm tra.")
                    }
                    OutlinedTextField(value = profileName, onValueChange = { profileName = it.take(80) },
                        label = { Text("Tên hồ sơ tai nghe") }, singleLine = true,
                        enabled = !busy, modifier = Modifier.fillMaxWidth())
                }
                else -> {
                    Text("Âm thanh đến từ đâu?", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
                    Button(onClick = ::playCurrent, enabled = !busy && !restartRequired,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                        Text(if (active.played) "Nghe lại" else "Phát âm thanh")
                    }
                    if (active.played && !restartRequired) {
                        CompactDropdown(label = "Hướng cảm nhận",
                            values = listOf("Chưa chọn") + HrtfDirection.standard.map { it.label } + "Không xác định được",
                            selectedIndex = answerIndex + 1, onSelected = { if (!busy) answerIndex = it - 1 },
                            modifier = Modifier.fillMaxWidth())
                        CompactDropdown(label = "Cảm giác ngoài đầu",
                            values = listOf("Chưa chọn", "1 — Trong đầu", "2 — Hơi ngoài đầu", "3 — Trung bình", "4 — Khá rõ bên ngoài", "5 — Rất rõ bên ngoài"),
                            selectedIndex = outside, onSelected = { if (!busy) outside = it }, modifier = Modifier.fillMaxWidth())
                        CompactDropdown(label = "Âm sắc",
                            values = listOf("Chưa chọn", "1 — Rất không tự nhiên", "2 — Kém", "3 — Trung bình", "4 — Tự nhiên", "5 — Rất tự nhiên"),
                            selectedIndex = naturalness, onSelected = { if (!busy) naturalness = it }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }

        when {
            active == null -> Button(onClick = ::start, enabled = !busy && !legacy && selected.isNotEmpty() && channelsConfirmed,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Bắt đầu hiệu chuẩn") }
            result != null -> {
                val savedRoute = route
                Button(onClick = {
                    if (savedRoute != null) perform("Đang lưu…") { onSave(profileName, savedRoute, result, true) }
                }, enabled = !busy && profileName.isNotBlank() && savedRoute != null,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
                    Text(if (!result.decision.recommend && currentPath == null) "Lưu và dùng Steam Audio" else "Lưu và sử dụng")
                }
                OutlinedButton(onClick = {
                    if (savedRoute != null) perform("Đang lưu…") { onSave(profileName, savedRoute, result, false) }
                }, enabled = !busy && profileName.isNotBlank() && savedRoute != null,
                    modifier = Modifier.fillMaxWidth()) { Text("Chỉ lưu hồ sơ") }
            }
            restartRequired -> Button(onClick = ::reset, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Kiểm tra lại từ đầu") }
            else -> Button(onClick = ::submit,
                enabled = !busy && active.played && answerIndex >= 0 && outside > 0 && naturalness > 0,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) { Text("Tiếp theo") }
        }
    }
    if (confirmExit) {
        AlertDialog(onDismissRequest = { confirmExit = false },
            title = { Text(if (result != null) "Bỏ kết quả chưa lưu?" else "Dừng hiệu chuẩn?") },
            text = { Text("HRTF hiện tại không thay đổi.") },
            confirmButton = { TextButton(onClick = { confirmExit = false; reset(); onDismiss() }) { Text("Dừng và đóng") } },
            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Tiếp tục") } })
    }
}

private fun fmt(value: Double): String = String.format(Locale.US, "%.1f", value)
