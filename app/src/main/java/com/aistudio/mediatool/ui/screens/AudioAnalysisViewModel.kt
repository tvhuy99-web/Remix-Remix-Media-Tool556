package com.aistudio.mediatool.ui.screens

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.RecentMediaBuffer
import com.aistudio.mediatool.core.RecentMediaEntry
import com.aistudio.mediatool.core.analysis.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class AnalysisSelection(
    val uri: Uri, val name: String, val report: AudioAnalysisReport? = null,
)
internal data class AnalysisUiState(
    val first: AnalysisSelection? = null,
    val second: AnalysisSelection? = null,
    val busy: Boolean = false,
    val exporting: Boolean = false,
    val progress: AudioAnalysisProgress? = null,
    val message: String? = null,
)

internal class AudioAnalysisViewModel(application: Application) : AndroidViewModel(application) {
    private val _state = MutableStateFlow(AnalysisUiState())
    val state = _state.asStateFlow()
    private var job: Job? = null
    private var seeded = false
    private var pinnedFirst: RecentMediaEntry? = null
    private var pinnedSecond: RecentMediaEntry? = null

    override fun onCleared() {
        val pins = listOfNotNull(pinnedFirst,pinnedSecond)
        pinnedFirst=null; pinnedSecond=null
        val running=job
        if(running!=null && !running.isCompleted) running.invokeOnCompletion {
            pins.forEach(RecentMediaBuffer::releaseAnalysis)
        } else pins.forEach(RecentMediaBuffer::releaseAnalysis)
        super.onCleared()
    }

    fun seed(first: Uri?, second: Uri?) {
        if (seeded) return
        seeded = true
        if (first != null && _state.value.first == null) {
            select(first,false)
            second?.let { select(it,true) }
        }
    }

    fun select(uri: Uri, second: Boolean) {
        if (_state.value.busy) return
        val context = getApplication<Application>()
        DocumentUtils.persistReadPermission(context,uri)
        val pinned = RecentMediaBuffer.retainForAnalysis(context,uri)
        if(second) {
            pinnedSecond?.let(RecentMediaBuffer::releaseAnalysis)
            pinnedSecond=pinned
        } else {
            pinnedFirst?.let(RecentMediaBuffer::releaseAnalysis)
            pinnedSecond?.let(RecentMediaBuffer::releaseAnalysis)
            pinnedFirst=pinned; pinnedSecond=null
        }
        val fallback = pinned?.displayName ?: uri.lastPathSegment?.substringAfterLast('/') ?: "Tệp đã chọn"
        _state.update {
            val selected = AnalysisSelection(uri,fallback)
            if (second) it.copy(second=selected,message=null)
            else it.copy(first=selected,second=null,message=null)
        }
        if(pinned != null) return
        viewModelScope.launch {
            val name = withContext(Dispatchers.IO) { DocumentUtils.displayName(context,uri) }
            _state.update { state ->
                val selected = if(second) state.second else state.first
                if (selected != null && selected.uri == uri) {
                    if(second) state.copy(second=selected.copy(name=name)) else state.copy(first=selected.copy(name=name))
                } else state
            }
        }
    }

    fun analyze(second: Boolean = false) {
        if (_state.value.busy || job?.isActive == true) return
        val selection = (if (second) _state.value.second else _state.value.first) ?: return
        // A failed or cancelled remeasurement must not leave an old report
        // displayed as if it were a result of the new analysis.
        _state.update {
            val next = selection.copy(report=null)
            if (second) it.copy(second=next,busy=true,progress=AudioAnalysisProgress("Đang chuẩn bị..."),message=null)
            else it.copy(first=next,busy=true,progress=AudioAnalysisProgress("Đang chuẩn bị..."),message=null)
        }
        job = viewModelScope.launch {
            try {
                val measured = AudioAnalysisEngine.analyze(getApplication<Application>(),selection.uri) { progress ->
                    _state.update { it.copy(progress=progress) }
                }
                val retained = if(second) pinnedSecond else pinnedFirst
                val report = if(retained!=null) measured.copy(source=measured.source.copy(name=retained.displayName)) else measured
                _state.update {
                    if (second) it.copy(second=selection.copy(name=report.source.name,report=report),message="Đã phân tích bản so sánh")
                    else it.copy(first=selection.copy(name=report.source.name,report=report),message="Đã phân tích hoàn tất")
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(message="Đã dừng phân tích") }
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(message=error.message ?: "Không phân tích được âm thanh") }
            } catch (_: LinkageError) {
                _state.update { it.copy(message="Bộ phân tích native không khả dụng trên thiết bị này") }
            } finally {
                _state.update { it.copy(busy=false,exporting=false,progress=null) }
            }
        }
    }
    fun cancel() {
        if (_state.value.busy && !_state.value.exporting) job?.cancel()
    }
    fun export(uri: Uri, report: AudioAnalysisReport, comparison: AudioAnalysisReport?) {
        if (_state.value.busy) return
        // CreateDocument chooses a distinct report destination, not the source audio.
        _state.update { it.copy(busy=true,exporting=true,progress=AudioAnalysisProgress("Đang lưu báo cáo..."),message=null) }
        job = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val obj = AudioAnalysisExport.json(report)
                    if (comparison != null) obj.put("comparison",AudioAnalysisExport.json(comparison))
                    val context = getApplication<Application>()
                    require(uri != _state.value.first?.uri && uri != _state.value.second?.uri) {
                        "Không thể ghi báo cáo đè lên tệp âm thanh"
                    }
                    context.contentResolver.openOutputStream(uri,"wt")?.bufferedWriter(Charsets.UTF_8)?.use {
                        it.write(obj.toString(2))
                    } ?: error("Không mở được tệp báo cáo")
                }
                _state.update { it.copy(message="Đã lưu báo cáo JSON") }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(message="Đã dừng lưu báo cáo") }
                throw cancelled
            } catch (error: Exception) {
                _state.update { it.copy(message=error.message ?: "Không thể lưu báo cáo") }
            } finally {
                _state.update { it.copy(busy=false,exporting=false,progress=null) }
            }
        }
    }
}
