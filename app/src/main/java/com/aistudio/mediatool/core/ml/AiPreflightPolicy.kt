package com.aistudio.mediatool.core.ml

internal data class AiResourceSnapshot(
    val freeStorageBytes: Long,
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val lowMemory: Boolean,
)

internal object AiPreflightPolicy {
    private const val MIB = 1024L * 1024L

    // Two mono float32 PCM files plus room for encoded output and filesystem overhead.
    fun voiceStorageBytes(durationMs: Long, sampleRate: Int): Long {
        require(durationMs in 1L..10_800_000L && sampleRate > 0)
        val frames = (durationMs * sampleRate + 999L) / 1000L
        val pcm = Math.multiplyExact(frames, 4L)
        return Math.addExact(Math.multiplyExact(pcm, 3L), 256L * MIB)
    }

    fun requireResources(
        label: String, storageBytes: Long, availableRamBytes: Long, totalRamBytes: Long,
        snapshot: AiResourceSnapshot,
    ) {
        require(snapshot.freeStorageBytes >= storageBytes) {
            "Không đủ dung lượng tạm cho $label (cần ${mib(storageBytes)} MiB, còn ${mib(snapshot.freeStorageBytes)} MiB)"
        }
        require(snapshot.totalRamBytes >= totalRamBytes) {
            "$label cần ít nhất ${mib(totalRamBytes)} MiB RAM hệ thống"
        }
        require(!snapshot.lowMemory && snapshot.availableRamBytes >= availableRamBytes) {
            "$label cần ${mib(availableRamBytes)} MiB RAM trống (hiện có ${mib(snapshot.availableRamBytes)} MiB). Hãy đóng ứng dụng khác rồi thử lại."
        }
    }

    private fun mib(bytes: Long) = bytes / MIB
}
