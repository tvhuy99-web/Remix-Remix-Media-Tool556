package com.aistudio.mediatool.core.ml

import com.aistudio.mediatool.core.MediaCachePins
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.pow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One auto-separation only. The collector owns this lease, including cancellation in flowOn. */
class SpatialStemPcm internal constructor(cache: File) : Closeable {
    private val dir = File(cache, "soundstage_multilayer_${UUID.randomUUID()}")
    internal val reference = File(dir, "mix.f32")
    internal var sampleRate = 0
        private set

    init {
        check(dir.mkdir())
        MediaCachePins.pin(dir)
    }

    internal suspend fun take(
        mix: File, stems: Map<String, File>, rate: Int, channels: Int,
        sharedGainDb: Double, trimFrames: Int = 0,
    ): SeparationState.Success {
        check(sampleRate == 0 && rate in 8_000..192_000 && channels == 2)
        val bytes = mix.length()
        require(bytes > 0 && bytes % 8 == 0L && trimFrames >= 0)
        require(sharedGainDb.isFinite() && sharedGainDb <= 0.0)
        val gain = 10.0.pow(sharedGainDb / 20.0).toFloat()
        val scratch = ByteArray(128 * 1024)
        val context = currentCoroutineContext()
        fun move(name: String, source: File, trim: Long): File {
            context.ensureActive()
            val target = File(dir, "$name.f32")
            check(source.length() == bytes + trim * 2 && source.renameTo(target)) {
                "Không chuyển được dữ liệu PCM của lớp $name."
            }
            if (trim == 0L && gain == 1f) return target
            // Compact leftwards in place. Always read the entire block before overwriting it.
            val floats = ByteBuffer.wrap(scratch).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            RandomAccessFile(target, "rw").use { file ->
                var pos = 0L
                while (pos < bytes) {
                    context.ensureActive()
                    val n = minOf(scratch.size.toLong(), bytes - pos).toInt()
                    file.seek(pos + trim)
                    file.readFully(scratch, 0, n)
                    if (gain != 1f) for (i in 0 until n / 4) floats.put(i, floats[i] * gain)
                    file.seek(pos)
                    file.write(scratch, 0, n)
                    pos += n
                }
                file.setLength(bytes)
            }
            return target
        }
        // Apply identical headroom to the reference and stems so gain alone cannot fail the null test.
        move("mix", mix, 0L)
        val files = stems.mapValues { (key, file) -> move(key, file, trimFrames * 8L) }
        sampleRate = rate
        return SeparationState.Success(files.getValue("vocals"), files.getValue("music"),
            files["drums"], files["bass"], files["other"])
    }

    internal fun adopt(source: File, target: File) {
        check(source.parentFile == dir && source.length() == reference.length() && source.renameTo(target))
    }

    override fun close() {
        try { MediaCachePins.deleteWhenUnused(dir, recursively = true) }
        finally { MediaCachePins.unpin(dir) }
    }
}
