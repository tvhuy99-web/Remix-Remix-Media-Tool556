package com.aistudio.mediatool.core.spatial

import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Container check only; the native probe is required before a file is admitted. */
internal object SofaFileChecks {
    const val MIN_BYTES = 1024L
    const val MAX_BYTES = 64L * 1024 * 1024
    private val HDF5 = byteArrayOf(0x89.toByte(), 0x48, 0x44, 0x46, 0x0d, 0x0a, 0x1a, 0x0a)

    fun requireSize(bytes: Long) {
        require(bytes in MIN_BYTES..MAX_BYTES) { "Tệp SOFA phải có kích thước từ 1 KiB đến 64 MiB." }
    }

    fun requireContainer(file: File) {
        require(file.isFile) { "Không tìm thấy tệp SOFA." }
        requireSize(file.length())
        RandomAccessFile(file, "r").use { reader ->
            val magic = ByteArray(HDF5.size)
            // HDF5 may have a user block of 512, 1024, ... bytes.
            var offset = 0L
            while (offset <= reader.length() - magic.size) {
                reader.seek(offset)
                reader.readFully(magic)
                if (magic.contentEquals(HDF5)) return
                offset = if (offset == 0L) 512L else offset * 2
            }
        }
        throw IllegalArgumentException("Tệp không có chữ ký HDF5 của định dạng SOFA.")
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { stream ->
            val buf = ByteArray(128 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                if (n > 0) digest.update(buf, 0, n)
            }
        }
        return digest.digest().toHex()
    }

    fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xff) }
    fun isId(value: String): Boolean = value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
}
