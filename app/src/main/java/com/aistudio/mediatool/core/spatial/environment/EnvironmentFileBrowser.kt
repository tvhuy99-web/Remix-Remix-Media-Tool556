package com.aistudio.mediatool.core.spatial.environment

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.text.Collator
import java.util.Locale

/**
 * Play-Store-compliant internal audio folder & file browser using Android's standard
 * `READ_MEDIA_AUDIO` (API 33+) / `READ_EXTERNAL_STORAGE` (API <= 32) + `MediaStore.Audio.Media`.
 *
 * Groups all audio files on the device into browsable folders (e.g., Download, Music, Recordings)
 * so users in Mode #5 (`Môi trường 3D`) can browse folders and pick songs 100% eyes-free with
 * built-in TTS + 1-finger gestures, without ever toggling TalkBack on/off or requiring
 * `MANAGE_EXTERNAL_STORAGE`.
 */
object EnvironmentFileBrowser {

    private const val PREFS_NAME = "mediatool_env_file_browser"
    private const val KEY_LAST_FOLDER = "last_folder"

    data class Entry(
        val id: String,
        val displayName: String,
        val isFolder: Boolean,
        val isParent: Boolean = false,
        val folderKey: String? = null,
        val contentUri: Uri? = null,
        val modifiedSec: Long = 0L,
    )

    fun requiredAudioPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    fun hasAudioStoragePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, requiredAudioPermission()) == PackageManager.PERMISSION_GRANTED

    fun loadLastFolder(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_FOLDER, null)
            ?.takeIf(String::isNotBlank)

    fun saveLastFolder(context: Context, folderKey: String?) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .apply {
                if (folderKey.isNullOrBlank()) remove(KEY_LAST_FOLDER)
                else putString(KEY_LAST_FOLDER, folderKey)
            }
            .apply()
    }

    /**
     * Lists either:
     * - Root (`folderKey == null`): all folders on device that contain audio files (sorted A-Z in Vietnamese),
     *   plus a top shortcut `"Tất cả âm thanh mới nhất"`.
     * - Inside a folder (`folderKey != null`): `"Thư mục cha"` at index 0, followed by all audio files in that
     *   folder sorted newest-first.
     */
    fun listEntries(context: Context, folderKey: String?): Pair<String, List<Entry>> {
        val allAudio = queryAllAudioFiles(context)
        val collator = Collator.getInstance(Locale("vi", "VN")).apply {
            strength = Collator.PRIMARY
        }

        if (folderKey == null) {
            saveLastFolder(context, null)
            val grouped = allAudio.groupBy { it.folderName }
            val folderEntries = grouped.keys
                .sortedWith { a, b ->
                    val cmp = collator.compare(a, b)
                    if (cmp != 0) cmp else a.compareTo(b, ignoreCase = true)
                }
                .map { name ->
                    val count = grouped[name]?.size ?: 0
                    Entry(
                        id = "folder:$name",
                        displayName = "$name ($count)",
                        isFolder = true,
                        folderKey = name,
                    )
                }
            val result = ArrayList<Entry>(folderEntries.size + 1)
            if (allAudio.isNotEmpty()) {
                result.add(
                    Entry(
                        id = "folder:__ALL__",
                        displayName = "Tất cả âm thanh (${allAudio.size})",
                        isFolder = true,
                        folderKey = "__ALL__",
                    ),
                )
            }
            result.addAll(folderEntries)
            return "Thư mục âm thanh" to result
        }

        saveLastFolder(context, folderKey)
        val filtered = if (folderKey == "__ALL__") {
            allAudio
        } else {
            allAudio.filter { it.folderName == folderKey }
        }
        val title = if (folderKey == "__ALL__") "Tất cả âm thanh" else folderKey
        val entries = ArrayList<Entry>(filtered.size + 1)
        entries.add(
            Entry(
                id = "parent",
                displayName = "Thư mục cha",
                isFolder = true,
                isParent = true,
                folderKey = null,
            ),
        )
        filtered.forEach { item ->
            entries.add(
                Entry(
                    id = item.uri.toString(),
                    displayName = item.displayName,
                    isFolder = false,
                    contentUri = item.uri,
                    modifiedSec = item.modifiedSec,
                ),
            )
        }
        return title to entries
    }

    private data class QueriedAudio(
        val uri: Uri,
        val displayName: String,
        val folderName: String,
        val modifiedSec: Long,
    )

    private fun queryAllAudioFiles(context: Context): List<QueriedAudio> {
        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            add(MediaStore.Audio.Media.DATE_MODIFIED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            } else {
                @Suppress("DEPRECATION")
                add(MediaStore.Audio.Media.DATA)
            }
        }.toTypedArray()

        val result = ArrayList<QueriedAudio>()
        runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val modCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                val bucketCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
                } else {
                    -1
                }
                val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                } else {
                    -1
                }
                val dataCol = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    @Suppress("DEPRECATION")
                    cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
                } else {
                    -1
                }

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol)?.takeIf(String::isNotBlank) ?: continue
                    val mod = cursor.getLong(modCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)

                    val folder = when {
                        bucketCol >= 0 -> cursor.getString(bucketCol)?.takeIf(String::isNotBlank)
                            ?: (if (relCol >= 0) cursor.getString(relCol)?.trim('/')?.substringAfterLast('/') else null)
                        dataCol >= 0 -> cursor.getString(dataCol)?.substringBeforeLast('/')?.substringAfterLast('/')
                        else -> null
                    }.orEmpty().ifBlank { "Bộ nhớ trong" }

                    result.add(QueriedAudio(uri = uri, displayName = name, folderName = folder, modifiedSec = mod))
                }
            }
        }
        return result
    }
}
