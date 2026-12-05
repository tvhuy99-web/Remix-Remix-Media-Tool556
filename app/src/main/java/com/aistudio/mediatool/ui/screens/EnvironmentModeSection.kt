package com.aistudio.mediatool.ui.screens

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.aistudio.mediatool.core.GetContentWithMimeTypes
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.aistudio.mediatool.core.spatial.environment.AcousticMaterialPreset
import com.aistudio.mediatool.core.spatial.environment.EnvironmentPresetStore
import com.aistudio.mediatool.core.spatial.environment.RoomDimensions
import com.aistudio.mediatool.core.spatial.environment.SavedEnvironmentPreset
import com.aistudio.mediatool.ui.components.CompactDropdown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Outer UI section for Mode #5 (`Môi trường 3D`):
 * - Preset picker with long-press actions (Edit, Rename, Export, Import, Delete) and "+ Tạo mới" at bottom.
 * - Create/Edit dialog with Name, Width X, Length Y, Height Z, Default Material, and separate Room Boundaries dialog.
 * - Primary "Đi vào môi trường" button ready for Step 2 (eyes-free 3D gesture navigation).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EnvironmentModeSection(
    selectedPresetId: String?,
    onSelectedPresetIdChange: (String?) -> Unit,
    onEnterEnvironment: (SavedEnvironmentPreset) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var presets by remember { mutableStateOf<List<SavedEnvironmentPreset>>(emptyList()) }
    var showPickerDialog by remember { mutableStateOf(false) }
    var editingPreset by remember { mutableStateOf<SavedEnvironmentPreset?>(null) }
    var isCreatingNew by remember { mutableStateOf(false) }
    var actionTarget by remember { mutableStateOf<SavedEnvironmentPreset?>(null) }
    var renameTarget by remember { mutableStateOf<SavedEnvironmentPreset?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<SavedEnvironmentPreset?>(null) }
    var pendingExport by remember { mutableStateOf<SavedEnvironmentPreset?>(null) }

    LaunchedEffect(Unit) {
        val loaded = withContext(Dispatchers.IO) { EnvironmentPresetStore.loadPresets(context) }
        presets = loaded
        if (selectedPresetId == null || loaded.none { it.id == selectedPresetId }) {
            loaded.firstOrNull()?.let { onSelectedPresetIdChange(it.id) }
        }
    }

    val activePreset = presets.firstOrNull { it.id == selectedPresetId } ?: presets.firstOrNull()

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val preset = pendingExport
        pendingExport = null
        if (uri != null && preset != null) {
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val json = EnvironmentPresetStore.exportToJson(preset)
                        context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                        true
                    }.getOrDefault(false)
                }
                Toast.makeText(
                    context,
                    if (ok) "Đã xuất môi trường \"${preset.name}\"" else "Không thể xuất tệp môi trường",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        GetContentWithMimeTypes(),
    ) { uri ->
        if (uri != null) {
            scope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                            ?: error("Không đọc được tệp")
                        EnvironmentPresetStore.importPreset(context, raw)
                    }
                }
                result.onSuccess { (imported, updated) ->
                    presets = updated
                    onSelectedPresetIdChange(imported.id)
                    Toast.makeText(context, "Đã nhập môi trường \"${imported.name}\"", Toast.LENGTH_SHORT).show()
                }.onFailure { err ->
                    Toast.makeText(context, "Tệp môi trường không hợp lệ: ${err.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val activeLabel = activePreset?.name ?: "Chưa chọn môi trường"
        OutlinedButton(
            onClick = { showPickerDialog = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Môi trường (Preset): $activeLabel")
        }

        if (activePreset != null) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics(mergeDescendants = true) {},
            ) {
                Text(
                    text = activePreset.summaryText(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
            }
        }

        Button(
            onClick = {
                if (activePreset != null) {
                    onEnterEnvironment(activePreset)
                } else {
                    isCreatingNew = true
                    editingPreset = SavedEnvironmentPreset(id = "", name = "")
                }
            },
            enabled = activePreset != null,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Đi vào môi trường")
        }
    }

    // 1. Preset Picker Dialog (matches existing Soundstage Preset Picker UX)
    if (showPickerDialog) {
        AlertDialog(
            onDismissRequest = { showPickerDialog = false },
            title = { Text("Chọn Môi trường 3D") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Chạm để chọn · Nhấn giữ để sửa, đổi tên, xuất, nhập hoặc xóa",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    presets.forEach { preset ->
                        val isSelected = preset.id == activePreset?.id
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics(mergeDescendants = true) { selected = isSelected }
                                .combinedClickable(
                                    onClickLabel = "Chọn môi trường ${preset.name}",
                                    onLongClickLabel = "Tùy chọn sửa, đổi tên, xuất, nhập, xóa cho ${preset.name}",
                                    onClick = {
                                        onSelectedPresetIdChange(preset.id)
                                        showPickerDialog = false
                                    },
                                    onLongClick = {
                                        actionTarget = preset
                                    },
                                ),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = preset.name,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                )
                                Text(
                                    text = preset.summaryText(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (presets.isEmpty()) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val restored = withContext(Dispatchers.IO) { EnvironmentPresetStore.restoreDefaults(context) }
                                    presets = restored
                                    onSelectedPresetIdChange(restored.firstOrNull()?.id)
                                    Toast.makeText(context, "Đã khôi phục môi trường mặc định", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Khôi phục danh sách mặc định")
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            showPickerDialog = false
                            importLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Nhập môi trường từ tệp (.json)")
                    }
                    FilledTonalButton(
                        onClick = {
                            showPickerDialog = false
                            isCreatingNew = true
                            editingPreset = SavedEnvironmentPreset(id = "", name = "")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("+ Tạo mới")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showPickerDialog = false }) {
                    Text("Đóng")
                }
            },
        )
    }

    // 2. Long-press Action Dialog
    actionTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { actionTarget = null },
            title = { Text(target.name) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            actionTarget = null
                            showPickerDialog = false
                            isCreatingNew = false
                            editingPreset = target
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Chỉnh sửa môi trường")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTarget = null
                            renameTarget = target
                            renameInput = target.name
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Đổi tên")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTarget = null
                            pendingExport = target
                            val safeName = target.name.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').ifBlank { "moi_truong" }
                            exportLauncher.launch("$safeName.json")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Xuất ra tệp (.json)")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTarget = null
                            showPickerDialog = false
                            importLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Nhập từ tệp (.json)")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTarget = null
                            deleteTarget = target
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Xóa", color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { actionTarget = null }) {
                    Text("Đóng")
                }
            },
        )
    }

    // 3. Rename Dialog
    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Đổi tên môi trường") },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text("Tên môi trường mới") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Tên môi trường mới" },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val nextName = renameInput.trim()
                        renameTarget = null
                        if (nextName.isNotEmpty()) {
                            scope.launch {
                                val updated = withContext(Dispatchers.IO) {
                                    EnvironmentPresetStore.renamePreset(context, target.id, nextName)
                                }
                                presets = updated
                            }
                        }
                    },
                ) { Text("Lưu") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("Hủy") }
            },
        )
    }

    // 4. Delete Confirmation Dialog
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Xóa môi trường?") },
            text = { Text("Bạn có chắc muốn xóa \"${target.name}\" không?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        scope.launch {
                            val updated = withContext(Dispatchers.IO) {
                                EnvironmentPresetStore.deletePreset(context, target.id)
                            }
                            presets = updated
                            if (selectedPresetId == target.id) {
                                onSelectedPresetIdChange(updated.firstOrNull()?.id)
                            }
                        }
                    },
                ) { Text("Xóa", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Hủy") }
            },
        )
    }

    // 5. Create / Edit Environment Dialog
    editingPreset?.let { initial ->
        EnvironmentEditorDialog(
            initial = initial,
            isNew = isCreatingNew,
            onDismiss = { editingPreset = null },
            onSave = { saved ->
                editingPreset = null
                scope.launch {
                    val (result, updated) = withContext(Dispatchers.IO) {
                        if (isCreatingNew) {
                            EnvironmentPresetStore.addPreset(context, saved)
                        } else {
                            EnvironmentPresetStore.updatePreset(context, saved)
                        }
                    }
                    presets = updated
                    onSelectedPresetIdChange(result.id)
                    Toast.makeText(
                        context,
                        if (isCreatingNew) "Đã tạo môi trường \"${result.name}\"" else "Đã lưu \"${result.name}\"",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            },
        )
    }
}

@Composable
private fun EnvironmentEditorDialog(
    initial: SavedEnvironmentPreset,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (SavedEnvironmentPreset) -> Unit,
) {
    var name by remember(initial) { mutableStateOf(initial.name) }
    var widthText by remember(initial) { mutableStateOf(initial.widthX.toString()) }
    var lengthText by remember(initial) { mutableStateOf(initial.lengthY.toString()) }
    var heightText by remember(initial) { mutableStateOf(initial.heightZ.toString()) }
    var defaultMaterial by remember(initial) { mutableStateOf(initial.defaultMaterial) }

    var hasNorth by remember(initial) { mutableStateOf(initial.hasNorthWall) }
    var hasSouth by remember(initial) { mutableStateOf(initial.hasSouthWall) }
    var hasEast by remember(initial) { mutableStateOf(initial.hasEastWall) }
    var hasWest by remember(initial) { mutableStateOf(initial.hasWestWall) }
    var hasCeiling by remember(initial) { mutableStateOf(initial.hasCeiling) }
    var hasFloor by remember(initial) { mutableStateOf(initial.hasFloor) }

    var showBoundariesDialog by remember { mutableStateOf(false) }

    val materialOptions = EnvironmentPresetStore.selectableMaterials
    val builtCount = listOf(hasNorth, hasSouth, hasEast, hasWest, hasCeiling, hasFloor).count { it }

    fun parseMeters(raw: String, fallback: Float, min: Float, max: Float): Float =
        raw.trim().replace(',', '.').toFloatOrNull()?.coerceIn(min, max) ?: fallback

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "Tạo môi trường mới" else "Chỉnh sửa môi trường") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Tên môi trường") },
                    placeholder = { Text("Ví dụ: Phòng khách nhà tôi") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Tên môi trường" },
                )
                OutlinedTextField(
                    value = widthText,
                    onValueChange = { widthText = it },
                    label = { Text("Chiều rộng X (mét, Đông–Tây)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Chiều rộng X tính bằng mét, hướng Đông Tây" },
                )
                OutlinedTextField(
                    value = lengthText,
                    onValueChange = { lengthText = it },
                    label = { Text("Chiều dài Y (mét, Bắc–Nam)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Chiều dài Y tính bằng mét, hướng Bắc Nam" },
                )
                OutlinedTextField(
                    value = heightText,
                    onValueChange = { heightText = it },
                    label = { Text("Độ cao Z (mét, Sàn–Trần)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Độ cao Z tính bằng mét, từ sàn lên trần" },
                )
                CompactDropdown(
                    label = "Vật liệu mặc định",
                    values = materialOptions.map { it.displayNameVi },
                    selectedIndex = materialOptions.indexOf(defaultMaterial).coerceAtLeast(0),
                    onSelected = { idx -> defaultMaterial = materialOptions[idx] },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(
                    onClick = { showBoundariesDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Cấu trúc tường & Trần/Sàn ($builtCount/6 mặt)")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val result = initial.copy(
                        name = name.trim().ifBlank { "Môi trường mới" },
                        widthX = parseMeters(widthText, initial.widthX, RoomDimensions.MIN_SPAN_M, RoomDimensions.MAX_SPAN_M),
                        lengthY = parseMeters(lengthText, initial.lengthY, RoomDimensions.MIN_SPAN_M, RoomDimensions.MAX_SPAN_M),
                        heightZ = parseMeters(heightText, initial.heightZ, RoomDimensions.MIN_HEIGHT_M, RoomDimensions.MAX_HEIGHT_M),
                        hasNorthWall = hasNorth,
                        hasSouthWall = hasSouth,
                        hasEastWall = hasEast,
                        hasWestWall = hasWest,
                        hasCeiling = hasCeiling,
                        hasFloor = hasFloor,
                        defaultMaterial = defaultMaterial,
                    ).normalized()
                    onSave(result)
                },
            ) { Text("Lưu") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
        },
    )

    if (showBoundariesDialog) {
        RoomBoundariesDialog(
            initialNorth = hasNorth,
            initialSouth = hasSouth,
            initialEast = hasEast,
            initialWest = hasWest,
            initialCeiling = hasCeiling,
            initialFloor = hasFloor,
            onCancel = { showBoundariesDialog = false },
            onConfirm = { n, s, e, w, c, f ->
                hasNorth = n
                hasSouth = s
                hasEast = e
                hasWest = w
                hasCeiling = c
                hasFloor = f
                showBoundariesDialog = false
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoomBoundariesDialog(
    initialNorth: Boolean,
    initialSouth: Boolean,
    initialEast: Boolean,
    initialWest: Boolean,
    initialCeiling: Boolean,
    initialFloor: Boolean,
    onCancel: () -> Unit,
    onConfirm: (north: Boolean, south: Boolean, east: Boolean, west: Boolean, ceiling: Boolean, floor: Boolean) -> Unit,
) {
    var north by remember { mutableStateOf(initialNorth) }
    var south by remember { mutableStateOf(initialSouth) }
    var east by remember { mutableStateOf(initialEast) }
    var west by remember { mutableStateOf(initialWest) }
    var ceiling by remember { mutableStateOf(initialCeiling) }
    var floor by remember { mutableStateOf(initialFloor) }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Xây dựng các mặt phòng") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Hướng nào chưa chọn sẽ để trống hoàn toàn (không dội âm, kể cả trần phía trên).",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                BoundaryToggleRow(
                    label = "Xây dựng bức tường Bắc (Phía trước)",
                    checked = north,
                    onToggle = { north = !north },
                )
                BoundaryToggleRow(
                    label = "Xây dựng bức tường Nam (Phía sau)",
                    checked = south,
                    onToggle = { south = !south },
                )
                BoundaryToggleRow(
                    label = "Xây dựng bức tường Đông (Bên phải)",
                    checked = east,
                    onToggle = { east = !east },
                )
                BoundaryToggleRow(
                    label = "Xây dựng bức tường Tây (Bên trái)",
                    checked = west,
                    onToggle = { west = !west },
                )
                BoundaryToggleRow(
                    label = "Xây dựng trần (Bên trên)",
                    checked = ceiling,
                    onToggle = { ceiling = !ceiling },
                )
                BoundaryToggleRow(
                    label = "Xây dựng sàn (Bên dưới)",
                    checked = floor,
                    onToggle = { floor = !floor },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(north, south, east, west, ceiling, floor) }) {
                Text("OK")
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("Hủy")
            }
        },
    )
}

/**
 * Single-focus TalkBack toggle row: announces label + "Đã chọn" / "Chưa chọn" in one swipe stop.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BoundaryToggleRow(
    label: String,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = if (checked) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {
                contentDescription = label
                stateDescription = if (checked) "Đã chọn" else "Chưa chọn"
            }
            .combinedClickable(
                role = Role.Checkbox,
                onClickLabel = if (checked) "Bỏ chọn" else "Chọn",
                onClick = onToggle,
            ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .weight(1f)
                    .clearAndSetSemantics {},
            )
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}
