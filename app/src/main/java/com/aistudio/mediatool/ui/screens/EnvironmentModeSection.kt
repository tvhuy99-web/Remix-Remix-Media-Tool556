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
import com.aistudio.mediatool.core.spatial.environment.WallObstacle
import java.util.UUID
import kotlin.math.abs
import kotlin.math.round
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

    var northMaterial by remember(initial) { mutableStateOf(initial.northMaterial) }
    var southMaterial by remember(initial) { mutableStateOf(initial.southMaterial) }
    var eastMaterial by remember(initial) { mutableStateOf(initial.eastMaterial) }
    var westMaterial by remember(initial) { mutableStateOf(initial.westMaterial) }
    var ceilingMaterial by remember(initial) { mutableStateOf(initial.ceilingMaterial) }
    var floorMaterial by remember(initial) { mutableStateOf(initial.floorMaterial) }

    var walls by remember(initial) { mutableStateOf(initial.walls) }

    var showBoundariesDialog by remember { mutableStateOf(false) }
    var showWallsDialog by remember { mutableStateOf(false) }

    val materialOptions = EnvironmentPresetStore.selectableMaterials
    val builtCount = listOf(hasNorth, hasSouth, hasEast, hasWest, hasCeiling, hasFloor).count { it }
    val customMatCount = listOf(
        hasNorth to northMaterial,
        hasSouth to southMaterial,
        hasEast to eastMaterial,
        hasWest to westMaterial,
        hasCeiling to ceilingMaterial,
        hasFloor to floorMaterial,
    ).count { (enabled, mat) -> enabled && mat != null && mat != defaultMaterial }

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
                val boundariesLabel = if (customMatCount > 0) {
                    "Tường, Trần/Sàn & Vật liệu ($builtCount/6 mặt · $customMatCount tùy biến)"
                } else {
                    "Tường, Trần/Sàn & Vật liệu ($builtCount/6 mặt)"
                }
                OutlinedButton(
                    onClick = { showBoundariesDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(boundariesLabel)
                }
                OutlinedButton(
                    onClick = { showWallsDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Vách ngăn nội thất (${walls.size} vách)")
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
                        northMaterial = northMaterial,
                        southMaterial = southMaterial,
                        eastMaterial = eastMaterial,
                        westMaterial = westMaterial,
                        ceilingMaterial = ceilingMaterial,
                        floorMaterial = floorMaterial,
                        walls = walls,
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
            defaultMaterial = defaultMaterial,
            initialNorth = hasNorth,
            initialSouth = hasSouth,
            initialEast = hasEast,
            initialWest = hasWest,
            initialCeiling = hasCeiling,
            initialFloor = hasFloor,
            initialNorthMat = northMaterial,
            initialSouthMat = southMaterial,
            initialEastMat = eastMaterial,
            initialWestMat = westMaterial,
            initialCeilingMat = ceilingMaterial,
            initialFloorMat = floorMaterial,
            onCancel = { showBoundariesDialog = false },
            onConfirm = { n, s, e, w, c, f, nm, sm, em, wm, cm, fm ->
                hasNorth = n
                hasSouth = s
                hasEast = e
                hasWest = w
                hasCeiling = c
                hasFloor = f
                northMaterial = nm
                southMaterial = sm
                eastMaterial = em
                westMaterial = wm
                ceilingMaterial = cm
                floorMaterial = fm
                showBoundariesDialog = false
            },
        )
    }

    if (showWallsDialog) {
        val currentDims = RoomDimensions(
            widthX = parseMeters(widthText, initial.widthX, RoomDimensions.MIN_SPAN_M, RoomDimensions.MAX_SPAN_M),
            lengthY = parseMeters(lengthText, initial.lengthY, RoomDimensions.MIN_SPAN_M, RoomDimensions.MAX_SPAN_M),
            heightZ = parseMeters(heightText, initial.heightZ, RoomDimensions.MIN_HEIGHT_M, RoomDimensions.MAX_HEIGHT_M),
        )
        WallObstaclesDialog(
            roomDims = currentDims,
            walls = walls,
            onDismiss = { showWallsDialog = false },
            onWallsChange = { walls = it },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RoomBoundariesDialog(
    defaultMaterial: AcousticMaterialPreset,
    initialNorth: Boolean,
    initialSouth: Boolean,
    initialEast: Boolean,
    initialWest: Boolean,
    initialCeiling: Boolean,
    initialFloor: Boolean,
    initialNorthMat: AcousticMaterialPreset?,
    initialSouthMat: AcousticMaterialPreset?,
    initialEastMat: AcousticMaterialPreset?,
    initialWestMat: AcousticMaterialPreset?,
    initialCeilingMat: AcousticMaterialPreset?,
    initialFloorMat: AcousticMaterialPreset?,
    onCancel: () -> Unit,
    onConfirm: (
        north: Boolean,
        south: Boolean,
        east: Boolean,
        west: Boolean,
        ceiling: Boolean,
        floor: Boolean,
        northMat: AcousticMaterialPreset?,
        southMat: AcousticMaterialPreset?,
        eastMat: AcousticMaterialPreset?,
        westMat: AcousticMaterialPreset?,
        ceilingMat: AcousticMaterialPreset?,
        floorMat: AcousticMaterialPreset?,
    ) -> Unit,
) {
    var north by remember { mutableStateOf(initialNorth) }
    var south by remember { mutableStateOf(initialSouth) }
    var east by remember { mutableStateOf(initialEast) }
    var west by remember { mutableStateOf(initialWest) }
    var ceiling by remember { mutableStateOf(initialCeiling) }
    var floor by remember { mutableStateOf(initialFloor) }

    var northMat by remember { mutableStateOf(initialNorthMat) }
    var southMat by remember { mutableStateOf(initialSouthMat) }
    var eastMat by remember { mutableStateOf(initialEastMat) }
    var westMat by remember { mutableStateOf(initialWestMat) }
    var ceilingMat by remember { mutableStateOf(initialCeilingMat) }
    var floorMat by remember { mutableStateOf(initialFloorMat) }

    val selectable = EnvironmentPresetStore.selectableMaterials
    val dropdownLabels = remember(defaultMaterial, selectable) {
        listOf("Theo mặc định (${defaultMaterial.displayNameVi})") + selectable.map { it.displayNameVi }
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text("Tường, Trần/Sàn & Vật liệu") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Hướng nào bỏ chọn sẽ để trống hoàn toàn. Mặt đang bật có thể chọn vật liệu riêng.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                BoundaryMaterialSection(
                    label = "Tường Bắc (Phía trước)",
                    checked = north,
                    onToggle = { north = !north },
                    selectedMaterial = northMat,
                    selectable = selectable,
                    dropdownLabels = dropdownLabels,
                    onMaterialChange = { northMat = it },
                )
                BoundaryMaterialSection(
                    label = "Tường Nam (Phía sau)",
                    checked = south,
                    onToggle = { south = !south },
                    selectedMaterial = southMat,
                    selectable = selectable,
                    dropdownLabels = dropdownLabels,
                    onMaterialChange = { southMat = it },
                )
                BoundaryMaterialSection(
                    label = "Tường Đông (Bên phải)",
                    checked = east,
                    onToggle = { east = !east },
                    selectedMaterial = eastMat,
                    selectable = selectable,
                    dropdownLabels = dropdownLabels,
                    onMaterialChange = { eastMat = it },
                )
                BoundaryMaterialSection(
                    label = "Tường Tây (Bên trái)",
                    checked = west,
                    onToggle = { west = !west },
                    selectedMaterial = westMat,
                    selectable = selectable,
                    dropdownLabels = dropdownLabels,
                    onMaterialChange = { westMat = it },
                )
                BoundaryMaterialSection(
                    label = "Trần (Bên trên)",
                    checked = ceiling,
                    onToggle = { ceiling = !ceiling },
                    selectedMaterial = ceilingMat,
                    selectable = selectable,
                    dropdownLabels = dropdownLabels,
                    onMaterialChange = { ceilingMat = it },
                )
                BoundaryMaterialSection(
                    label = "Sàn (Bên dưới)",
                    checked = floor,
                    onToggle = { floor = !floor },
                    selectedMaterial = floorMat,
                    selectable = selectable,
                    dropdownLabels = dropdownLabels,
                    onMaterialChange = { floorMat = it },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onConfirm(
                        north, south, east, west, ceiling, floor,
                        northMat, southMat, eastMat, westMat, ceilingMat, floorMat,
                    )
                },
            ) {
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

@Composable
private fun BoundaryMaterialSection(
    label: String,
    checked: Boolean,
    onToggle: () -> Unit,
    selectedMaterial: AcousticMaterialPreset?,
    selectable: List<AcousticMaterialPreset>,
    dropdownLabels: List<String>,
    onMaterialChange: (AcousticMaterialPreset?) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BoundaryToggleRow(
            label = label,
            checked = checked,
            onToggle = onToggle,
        )
        if (checked) {
            val selectedIdx = if (selectedMaterial == null) {
                0
            } else {
                val idx = selectable.indexOf(selectedMaterial)
                if (idx >= 0) idx + 1 else 0
            }
            CompactDropdown(
                label = "Vật liệu $label",
                values = dropdownLabels,
                selectedIndex = selectedIdx,
                onSelected = { idx ->
                    onMaterialChange(if (idx == 0) null else selectable[idx - 1])
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WallObstaclesDialog(
    roomDims: RoomDimensions,
    walls: List<WallObstacle>,
    onDismiss: () -> Unit,
    onWallsChange: (List<WallObstacle>) -> Unit,
) {
    var editingWall by remember { mutableStateOf<WallObstacle?>(null) }
    var isNewWall by remember { mutableStateOf(false) }
    var wallActionTarget by remember { mutableStateOf<WallObstacle?>(null) }
    var showTemplatesDialog by remember { mutableStateOf(false) }

    fun fmtM(v: Float): String {
        val r = round(v * 10f) / 10f
        return if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Vách ngăn nội thất (${walls.size}/32)") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = "Chạm vào vách để sửa · Nhấn giữ để nhân đôi hoặc xóa.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (walls.isEmpty()) {
                    Text(
                        text = "Chưa có vách ngăn nào bên trong phòng.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    walls.forEach { wall ->
                        val matName = wall.material.preset?.displayNameVi ?: "Tùy chỉnh"
                        val summary = "$matName · Rộng ${fmtM(wall.width)}m × Cao ${fmtM(wall.height)}m · X ${fmtM(wall.centerX)}, Y ${fmtM(wall.centerY)} · Xoay ${wall.yawDeg.toInt()}°"
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics(mergeDescendants = true) {}
                                .combinedClickable(
                                    onClickLabel = "Chỉnh sửa ${wall.label}",
                                    onLongClickLabel = "Nhân đôi hoặc xóa ${wall.label}",
                                    onClick = {
                                        isNewWall = false
                                        editingWall = wall
                                    },
                                    onLongClick = {
                                        wallActionTarget = wall
                                    },
                                ),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(text = wall.label, fontWeight = FontWeight.SemiBold)
                                Text(
                                    text = summary,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                if (walls.size < 32) {
                    OutlinedButton(
                        onClick = { showTemplatesDialog = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("+ Thêm mẫu nhanh")
                    }
                    FilledTonalButton(
                        onClick = {
                            isNewWall = true
                            val defaultH = (roomDims.heightZ * 0.85f).coerceIn(1.0f, roomDims.heightZ)
                            editingWall = WallObstacle(
                                id = "wall_${UUID.randomUUID().toString().take(8)}",
                                label = "Vách ngăn ${walls.size + 1}",
                                centerX = 0f,
                                centerY = 0f,
                                centerZ = defaultH * 0.5f,
                                width = (roomDims.widthX * 0.5f).coerceIn(0.5f, roomDims.widthX),
                                height = defaultH,
                                thickness = 0.2f,
                                yawDeg = 0f,
                                material = AcousticMaterialPreset.CONCRETE.toMaterial(),
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("+ Thêm vách ngăn")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Xong") }
        },
    )

    wallActionTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { wallActionTarget = null },
            title = { Text(target.label) },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            wallActionTarget = null
                            isNewWall = false
                            editingWall = target
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Chỉnh sửa") }
                    if (walls.size < 32) {
                        OutlinedButton(
                            onClick = {
                                wallActionTarget = null
                                val copyWall = target.copy(
                                    id = "wall_${UUID.randomUUID().toString().take(8)}",
                                    label = "${target.label} (bản sao)",
                                    centerY = (target.centerY + 0.5f).coerceAtMost(roomDims.lengthY * 0.45f),
                                ).clampedTo(roomDims)
                                onWallsChange(walls + copyWall)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Nhân đôi") }
                    }
                    OutlinedButton(
                        onClick = {
                            wallActionTarget = null
                            onWallsChange(walls.filterNot { it.id == target.id })
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Xóa vách này", color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { wallActionTarget = null }) { Text("Đóng") }
            },
        )
    }

    if (showTemplatesDialog) {
        AlertDialog(
            onDismissRequest = { showTemplatesDialog = false },
            title = { Text("Chọn mẫu vách ngăn nhanh") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = {
                            showTemplatesDialog = false
                            val wall = WallObstacle(
                                id = "wall_${UUID.randomUUID().toString().take(8)}",
                                label = "Vách chia đôi phòng",
                                centerX = 0f,
                                centerY = 0f,
                                centerZ = roomDims.heightZ * 0.5f,
                                width = (roomDims.widthX * 0.72f).coerceIn(0.6f, roomDims.widthX),
                                height = roomDims.heightZ,
                                thickness = 0.2f,
                                yawDeg = 0f,
                                material = AcousticMaterialPreset.BRICK.toMaterial(),
                            ).clampedTo(roomDims)
                            onWallsChange((walls + wall).take(32))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Vách gạch chia đôi giữa phòng") }

                    OutlinedButton(
                        onClick = {
                            showTemplatesDialog = false
                            val h = minOf(2.2f, roomDims.heightZ)
                            val wall = WallObstacle(
                                id = "wall_${UUID.randomUUID().toString().take(8)}",
                                label = "Tấm tiêu âm chắn trước",
                                centerX = 0f,
                                centerY = (roomDims.lengthY * 0.12f).coerceIn(0.5f, roomDims.lengthY * 0.4f),
                                centerZ = h * 0.5f,
                                width = (roomDims.widthX * 0.45f).coerceIn(0.6f, roomDims.widthX),
                                height = h,
                                thickness = 0.15f,
                                yawDeg = 0f,
                                material = AcousticMaterialPreset.ACOUSTIC_FOAM.toMaterial(),
                            ).clampedTo(roomDims)
                            onWallsChange((walls + wall).take(32))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Tấm mút tiêu âm chắn trước mặt") }

                    OutlinedButton(
                        onClick = {
                            showTemplatesDialog = false
                            val wall = WallObstacle(
                                id = "wall_${UUID.randomUUID().toString().take(8)}",
                                label = "Vách kính ngăn phòng",
                                centerX = 0f,
                                centerY = 0f,
                                centerZ = roomDims.heightZ * 0.5f,
                                width = (roomDims.lengthY * 0.65f).coerceIn(0.6f, maxOf(roomDims.widthX, roomDims.lengthY)),
                                height = roomDims.heightZ,
                                thickness = 0.1f,
                                yawDeg = 90f,
                                material = AcousticMaterialPreset.GLASS.toMaterial(),
                            ).clampedTo(roomDims)
                            onWallsChange((walls + wall).take(32))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Vách kính dọc chia trái–phải") }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showTemplatesDialog = false }) { Text("Đóng") }
            },
        )
    }

    editingWall?.let { initialWall ->
        WallObstacleEditorDialog(
            roomDims = roomDims,
            initial = initialWall,
            isNew = isNewWall,
            onDismiss = { editingWall = null },
            onSave = { saved ->
                editingWall = null
                val nextList = if (isNewWall) {
                    (walls + saved).take(32)
                } else {
                    walls.map { if (it.id == saved.id) saved else it }
                }
                onWallsChange(nextList)
            },
        )
    }
}

@Composable
private fun WallObstacleEditorDialog(
    roomDims: RoomDimensions,
    initial: WallObstacle,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (WallObstacle) -> Unit,
) {
    val initialBaseZ = (initial.centerZ - initial.height * 0.5f).coerceAtLeast(0f)
    var label by remember(initial) { mutableStateOf(initial.label) }
    var material by remember(initial) {
        mutableStateOf(initial.material.preset ?: AcousticMaterialPreset.CONCRETE)
    }
    var widthText by remember(initial) { mutableStateOf(initial.width.toString()) }
    var heightText by remember(initial) { mutableStateOf(initial.height.toString()) }
    var thicknessText by remember(initial) { mutableStateOf(initial.thickness.toString()) }
    var xText by remember(initial) { mutableStateOf(initial.centerX.toString()) }
    var yText by remember(initial) { mutableStateOf(initial.centerY.toString()) }
    var baseZText by remember(initial) { mutableStateOf((round(initialBaseZ * 100f) / 100f).toString()) }

    val yawPresets = listOf(
        0f to "Ngang Đông–Tây (0°)",
        90f to "Dọc Bắc–Nam (90°)",
        45f to "Chéo (45°)",
        -45f to "Chéo ngược (-45°)",
    )
    val initialYawPresetIdx = yawPresets.indexOfFirst { abs(it.first - initial.yawDeg) < 0.5f }
    var selectedYawMode by remember(initial) {
        mutableStateOf(if (initialYawPresetIdx >= 0) initialYawPresetIdx else yawPresets.size)
    }
    var customYawText by remember(initial) { mutableStateOf(initial.yawDeg.toInt().toString()) }

    val materialOptions = EnvironmentPresetStore.selectableMaterials

    fun parseFloat(raw: String, fallback: Float): Float =
        raw.trim().replace(',', '.').toFloatOrNull() ?: fallback

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (isNew) "Thêm vách ngăn" else "Sửa vách ngăn") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Tên vách ngăn") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Tên vách ngăn" },
                )
                CompactDropdown(
                    label = "Vật liệu vách",
                    values = materialOptions.map { it.displayNameVi },
                    selectedIndex = materialOptions.indexOf(material).coerceAtLeast(0),
                    onSelected = { idx -> material = materialOptions[idx] },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = widthText,
                    onValueChange = { widthText = it },
                    label = { Text("Chiều rộng vách (mét)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Chiều rộng vách tính bằng mét" },
                )
                OutlinedTextField(
                    value = heightText,
                    onValueChange = { heightText = it },
                    label = { Text("Chiều cao vách (mét)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Chiều cao vách tính bằng mét" },
                )
                OutlinedButton(
                    onClick = {
                        heightText = roomDims.heightZ.toString()
                        baseZText = "0"
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Đặt chiều cao chạm trần (${roomDims.heightZ}m)")
                }
                OutlinedTextField(
                    value = thicknessText,
                    onValueChange = { thicknessText = it },
                    label = { Text("Độ dày vách (mét)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Độ dày vách tính bằng mét" },
                )
                OutlinedTextField(
                    value = xText,
                    onValueChange = { xText = it },
                    label = { Text("Vị trí X (mét, âm là Tây, dương là Đông)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Vị trí tâm X tính bằng mét" },
                )
                OutlinedTextField(
                    value = yText,
                    onValueChange = { yText = it },
                    label = { Text("Vị trí Y (mét, âm là Nam, dương là Bắc)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Vị trí tâm Y tính bằng mét" },
                )
                OutlinedTextField(
                    value = baseZText,
                    onValueChange = { baseZText = it },
                    label = { Text("Độ cao đáy vách từ sàn (mét, 0 = sát sàn)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Độ cao đáy vách từ sàn tính bằng mét" },
                )
                CompactDropdown(
                    label = "Hướng đặt vách",
                    values = yawPresets.map { it.second } + "Góc xoay tùy chỉnh",
                    selectedIndex = selectedYawMode,
                    onSelected = { idx ->
                        selectedYawMode = idx
                        if (idx < yawPresets.size) {
                            customYawText = yawPresets[idx].first.toInt().toString()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (selectedYawMode == yawPresets.size) {
                    OutlinedTextField(
                        value = customYawText,
                        onValueChange = { customYawText = it },
                        label = { Text("Góc xoay (độ, -180 đến 180)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics { contentDescription = "Góc xoay vách tính bằng độ" },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val h = parseFloat(heightText, initial.height).coerceIn(0.2f, roomDims.heightZ)
                    val baseZ = parseFloat(baseZText, initialBaseZ).coerceIn(0f, (roomDims.heightZ - h).coerceAtLeast(0f))
                    val yaw = if (selectedYawMode < yawPresets.size) {
                        yawPresets[selectedYawMode].first
                    } else {
                        parseFloat(customYawText, initial.yawDeg)
                    }
                    val saved = WallObstacle(
                        id = initial.id,
                        label = label.trim().ifBlank { "Vách ngăn" },
                        centerX = parseFloat(xText, initial.centerX),
                        centerY = parseFloat(yText, initial.centerY),
                        centerZ = baseZ + h * 0.5f,
                        width = parseFloat(widthText, initial.width),
                        height = h,
                        thickness = parseFloat(thicknessText, initial.thickness),
                        yawDeg = yaw,
                        material = material.toMaterial(),
                    ).clampedTo(roomDims)
                    onSave(saved)
                },
            ) { Text("Lưu") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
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
