package com.aistudio.mediatool.core.spatial

import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Single producer, single playback consumer. Only the worker touches the files.
 * Eight preallocated planar-by-object blocks (192 KiB at 6 x 512 stereo).
 * Never drop audio: if storage stalls beyond the window, block rather than inserting silence.
 */
internal class PcmReadAhead(
    private val files: List<File>,
    private val frames: LongArray,
    private val rate: Int,
    private val block: Int,
    private val totalFrames: Long,
) : Closeable {
    private companion object {
        const val BYTES_PER_FRAME = 8
        const val DEPTH = 8
    }

    private val lock = Object()
    private val ring = Array(DEPTH) { FloatArray(files.size * block * 2) }
    private var head = 0
    private var ready = 0
    private var next = 0L
    private var loops = -1
    private var epoch = 0L
    private var closed = false
    private var failure: Throwable? = null

    init {
        require(files.size in 1..6 && files.size == frames.size && frames.all { it > 0 })
        require(block > 0 && totalFrames == frames.maxOrNull())
    }

    private val worker = Thread({ produce() }, "SpatialPcmReadAhead").apply { start() }

    fun read(frame: Long, loopMask: Int, destination: FloatArray) {
        require(frame in 0 until totalFrames && destination.size == ring[0].size)
        synchronized(lock) {
            if (frame != next || loops != loopMask) {
                // Seek, restart or loop change. Discard even a fill currently in progress.
                epoch++
                head = 0
                ready = 0
                next = frame
                loops = loopMask
                lock.notifyAll()
            }
            while (ready == 0 && failure == null && !closed) lock.wait()
            failure?.let { throw IllegalStateException("Không đọc được bộ đệm PCM.", it) }
            check(!closed)
            ring[head].copyInto(destination)
            head = (head + 1) % DEPTH
            ready--
            next += block
            lock.notifyAll()
        }
    }

    private fun produce() {
        val readers = mutableListOf<BufferedStereoPcmReader>()
        try {
            files.forEachIndexed { i, file ->
                val reader = BufferedStereoPcmReader(RandomAccessFile(file, "r"))
                readers += reader
                check(file.length() == Math.multiplyExact(frames[i], BYTES_PER_FRAME.toLong()))
            }
            val seams = readers.mapIndexed { i, reader ->
                val n = minOf(frames[i], 2L).toInt()
                val a = FloatArray(n * 2)
                val b = FloatArray(n * 2)
                check(reader.readFrames(a, 0, n) == n)
                reader.seekFrame(frames[i] - n)
                check(reader.readFrames(b, 0, n) == n)
                SpatialLoopSeam(frames[i], rate, a, b)
            }
            while (true) {
                val start: Long
                val mask: Int
                val generation: Long
                val dst: FloatArray
                synchronized(lock) {
                    while (!closed && (loops < 0 || ready == DEPTH || next + ready * block >= totalFrames)) {
                        lock.wait()
                    }
                    if (closed) return
                    start = next + ready * block
                    mask = loops
                    generation = epoch
                    dst = ring[(head + ready) % DEPTH]
                }
                dst.fill(0f)
                val n = minOf(block.toLong(), totalFrames - start).toInt()
                for (obj in readers.indices) {
                    readTrackBlock(readers[obj], seams[obj], frames[obj], start, n,
                        (mask and (1 shl obj)) != 0, dst, obj * block * 2)
                }
                synchronized(lock) {
                    if (generation == epoch) ready++
                    lock.notifyAll()
                }
            }
        } catch (e: Throwable) {
            synchronized(lock) {
                failure = e
                lock.notifyAll()
            }
        } finally {
            readers.forEach { runCatching { it.close() } }
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
        var interrupted = false
        while (worker.isAlive) {
            try { worker.join() } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private class BufferedStereoPcmReader(private val raf: RandomAccessFile) {
        private val buffer = ByteArray(65536) // 64 KB = 8,192 stereo float32 frames
        private val byteBuf = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
        private var bufPos = 0
        private var bufLimit = 0
        private var nextFramePos = 0L

        fun seekFrame(frame: Long) {
            if (frame == nextFramePos) return
            bufPos = 0
            bufLimit = 0
            raf.seek(frame * BYTES_PER_FRAME)
            nextFramePos = frame
        }

        fun readFrames(dstFlat: FloatArray, dstFloatOffset: Int, maxFrames: Int): Int {
            var totalRead = 0
            while (totalRead < maxFrames) {
                val availBytes = bufLimit - bufPos
                if (availBytes < BYTES_PER_FRAME) {
                    if (availBytes > 0) {
                        System.arraycopy(buffer, bufPos, buffer, 0, availBytes)
                    }
                    val n = raf.read(buffer, availBytes, buffer.size - availBytes)
                    if (n <= 0) break
                    bufPos = 0
                    bufLimit = availBytes + n
                }
                val availFrames = (bufLimit - bufPos) / BYTES_PER_FRAME
                if (availFrames <= 0) break
                val take = minOf(maxFrames - totalRead, availFrames)
                byteBuf.position(bufPos)
                var dstIdx = dstFloatOffset + totalRead * 2
                for (i in 0 until take) {
                    dstFlat[dstIdx++] = byteBuf.float
                    dstFlat[dstIdx++] = byteBuf.float
                }
                bufPos += take * BYTES_PER_FRAME
                totalRead += take
                nextFramePos += take.toLong()
            }
            return totalRead
        }

        fun close() {
            raf.close()
        }
    }

    private fun readTrackBlock(
        reader: BufferedStereoPcmReader,
        seam: SpatialLoopSeam,
        trackFrames: Long,
        startFrame: Long,
        framesToRead: Int,
        loop: Boolean,
        dstFlat: FloatArray,
        dstFloatOffset: Int,
    ) {
        if (trackFrames <= 0L || framesToRead <= 0) return
        var filled = 0
        var cursor = if (loop) startFrame % trackFrames else startFrame
        while (filled < framesToRead) {
            if (cursor >= trackFrames) {
                if (!loop) break
                cursor %= trackFrames
            }
            val want = minOf((framesToRead - filled).toLong(), trackFrames - cursor).toInt()
            if (want <= 0) break
            reader.seekFrame(cursor)
            val got = reader.readFrames(dstFlat, dstFloatOffset + filled * 2, want)
            check(got == want) { "Tệp PCM bị thiếu mẫu; hãy nạp lại nguồn âm thanh." }
            if (loop) seam.apply(dstFlat, dstFloatOffset + filled * 2, got, cursor, startFrame + filled, totalFrames)
            filled += got
            cursor += got.toLong()
        }
    }
}
