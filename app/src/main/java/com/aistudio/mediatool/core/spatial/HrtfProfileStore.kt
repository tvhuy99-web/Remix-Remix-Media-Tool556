package com.aistudio.mediatool.core.spatial

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** A saved listening result, not an individually measured HRIR or hearing test. */
internal data class HrtfProfile(
    val id: String,
    val name: String,
    val headphoneType: Int,
    val headphoneName: String,
    val createdAt: Long,
    val calibratedAt: Long,
    val protocol: Int,
    val referenceId: String?,
    val finalistId: String?,
    val recommended: Boolean,
    val referenceScore: HrtfCalibrationScoring.Summary,
    val finalistScore: HrtfCalibrationScoring.Summary,
    val pairedWins: Int,
    val answered: Int,
) {
    val sofaId: String? get() = if (recommended) finalistId else referenceId
    val score: HrtfCalibrationScoring.Summary get() = if (recommended) finalistScore else referenceScore

    /** Device type/name are only hints, never a stable identity or auto-switch trigger. */
    fun matches(route: HrtfTrialPlayer.RouteSnapshot?): Boolean =
        route != null && headphoneType == route.type && headphoneName.isNotBlank() &&
            headphoneName.equals(route.productName, ignoreCase = true)

    init {
        require(id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
        require(name.isNotBlank() && name.length <= 80 && headphoneName.length <= 100)
        require(headphoneType > 0 && createdAt > 0L && calibratedAt >= createdAt && protocol > 0)
        require(referenceId == null || SofaFileChecks.isId(referenceId))
        require(finalistId == null || SofaFileChecks.isId(finalistId))
        require(referenceId != finalistId && pairedWins in 0..6 && answered in 28..64)
        for (s in listOf(referenceScore, finalistScore)) {
            require(s.trials == 6 && s.angularError in 0.0..180.000001 &&
                s.elevationError in 0.0..180.0 && s.externalization in 1.0..5.0 &&
                s.naturalness in 1.0..5.0 && s.score in 0.0..1.000001 &&
                (s.frontBackAccuracy == null || s.frontBackAccuracy in 0.0..1.0))
        }
    }

    companion object {
        fun fromResult(name: String, route: HrtfTrialPlayer.RouteSnapshot,
                       result: HrtfCalibrationSession.Result, previous: HrtfProfile? = null,
                       now: Long = System.currentTimeMillis(), newId: String = UUID.randomUUID().toString()): HrtfProfile = HrtfProfile(
            id = previous?.id ?: newId,
            name = name.trim(),
            headphoneType = route.type,
            headphoneName = route.productName.take(100),
            createdAt = previous?.createdAt ?: now,
            calibratedAt = maxOf(now, previous?.createdAt ?: now),
            protocol = HrtfCalibrationScoring.VERSION,
            referenceId = result.reference,
            finalistId = result.finalist,
            recommended = result.decision.recommend,
            referenceScore = result.referenceScore,
            finalistScore = result.finalistScore,
            pairedWins = result.decision.pairedWins,
            answered = result.answered,
        )
    }
}

internal data class HrtfProfileSnapshot(val profiles: List<HrtfProfile> = emptyList(), val selectedId: String? = null)

/**
 * Local no-backup storage. The selected ID is a UI preference, not an assertion
 * that a native HRTF has loaded. A profile stores content IDs, never mutable paths.
 * Deleting a profile never deletes SOFA or modifies the actual DSP configuration.
 */
internal class HrtfProfileStore internal constructor(
    private val file: File,
    private val sofaDirectory: File? = null,
) {
    constructor(context: Context) : this(
        File(context.applicationContext.noBackupFilesDir, "hrtf_profiles_v1.json"),
        File(context.applicationContext.filesDir, "hrtf_library_v1"),
    )
    private companion object {
        val mutex = Mutex()
        const val MAX_PROFILES = 64
        const val MAX_BYTES = 256 * 1024
    }

    suspend fun load(): HrtfProfileSnapshot = withSnapshot { it }

    /** A read/check/action transaction used by the library's deletion guard. */
    internal suspend fun <T> withSnapshot(action: (HrtfProfileSnapshot) -> T): T =
        withContext(Dispatchers.IO) { mutex.withLock { action(read()) } }

    suspend fun save(profile: HrtfProfile, replacing: Boolean = false, select: Boolean = false): HrtfProfileSnapshot =
        change { state ->
            val existing = state.profiles.firstOrNull { it.id == profile.id }
            val exists = existing != null
            // A cancellation may arrive after AtomicFile committed. Repeating the
            // same draft is idempotent (name may be corrected), not a duplicate.
            val sameDraft = existing?.copy(name = profile.name) == profile
            require(if (replacing) exists else !exists || sameDraft) { "Hồ sơ đã thay đổi. Hãy mở lại danh sách." }
            require(exists || state.profiles.size < MAX_PROFILES) { "Đã đạt giới hạn 64 hồ sơ." }
            // The deletion guard holds this same mutex. Validate both references
            // before writing, including a challenger that was not recommended.
            sofaDirectory?.let { dir ->
                listOfNotNull(profile.referenceId, profile.finalistId).distinct().forEach { id ->
                    val sofa = File(dir, "$id.sofa")
                    require(sofa.isFile) { "SOFA không còn khả dụng; hãy hiệu chuẩn lại." }
                    HrtfSelection.requireUsable(sofa.absolutePath)
                }
            }
            // Recalibration does not silently change the current selection.
            state.copy(profiles = (state.profiles.filterNot { it.id == profile.id } + profile)
                .sortedByDescending { it.calibratedAt },
                selectedId = if (select) profile.id else state.selectedId.takeUnless { it == profile.id })
        }

    suspend fun rename(id: String, name: String): HrtfProfileSnapshot = change { state ->
        require(state.profiles.any { it.id == id }) { "Không tìm thấy hồ sơ." }
        state.copy(profiles = state.profiles.map { if (it.id == id) it.copy(name = name.trim()) else it })
    }

    suspend fun delete(id: String): HrtfProfileSnapshot = change { state ->
        state.copy(profiles = state.profiles.filterNot { it.id == id },
            selectedId = state.selectedId.takeUnless { it == id })
    }

    suspend fun select(id: String?): HrtfProfileSnapshot = change { state ->
        require(id == null || state.profiles.any { it.id == id }) { "Không tìm thấy hồ sơ." }
        state.copy(selectedId = id)
    }

    private suspend fun change(block: (HrtfProfileSnapshot) -> HrtfProfileSnapshot): HrtfProfileSnapshot =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val state = block(read())
                write(state)
                state
            }
        }

    private fun read(): HrtfProfileSnapshot {
        val raw = try {
            AtomicFile(file).openRead().use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(output.size() + n <= MAX_BYTES) { "Tệp hồ sơ vượt giới hạn." }
                    output.write(buffer, 0, n)
                }
                output.toByteArray()
            }
        } catch (e: FileNotFoundException) {
            if (file.exists() || File(file.path + ".bak").exists()) throw e
            return HrtfProfileSnapshot()
        }
        val root = JSONObject(String(raw, Charsets.UTF_8))
        require(root.getInt("schema") == 1) { "Phiên bản hồ sơ không được hỗ trợ." }
        val list = root.getJSONArray("profiles")
        require(list.length() <= MAX_PROFILES)
        val profiles = (0 until list.length()).map { decode(list.getJSONObject(it)) }
        require(profiles.map { it.id }.distinct().size == profiles.size)
        val selected = root.nullableString("selectedId")
        return HrtfProfileSnapshot(profiles, selected?.takeIf { id -> profiles.any { it.id == id } })
    }

    private fun write(state: HrtfProfileSnapshot) {
        val json = JSONObject().put("schema", 1)
            .put("selectedId", state.selectedId ?: JSONObject.NULL)
            .put("profiles", JSONArray().apply { state.profiles.forEach { put(encode(it)) } })
        val data = json.toString().toByteArray(Charsets.UTF_8)
        require(data.size <= MAX_BYTES)
        val parent = checkNotNull(file.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try { out.write(data); atomic.finishWrite(out) }
        catch (e: Throwable) { atomic.failWrite(out); throw e }
    }

    private fun JSONObject.nullableString(key: String): String? =
        if (isNull(key)) null else getString(key)

    private fun encode(p: HrtfProfile) = JSONObject()
        .put("id", p.id).put("name", p.name).put("headphoneType", p.headphoneType)
        .put("headphoneName", p.headphoneName).put("createdAt", p.createdAt)
        .put("calibratedAt", p.calibratedAt).put("protocol", p.protocol)
        .put("referenceId", p.referenceId ?: JSONObject.NULL)
        .put("finalistId", p.finalistId ?: JSONObject.NULL)
        .put("recommended", p.recommended).put("pairedWins", p.pairedWins).put("answered", p.answered)
        .put("referenceScore", encodeScore(p.referenceScore)).put("finalistScore", encodeScore(p.finalistScore))

    private fun decode(j: JSONObject) = HrtfProfile(
        j.getString("id"), j.getString("name"), j.getInt("headphoneType"), j.getString("headphoneName"),
        j.getLong("createdAt"), j.getLong("calibratedAt"), j.getInt("protocol"),
        j.nullableString("referenceId"), j.nullableString("finalistId"), j.getBoolean("recommended"),
        decodeScore(j.getJSONObject("referenceScore")), decodeScore(j.getJSONObject("finalistScore")),
        j.getInt("pairedWins"), j.getInt("answered"),
    )

    private fun encodeScore(s: HrtfCalibrationScoring.Summary) = JSONObject()
        .put("trials", s.trials).put("angularError", s.angularError)
        .put("frontBackAccuracy", s.frontBackAccuracy ?: JSONObject.NULL)
        .put("elevationError", s.elevationError).put("externalization", s.externalization)
        .put("naturalness", s.naturalness).put("score", s.score)

    private fun decodeScore(j: JSONObject) = HrtfCalibrationScoring.Summary(
        j.getInt("trials"), j.getDouble("angularError"),
        if (j.isNull("frontBackAccuracy")) null else j.getDouble("frontBackAccuracy"),
        j.getDouble("elevationError"), j.getDouble("externalization"), j.getDouble("naturalness"), j.getDouble("score"),
    )
}
