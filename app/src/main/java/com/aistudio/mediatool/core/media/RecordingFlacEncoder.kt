package com.aistudio.mediatool.core.media

import android.os.StatFs
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File

/** Lossless compression from the already captured PCM. Never discard WAV until
 * the caller durably commits the verified FLAC as the new recording result.
 */
internal object RecordingFlacEncoder {
    fun encode(source: File, profile: RecordingProfile): File {
        require(profile.flac && source.isFile && source.length() > 0L)
        val folder = requireNotNull(source.parentFile)
        require(StatFs(folder.absolutePath).availableBytes >= source.length()*1.05 + RecordingStoragePolicy.RESERVE_BYTES) {
            "Không đủ dung lượng để nén FLAC; bản WAV được giữ lại"
        }
        val target = File(folder,source.nameWithoutExtension+".flac")
        require(!target.exists())
        val format = if (profile == RecordingProfile.FLAC24) AudioOutputFormat.FLAC24 else AudioOutputFormat.FLAC16
        val pcmCodec = if (profile == RecordingProfile.FLAC24) "pcm_s24le" else "pcm_s16le"
        fun quoted(file: File) = MixRenderPlan.quoted(file.absolutePath)
        fun hash(file: File): String {
            val temp = File.createTempFile("recording_pcm_",".md5",folder)
            try {
                val session = FFmpegKit.execute("-y -i ${quoted(file)} -map 0:a:0 -vn -c:a $pcmCodec -f md5 ${quoted(temp)}")
                require(ReturnCode.isSuccess(session.returnCode))
                return temp.readText().trim().also { require(it.matches(Regex("MD5=[0-9a-fA-F]{32}"))) }
            } finally { temp.delete() }
        }
        try {
            val session = FFmpegKit.execute("-y -i ${quoted(source)} -map 0:a:0 -vn ${format.codecArgs} ${quoted(target)}")
            require(ReturnCode.isSuccess(session.returnCode) && target.length() > 0L) { "Không mã hóa được FLAC" }
            require(hash(source) == hash(target)) { "FLAC không khớp PCM nguồn" }
            return target
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }
}
