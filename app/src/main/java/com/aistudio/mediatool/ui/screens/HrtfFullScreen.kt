package com.aistudio.mediatool.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.aistudio.mediatool.core.spatial.HrtfCalibrationScoring
import java.util.Locale

/** A single full-screen flow; scrollable content and persistent primary action. */
@Composable
internal fun HrtfFullScreen(
    title: String,
    onClose: () -> Unit,
    closeLabel: String = "Đóng",
    content: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = onClose, properties = DialogProperties(
        usePlatformDefaultWidth = false, dismissOnClickOutside = false,
    )) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize().imePadding().padding(horizontal = 20.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f).semantics { heading() })
                    TextButton(onClick = onClose) { Text(closeLabel) }
                }
                content()
            }
        }
    }
}

@Composable
internal fun HrtfScoreRows(before: HrtfCalibrationScoring.Summary, after: HrtfCalibrationScoring.Summary) {
    fun fmt(x: Double) = String.format(Locale.US, "%.1f", x)
    fun percent(x: Double?) = x?.let { "${fmt(it * 100)}%" } ?: "—"
    val rows = listOf(
        "Sai số định vị" to "${fmt(before.angularError)}° → ${fmt(after.angularError)}°",
        "Trước/sau" to "${percent(before.frontBackAccuracy)} → ${percent(after.frontBackAccuracy)}",
        "Sai số độ cao" to "${fmt(before.elevationError)}° → ${fmt(after.elevationError)}°",
        "Ngoài đầu" to "${fmt(before.externalization)} → ${fmt(after.externalization)}/5",
        "Âm sắc" to "${fmt(before.naturalness)} → ${fmt(after.naturalness)}/5",
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((label, value) in rows) Row(Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(value, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
