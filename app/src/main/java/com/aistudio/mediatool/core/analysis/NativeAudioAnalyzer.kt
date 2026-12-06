package com.aistudio.mediatool.core.analysis

import androidx.annotation.Keep
import java.io.Closeable
import java.nio.ByteBuffer

/** Exclusively owned by the decoder worker; not safe for concurrent calls. */
@Keep
internal class NativeAudioAnalyzer(rate: Int, channels: Int, integerBits: Int) : Closeable {
    private var handle = nativeCreate(rate, channels, integerBits)
    init { check(handle != 0L) { "Không khởi tạo được bộ phân tích âm thanh" } }
    fun process(pcm: ByteBuffer, frames: Int, output: DoubleArray) {
        check(handle != 0L && nativeProcess(handle, pcm, frames, output)) { "Không đọc được tín hiệu PCM hợp lệ" }
    }
    fun finish(): DoubleArray = DoubleArray(FINAL_VALUES).also {
        check(handle != 0L && nativeFinish(handle, it)) { "Không hoàn tất phép đo âm thanh" }
    }
    override fun close() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }
    private external fun nativeCreate(rate: Int, channels: Int, integerBits: Int): Long
    private external fun nativeProcess(handle: Long, pcm: ByteBuffer, frames: Int, result: DoubleArray): Boolean
    private external fun nativeFinish(handle: Long, result: DoubleArray): Boolean
    private external fun nativeDestroy(handle: Long)
    companion object {
        const val BLOCK_FRAMES = 4096
        const val BANDS = 64
        const val BLOCK_VALUES = 8 + BANDS + 2
        const val FINAL_VALUES = 13 + BANDS + 4
        init { System.loadLibrary("mediatool_analyzer") }
    }
}
