package com.aistudio.mediatool.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.aistudio.mediatool.core.media.EqFilterType
import com.aistudio.mediatool.core.media.ParametricEqBand
import kotlin.math.*

@Composable
internal fun ParametricEqEditor(
    bands: List<ParametricEqBand>,
    onChange: (List<ParametricEqBand>) -> Unit,
) {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    val index = selected.coerceIn(bands.indices)
    val band = bands[index]
    fun update(next: ParametricEqBand) = onChange(bands.toMutableList().also { it[index] = next })
    val grid = MaterialTheme.colorScheme.outlineVariant
    val line = MaterialTheme.colorScheme.primary
    val response = remember(bands) {
        List(201) { i ->
            val hz = 20.0 * 1000.0.pow(i / 200.0)
            bands.sumOf { it.responseDb(hz, 48_000) }.coerceIn(-30.0, 30.0)
        }
    }
    Canvas(Modifier.fillMaxWidth().height(142.dp).semantics {
        contentDescription = "Đáp tuyến EQ minh họa ở 48 kHz, từ 20 Hz đến 20 kHz"
    }) {
        for (db in -30..30 step 10) {
            val y = ((30-db)/60f)*size.height
            drawLine(grid, Offset(0f,y), Offset(size.width,y))
        }
        for (hz in listOf(20, 100, 1000, 10000, 20000)) {
            val x = (log10(hz/20.0)/3.0*size.width).toFloat()
            drawLine(grid, Offset(x,0f), Offset(x,size.height))
        }
        val path = Path()
        response.forEachIndexed { i, db ->
            val x = i.toFloat() / response.lastIndex * size.width
            val y = ((30-db)/60*size.height).toFloat()
            if (i == 0) path.moveTo(x,y) else path.lineTo(x,y)
        }
        drawPath(path, line, style = Stroke(width = 2.dp.toPx()))
    }
    Text("20 Hz · 100 Hz · 1 kHz · 10 kHz · 20 kHz | ±30 dB (minh họa 48 kHz)",
        style = MaterialTheme.typography.bodySmall)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        TextButton(onClick = { selected = (index - 1).coerceAtLeast(0) }, enabled = index > 0) { Text("Trước") }
        Text("Band ${index + 1}/${bands.size}")
        TextButton(onClick = { selected = (index + 1).coerceAtMost(bands.lastIndex) }, enabled = index < bands.lastIndex) { Text("Sau") }
    }
    AccessibleCheckboxRow(checked = band.enabled, onCheckedChange = { update(band.copy(enabled = it)) }, text = "Bật band này")
    if (band.enabled) {
        var expanded by remember { mutableStateOf(false) }
        Box {
            OutlinedButton(onClick = { expanded = true }) { Text("Kiểu lọc: ${band.type.label}") }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                EqFilterType.entries.forEach { type ->
                    DropdownMenuItem(text = { Text(type.label) }, onClick = {
                        update(band.copy(type = type)); expanded = false
                    })
                }
            }
        }
        AccessibleSliderColumn(
            label = "Tần số: ${band.frequencyHz.roundToInt()} Hz",
            value = (log10(band.frequencyHz.toDouble()/20)/3).toFloat().coerceIn(0f,1f),
            valueRange = 0f..1f,
            onValueChange = { update(band.copy(frequencyHz = (20.0*1000.0.pow(it.toDouble())).toFloat().coerceIn(20f,20000f))) },
        )
        if (band.type.hasGain) AccessibleSliderColumn(
            label = "Gain: ${"%.1f".format(java.util.Locale.US, band.gainDb)} dB",
            value = band.gainDb, valueRange = -15f..15f,
            onValueChange = { update(band.copy(gainDb = (it*2).roundToInt()/2f)) },
        )
        AccessibleSliderColumn(
            label = "Q: ${"%.1f".format(java.util.Locale.US, band.q)}",
            value = band.q, valueRange = 0.3f..10f,
            onValueChange = { update(band.copy(q = (it*10).roundToInt()/10f)) },
        )
    }
    TextButton(onClick = { onChange(ParametricEqBand.defaults()) }) { Text("Đặt lại EQ nâng cao") }
}
