package com.aistudio.mediatool.core.spatial

import android.content.Context
import com.aistudio.mediatool.core.MediaCachePins
import android.net.Uri
import android.system.Os
import android.util.AtomicFile
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.SpatialStorageBudget
import com.aistudio.mediatool.core.spatial.SofaFileChecks.toHex
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class HrtfLibraryEntry(
    val id: String,
    val name: String,
    val path: String,
    val bytes: Long,
    val importedAt: Long,
    val validatorVersion: Int,
    val catalogId: String? = null,
    val sourceUrl: String? = null,
    val license: String? = null,
    val attribution: String? = null,
)

/**
 * Persistent content-addressed SOFA library. The original HRIR bytes are never
 * normalized, truncated or rewritten. Existing paths are immutable, including
 * after the user selects another HRTF. No automatic deletion of referenced files.
 */
internal class HrtfLibrary(
    context: Context,
    private val dir: File = File(context.applicationContext.filesDir, "hrtf_library_v1"),
    private val profiles: HrtfProfileStore = HrtfProfileStore(context),
    private val activePath: () -> String? = { SoundstagePreferences.load(context.applicationContext).customSofaPath },
) {
    private val app = context.applicationContext
    private companion object {
        val mutex = Mutex()
        const val MAX_LIBRARY_BYTES = 512L * 1024 * 1024
        const val MAX_ENTRIES = 64
        const val MAX_REDIRECTS = 2
    }

    private fun dataFile(id: String): File {
        require(SofaFileChecks.isId(id))
        return File(dir, "$id.sofa")
    }
    private fun recordFile(id: String) = AtomicFile(File(dir, "$id.json"))
    private fun prepareDir() {
        check(dir.isDirectory || dir.mkdirs()) { "Không tạo được thư viện HRTF." }
        // Imports are serialized in this process; stale incomplete transfers can be removed.
        val cutoff = System.currentTimeMillis() - 24L * 60 * 60 * 1000
        dir.listFiles()?.filter { it.name.endsWith(".part") && it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    private fun read(id: String): HrtfLibraryEntry? = runCatching {
        require(SofaFileChecks.isId(id))
        val json = JSONObject(String(recordFile(id).readFully(), Charsets.UTF_8))
        val file = dataFile(id)
        require(json.getString("id") == id && file.isFile && file.length() == json.getLong("bytes"))
        SofaFileChecks.requireSize(file.length())
        fun optional(key: String) = json.optString(key).takeIf { it.isNotBlank() && it != "null" }
        HrtfLibraryEntry(
            id, json.getString("name"), file.absolutePath, file.length(),
            json.getLong("importedAt"), json.optInt("validatorVersion", 0),
            optional("catalogId"), optional("sourceUrl"), optional("license"), optional("attribution"),
        )
    }.getOrNull()

    /** Verify the content address, never trust the filename or length alone. */
    private fun bytesMatch(file: File, id: String): Boolean = runCatching {
        SofaFileChecks.requireContainer(file)
        SofaFileChecks.sha256(file) == id
    }.getOrDefault(false)

    private fun listLocked(): List<HrtfLibraryEntry> =
        dir.listFiles().orEmpty().filter { it.name.endsWith(".json") && SofaFileChecks.isId(it.nameWithoutExtension) }
            .mapNotNull { read(it.nameWithoutExtension) }
            .sortedByDescending { it.importedAt }

    suspend fun list(): List<HrtfLibraryEntry> = withContext(Dispatchers.IO) {
        mutex.withLock { prepareDir(); listLocked() }
    }

    private fun write(entry: HrtfLibraryEntry) {
        val json = JSONObject()
            .put("id", entry.id).put("name", entry.name).put("bytes", entry.bytes)
            .put("importedAt", entry.importedAt).put("validatorVersion", entry.validatorVersion)
            .put("catalogId", entry.catalogId).put("sourceUrl", entry.sourceUrl)
            .put("license", entry.license).put("attribution", entry.attribution)
        val atomic = recordFile(entry.id)
        val out = atomic.startWrite()
        try {
            out.write(json.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (error: Throwable) {
            atomic.failWrite(out)
            throw error
        }
    }

    suspend fun importUri(uri: Uri, onProgress: (Long) -> Unit = {}): HrtfLibraryEntry =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val name = DocumentUtils.displayName(app, uri)
                val size = SpatialStorageBudget.uriBytes(app, uri)
                size?.let(SofaFileChecks::requireSize)
                app.contentResolver.openInputStream(uri)?.use {
                    ingest(it, name, size, null, onProgress)
                } ?: error("Không mở được tệp SOFA.")
            }
        }

    suspend fun importLegacy(file: File, onProgress: (Long) -> Unit = {}): HrtfLibraryEntry =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                SofaFileChecks.requireContainer(file)
                file.inputStream().use { ingest(it, file.name, file.length(), null, onProgress) }
            }
        }

    /** Open an HTTPS connection following at most MAX_REDIRECTS strictly within the same host. */
    private fun openSameHostHttps(initialUrl: URL): HttpURLConnection {
        val allowedHost = initialUrl.host.lowercase()
        var current = initialUrl
        repeat(MAX_REDIRECTS + 1) { hop ->
            require(current.protocol.equals("https", ignoreCase = true) && current.host.lowercase() == allowedHost) {
                "Chuyển hướng tải HRTF không hợp lệ."
            }
            val connection = current.openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 20_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept-Encoding", "identity")
            val code = connection.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                require(hop < MAX_REDIRECTS && !location.isNullOrBlank()) {
                    "Máy chủ HRTF chuyển hướng quá nhiều lần (HTTP $code)."
                }
                current = URL(current, location)
                return@repeat
            }
            if (code != 200) {
                connection.disconnect()
                throw IllegalArgumentException("Máy chủ HRTF trả HTTP $code.")
            }
            return connection
        }
        error("Không kết nối được tới máy chủ HRTF.")
    }

    /** HTTPS from the fixed catalog only. No silent replacement or auto-selection. */
    suspend fun download(candidate: HrtfCatalog.Candidate, onProgress: (Long) -> Unit = {}): HrtfLibraryEntry =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                require(candidate in HrtfCatalog.candidates)
                prepareDir()
                listLocked().firstOrNull { it.catalogId == candidate.id && bytesMatch(dataFile(it.id), it.id) }
                    ?.let { return@withLock verifyLocked(it.id) }
                val connection = openSameHostHttps(URL(candidate.url))
                try {
                    val size = connection.contentLengthLong.takeIf { it >= 0L }
                    size?.let(SofaFileChecks::requireSize)
                    connection.inputStream.use {
                        ingest(it, "SADIE II — ${candidate.name}", size, candidate, onProgress)
                    }
                } finally { connection.disconnect() }
            }
        }

    /**
     * Fail closed on unreadable profiles. Hold their storage lock across the
     * check and deletion, so a concurrent save cannot create a dangling reference.
     * Never acquire the library lock from inside the profile-store lock.
     */
    suspend fun delete(id: String, currentPath: String? = null): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            require(SofaFileChecks.isId(id))
            prepareDir()
            val data = dataFile(id)
            profiles.withSnapshot { snapshot ->
                require(snapshot.profiles.none { id == it.referenceId || id == it.finalistId }) {
                    "Không thể xóa HRTF còn được hồ sơ tham chiếu."
                }
                require(listOf(currentPath, activePath()).none { path ->
                    HrtfSelection.isFile(path) && File(checkNotNull(path)).canonicalFile == data.canonicalFile
                }) { "Không thể xóa HRTF đang được chọn." }
                check(!MediaCachePins.isPinned(data)) { "HRTF đang được engine sử dụng." }
                check(!data.exists() || MediaCachePins.deleteIfUnpinned(data)) { "Không thể xóa tệp SOFA." }
                recordFile(id).delete()
                true
            }
        }
    }

    private suspend fun ingest(
        input: InputStream, name: String, expectedBytes: Long?, candidate: HrtfCatalog.Candidate?,
        onProgress: (Long) -> Unit,
    ): HrtfLibraryEntry {
        prepareDir()
        SpatialStorageBudget.requireFree(dir, expectedBytes ?: SofaFileChecks.MAX_BYTES, "nạp HRTF")
        val part = File(dir, "${UUID.randomUUID()}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        try {
            val buffer = ByteArray(128 * 1024)
            part.outputStream().buffered().use { output ->
                var nextDiskCheck = 8L * 1024 * 1024
                var nextProgress = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    count += n
                    require(count <= SofaFileChecks.MAX_BYTES) { "Tệp SOFA vượt giới hạn 64 MiB." }
                    digest.update(buffer, 0, n)
                    output.write(buffer, 0, n)
                    if (count >= nextProgress) { onProgress(count); nextProgress = count + 256 * 1024 }
                    if (count >= nextDiskCheck) {
                        output.flush()
                        SpatialStorageBudget.requireFree(dir)
                        nextDiskCheck = count + 8L * 1024 * 1024
                    }
                }
            }
            require(expectedBytes == null || count == expectedBytes) { "Tệp SOFA tải chưa đầy đủ." }
            SofaFileChecks.requireContainer(part)
            val id = digest.digest().toHex()
            val existing = read(id)
            if (existing != null && bytesMatch(dataFile(id), id)) {
                val verified = verifyLocked(id)
                // Attach provenance only when the same bytes came directly from the catalog.
                return if (candidate != null && verified.catalogId == null) verified.copy(
                    catalogId = candidate.id, sourceUrl = candidate.url,
                    license = HrtfCatalog.LICENSE, attribution = HrtfCatalog.CREDIT,
                ).also(::write) else verified
            }
            val entries = listLocked()
            require(existing != null || entries.size < MAX_ENTRIES) { "Thư viện đã đạt giới hạn 64 HRTF." }
            val storedBytes = dir.listFiles().orEmpty().filter { it.name.endsWith(".sofa") }.sumOf { it.length() }
            val destination = dataFile(id)
            require(storedBytes - (if (destination.exists()) destination.length() else 0L) + count <= MAX_LIBRARY_BYTES) {
                "Thư viện đã đạt ngân sách 512 MiB; hãy xóa bớt HRTF không dùng trong Chi tiết."
            }
            // Validate the staged immutable bytes before publishing the profile.
            SofaNativeProbe.validate(app, part)
            currentCoroutineContext().ensureActive()
            // Only validated bytes whose SHA equals this immutable content ID
            // may replace a corrupt file. POSIX rename is atomic in this directory;
            // old open descriptors remain valid. A different dataset gets a new ID.
            if (!bytesMatch(destination, id)) Os.rename(part.absolutePath, destination.absolutePath)
            val display = existing?.name ?: name.trim().removeSuffix(".sofa").take(120).ifBlank { "HRTF ${id.take(8)}" }
            val entry = HrtfLibraryEntry(
                id, display, destination.absolutePath, count, existing?.importedAt ?: System.currentTimeMillis(), SofaNativeProbe.VERSION,
                candidate?.id ?: existing?.catalogId, candidate?.url ?: existing?.sourceUrl,
                candidate?.let { HrtfCatalog.LICENSE } ?: existing?.license,
                candidate?.let { HrtfCatalog.CREDIT } ?: existing?.attribution,
            )
            write(entry)
            return entry
        } finally { part.delete() }
    }

    suspend fun verifyForUse(id: String): HrtfLibraryEntry = withContext(Dispatchers.IO) {
        mutex.withLock { verifyLocked(id) }
    }

    private suspend fun verifyLocked(id: String): HrtfLibraryEntry {
        val entry = read(id) ?: error("HRTF không còn trong thư viện.")
        val file = dataFile(id)
        SofaFileChecks.requireContainer(file)
        require(SofaFileChecks.sha256(file) == id) { "SHA-256 của HRTF không khớp; không áp dụng tệp bị thay đổi." }
        if (entry.validatorVersion != SofaNativeProbe.VERSION) {
            SofaNativeProbe.validate(app, file)
            currentCoroutineContext().ensureActive()
            return entry.copy(validatorVersion = SofaNativeProbe.VERSION).also(::write)
        }
        return entry
    }
}
