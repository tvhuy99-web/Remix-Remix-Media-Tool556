package com.aistudio.mediatool.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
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
import com.aistudio.mediatool.core.spatial.HrtfTrialEngine
import com.aistudio.mediatool.core.spatial.HrtfTrialPlayer
import com.aistudio.mediatool.core.spatial.HrtfTrialSignals
import com.aistudio.mediatool.ui.components.CompactDropdown
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Minimal functional protocol UI; the full guided calibration wizard is P2-HRTF-04. */
@Composable
internal fun HrtfCalibrationDialog(
    entries: List<HrtfLibraryEntry>,
    currentPath: String?,
    onPreviewStart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val owner = LocalLifecycleOwner.current
    val engine = remember(context.applicationContext) { HrtfTrialEngine(context.applicationContext) }
    val player = remember(context.applicationContext) { HrtfTrialPlayer(context.applicationContext) }
    val currentEntry = entries.firstOrNull { it.path == currentPath }
    val legacy = currentPath != null && currentEntry == null
    val reference = currentEntry?.id
    var selected by remember(entries, reference) {
        mutableStateOf(if (entries.size <= 8) entries.map { it.id }.toSet()
            else listOfNotNull(reference).toSet())
    }
    var route by remember { mutableStateOf<HrtfTrialPlayer.RouteSnapshot?>(null) }
    var checkedLeft by remember { mutableStateOf(false) }
    var checkedRight by remember { mutableStateOf(false) }
    var channelsConfirmed by remember { mutableStateOf(false) }
    var session by remember { mutableStateOf<HrtfCalibrationSession?>(null) }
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

    fun resetAnswers() { answerIndex = -1; outside = 0; naturalness = 0 }
    fun reset() {
        session = null
        revision++
        route = null
        checkedLeft = false
        checkedRight = false
        channelsConfirmed = false
        loadedGroup = -1
        clips = emptyList()
        resetAnswers()
        status = "Hãy kiểm tra lại hai kênh trước khi bắt đầu."
    }
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                job?.cancel()
                // A background interruption can alter routing/volume. Do not
                // silently resume a previously calibrated session.
                session?.invalidatePlayback()
                revision++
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
                status = "Đã dừng âm thử; kết quả chưa được ghi."
                throw cancelled
            } catch (error: LinkageError) {
                status = "Không nạp được engine kiểm tra HRTF."
            } catch (error: Exception) {
                // Avoid exposing a candidate name or file path during a blind session.
                status = if (session != null) "Bài nghe chưa hoàn tất. Kiểm tra tai nghe, âm lượng và RAM, rồi thử lại hoặc khởi động lại."
                    else error.message ?: "Không thể chuẩn bị bài nghe."
            } finally { busy = false }
        }
    }

    fun checkChannel(left: Boolean) {
        channelsConfirmed = false
        if (left) checkedLeft = false else checkedRight = false
        perform("Đang chuẩn bị kiểm tra kênh…") {
            onPreviewStart()
            val snapshot = player.captureRoute()
            if (route != snapshot) {
                checkedLeft = false
                checkedRight = false
                route = snapshot
            }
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
            session = HrtfCalibrationSession(ids, reference, Random.nextInt())
            clips = emptyList()
            loadedGroup = -1
            resetAnswers()
            revision++
            status = "Nhấn Phát mẫu khi đã sẵn sàng."
        }
    }

    fun playCurrent() {
        val active = session ?: return
        val group = active.currentGroup ?: return
        val trialIndex = active.currentIndex
        val calibratedRoute = route ?: return
        active.invalidatePlayback()
        resetAnswers()
        revision++
        perform("Đang chuẩn bị mẫu ẩn danh…") {
            check(player.captureRoute() == calibratedRoute)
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
            player.play(clips[trialIndex].stereo, calibratedRoute)
            active.markPlayed(group.number, trialIndex)
            revision++
            status = "Đã phát hết. Hãy chọn câu trả lời."
        }
    }

    fun submit() {
        val active = session ?: return
        if (!active.played || answerIndex < 0 || outside !in 1..5 || naturalness !in 1..5 || busy) return
        val heard = HrtfDirection.standard.getOrNull(answerIndex)
        val before = active.currentGroup?.number
        val calibratedRoute = route ?: return
        perform("Đang ghi nhận…") {
            check(player.captureRoute() == calibratedRoute)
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
        if (active != null && result == null) confirmExit = true else onDismiss()
    }

    AlertDialog(
        onDismissRequest = { if (!busy) requestExit() },
        title = { Text("Kiểm tra HRTF ẩn danh") },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 500.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (status.isNotBlank()) Text(status, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                when {
                    active == null -> {
                        Text("Đeo tai nghe stereo, giảm âm lượng trước khi phát, tắt EQ và spatial audio bên ngoài. Giữ đầu cố định và giữ nguyên tai nghe, âm lượng trong cả buổi.")
                        Text("Bài kiểm tra không đo thính lực. Mẫu âm khô có thể khác cảm nhận trong phòng thật.")
                        if (legacy) {
                            Text("HRTF hiện tại chưa nằm trong thư viện đã kiểm tra. Hãy lưu nó vào thư viện rồi áp dụng bản đã xác minh trước khi hiệu chuẩn.")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { checkChannel(true) }, enabled = !busy, modifier = Modifier.weight(1f)) {
                                Text(if (checkedLeft) "Trái — đã phát" else "Kiểm tra trái")
                            }
                            OutlinedButton(onClick = { checkChannel(false) }, enabled = !busy, modifier = Modifier.weight(1f)) {
                                Text(if (checkedRight) "Phải — đã phát" else "Kiểm tra phải")
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(checked = channelsConfirmed, onCheckedChange = { channelsConfirmed = it },
                                enabled = !busy && checkedLeft && checkedRight)
                            Text("Tôi nghe đúng hai kênh, âm lượng dễ chịu.")
                        }
                        Text("Chọn tối đa 8 SOFA đã lưu. Steam Audio Default luôn được thử; không tải thêm tệp.", style = MaterialTheme.typography.titleSmall)
                        Text("Mốc đối chiếu: ${name(reference)}")
                        for (entry in entries) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = entry.id in selected,
                                    onCheckedChange = { checked ->
                                        if (checked && selected.size < 8) selected = selected + entry.id
                                        else if (!checked && entry.id != reference) selected = selected - entry.id
                                    },
                                    enabled = !busy && entry.id != reference && (entry.id in selected || selected.size < 8))
                                Text(entry.name + if (entry.id == reference) " (mốc)" else "")
                            }
                        }
                        Text("Đã chọn ${selected.size} SOFA. Sẽ nghe khoảng ${(selected.size + 1) * 4 + minOf(selected.size + 1, 4) * 4 + 12} mẫu; có thể dừng bất kỳ lúc nào.")
                        OutlinedButton(onClick = ::start, enabled = !busy && !legacy && selected.isNotEmpty() && channelsConfirmed,
                            modifier = Modifier.fillMaxWidth()) { Text("Bắt đầu kiểm tra ẩn danh") }
                    }
                    state == HrtfCalibrationSession.Stage.COMPLETE && result != null -> {
                        Text(if (result.decision.recommend) "Ứng viên có lợi thế trong vòng xác nhận" else "Chưa đủ bằng chứng để đổi HRTF",
                            style = MaterialTheme.typography.titleMedium)
                        Text("Mốc: ${name(result.reference)}")
                        Text("Ứng viên: ${name(result.finalist)}")
                        Text("Đã trả lời ${result.answered} mẫu. Chỉ dùng 6 cặp hướng chưa thử để quyết định.")
                        Text("Điểm vòng xác nhận: ${fmt(result.referenceScore.score * 100)} → ${fmt(result.finalistScore.score * 100)} /100")
                        Text("Sai số góc trung bình: ${fmt(result.referenceScore.angularError)}° → ${fmt(result.finalistScore.angularError)}°")
                        Text("Trước/sau: ${percent(result.referenceScore.frontBackAccuracy)} → ${percent(result.finalistScore.frontBackAccuracy)}")
                        Text("Sai số độ cao: ${fmt(result.referenceScore.elevationError)}° → ${fmt(result.finalistScore.elevationError)}°")
                        Text("Thoát âm ngoài đầu: ${fmt(result.referenceScore.externalization)} → ${fmt(result.finalistScore.externalization)} /5")
                        Text("Âm sắc tự nhiên: ${fmt(result.referenceScore.naturalness)} → ${fmt(result.finalistScore.naturalness)} /5")
                        Text("Số cặp ứng viên thắng: ${result.decision.pairedWins}/${result.decision.pairs}")
                        Text(if (result.decision.recommend) "Bạn có thể quay lại thư viện để tự chọn ứng viên, sau đó nghe thử trong môi trường thật."
                            else "Khuyến nghị giữ HRTF hiện tại. Bạn có thể kiểm tra lại nếu muốn.")
                        Text("Đây là điểm sàng lọc theo giao thức v${HrtfCalibrationScoring.VERSION}, không phải chứng nhận HRTF đo riêng hay ý nghĩa thống kê. Steam Audio Default không đồng nhất với OpenAL mặc định. Không tự động áp dụng hoặc lưu hồ sơ.")
                        OutlinedButton(onClick = ::reset, modifier = Modifier.fillMaxWidth()) { Text("Kiểm tra lại") }
                    }
                    else -> {
                        val stageLabel = when (state) {
                            HrtfCalibrationSession.Stage.SCREEN -> "1/3 — Sàng lọc"
                            HrtfCalibrationSession.Stage.REFINE -> "2/3 — Chọn ứng viên"
                            else -> "3/3 — Xác nhận độc lập"
                        }
                        Text(stageLabel, style = MaterialTheme.typography.titleMedium)
                        Text("Mẫu ${active.stageTrial}/${active.stageTrials} của vòng hiện tại; đã trả lời ${active.answered} mẫu.")
                        OutlinedButton(onClick = ::playCurrent, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (active.played) "Nghe lại mẫu" else "Phát mẫu ẩn danh")
                        }
                        if (active.played) {
                            Text("Bạn nghe âm thanh từ hướng nào?")
                            CompactDropdown(label = "Hướng cảm nhận",
                                values = listOf("Chưa chọn") + HrtfDirection.standard.map { it.label } + "Không xác định được",
                                selectedIndex = answerIndex + 1,
                                onSelected = { if (!busy) answerIndex = it - 1 },
                                modifier = Modifier.fillMaxWidth())
                            Text("Âm thanh thoát ra ngoài đầu đến mức nào?")
                            CompactDropdown(label = "Cảm giác ngoài đầu",
                                values = listOf("Chưa chọn", "1 — Trong đầu", "2 — Hơi ngoài đầu", "3 — Trung bình", "4 — Khá rõ bên ngoài", "5 — Rất rõ bên ngoài"),
                                selectedIndex = outside, onSelected = { if (!busy) outside = it }, modifier = Modifier.fillMaxWidth())
                            Text("Âm sắc tự nhiên đến mức nào?")
                            CompactDropdown(label = "Âm sắc",
                                values = listOf("Chưa chọn", "1 — Rất không tự nhiên", "2 — Kém", "3 — Trung bình", "4 — Tự nhiên", "5 — Rất tự nhiên"),
                                selectedIndex = naturalness, onSelected = { if (!busy) naturalness = it }, modifier = Modifier.fillMaxWidth())
                            OutlinedButton(onClick = ::submit, enabled = !busy && answerIndex >= 0 && outside > 0 && naturalness > 0,
                                modifier = Modifier.fillMaxWidth()) { Text("Ghi nhận và sang mẫu tiếp theo") }
                        }
                        Text("Không có đáp án hoặc tên HRTF trong lúc kiểm tra. Nếu không chắc, chọn Không xác định được.")
                        TextButton(onClick = { confirmExit = true }, enabled = !busy) { Text("Dừng và làm lại") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = ::requestExit) { Text(if (busy) "Hủy thao tác" else "Đóng") }
        },
    )
    if (confirmExit) {
        AlertDialog(onDismissRequest = { confirmExit = false },
            title = { Text("Dừng bài kiểm tra?") },
            text = { Text("Câu trả lời của phiên này không được lưu và HRTF hiện tại không thay đổi.") },
            confirmButton = { TextButton(onClick = { confirmExit = false; reset(); onDismiss() }) { Text("Dừng và đóng") } },
            dismissButton = { TextButton(onClick = { confirmExit = false }) { Text("Tiếp tục") } })
    }
}

private fun fmt(value: Double): String = String.format(Locale.US, "%.1f", value)
private fun percent(value: Double?): String = value?.let { "${fmt(it * 100)}%" } ?: "Không áp dụng"
