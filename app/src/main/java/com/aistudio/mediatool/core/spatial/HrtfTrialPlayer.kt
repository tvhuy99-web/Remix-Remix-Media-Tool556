package com.aistudio.mediatool.core.spatial

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Short, explicit headphone-only listening trials, independent of the music
 * player. No system-volume change, DSP double spatialization, or auto-replay.
 */
internal class HrtfTrialPlayer(context: Context) {
    private val app = context.applicationContext
    private companion object { val playbackMutex = Mutex() }

    private fun mediaAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .apply {
            if (Build.VERSION.SDK_INT >= 32) {
                setIsContentSpatialized(true)
                setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
            }
        }.build()

    private fun isHeadphone(device: AudioDeviceInfo): Boolean {
        return when (device.type) {
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> true
            AudioDeviceInfo.TYPE_USB_DEVICE ->
                device.isSink && (device.channelCounts.isEmpty() || device.channelCounts.any { it >= 2 })
            else -> Build.VERSION.SDK_INT >= 31 && device.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }

    /** Deduplicate dual-profile Bluetooth headsets exposing both A2DP and BLE Audio. */
    private fun deduplicateHeadphones(devices: List<AudioDeviceInfo>): List<AudioDeviceInfo> {
        if (devices.size <= 1 || Build.VERSION.SDK_INT < 31) return devices
        val a2dpKeys = devices.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }.mapNotNull { device ->
            val addr = if (Build.VERSION.SDK_INT >= 28) device.address.takeIf { it.isNotBlank() } else null
            val name = device.productName.toString().trim().takeIf { it.isNotBlank() }?.lowercase()
            addr ?: name
        }.toSet()
        if (a2dpKeys.isEmpty()) return devices
        return devices.filterNot { device ->
            if (device.type != AudioDeviceInfo.TYPE_BLE_HEADSET) return@filterNot false
            val addr = if (Build.VERSION.SDK_INT >= 28) device.address.takeIf { it.isNotBlank() } else null
            val name = device.productName.toString().trim().takeIf { it.isNotBlank() }?.lowercase()
            (addr != null && addr in a2dpKeys) || (name != null && name in a2dpKeys)
        }
    }

    /** Process-local identity; do not persist device IDs as headphone profiles. */
    data class RouteSnapshot(val id: Int, val type: Int, val mediaVolume: Int, val productName: String = "")

    private fun route(manager: AudioManager): Pair<AudioDeviceInfo, RouteSnapshot> {
        val active = if (Build.VERSION.SDK_INT >= 33) {
            runCatching { deduplicateHeadphones(manager.getAudioDevicesForAttributes(mediaAttributes()).filter(::isHeadphone)) }
                .getOrDefault(emptyList())
        } else emptyList()
        val headphones = if (active.size == 1) active
            else deduplicateHeadphones(manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter(::isHeadphone))
        require(headphones.isNotEmpty()) {
            "Hãy kết nối tai nghe stereo để kiểm tra."
        }
        require(headphones.size == 1) {
            "Đang có nhiều tai nghe kết nối; hãy chỉ kết nối một tai nghe stereo để kiểm tra."
        }
        val device = headphones.single()
        return device to RouteSnapshot(device.id, device.type, manager.getStreamVolume(AudioManager.STREAM_MUSIC), device.productName.toString().trim().take(100))
    }

    suspend fun captureRoute(): RouteSnapshot = withContext(Dispatchers.IO) {
        val manager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        route(manager).second
    }

    suspend fun play(stereo: FloatArray, expectedRoute: RouteSnapshot? = null) = withContext(Dispatchers.IO) {
        playbackMutex.withLock {
            require(stereo.size in 2..(HrtfTrialSignals.SAMPLE_RATE * 8) && stereo.size % 2 == 0)
            require(stereo.all { it.isFinite() && kotlin.math.abs(it) <= HrtfTrialSignals.peakLimit + 1e-6 }) {
                "Âm thử vượt giới hạn biên độ."
            }
            val manager = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val (target, initialRoute) = route(manager)
            check(expectedRoute == null || expectedRoute == initialRoute) {
                "Tai nghe hoặc âm lượng đã thay đổi. Hãy khởi động lại hiệu chuẩn."
            }
            val attrs = mediaAttributes()
            val focusLost = AtomicBoolean(false)
            // Ignore AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK (-3) so TalkBack speech
            // announcements do not falsely abort short listening trials.
            val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    focusLost.set(true)
                }
            }
            val request = if (Build.VERSION.SDK_INT >= 26) AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusListener, Handler(Looper.getMainLooper()))
                .build() else null
            var focused = false
            var track: AudioTrack? = null
            var registered = false
            val noisy = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) focusLost.set(true)
                }
            }
            try {
                ContextCompat.registerReceiver(app, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), ContextCompat.RECEIVER_NOT_EXPORTED)
                registered = true
                @Suppress("DEPRECATION")
                val result = if (Build.VERSION.SDK_INT >= 26 && request != null) manager.requestAudioFocus(request)
                    else manager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                require(result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { "Không lấy được quyền phát âm thanh." }
                focused = true
                val minBytes = AudioTrack.getMinBufferSize(HrtfTrialSignals.SAMPLE_RATE,
                    AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
                require(minBytes > 0) { "Thiết bị không hỗ trợ đường PCM Float32 stereo 48 kHz." }
                val capacity = maxOf(minBytes, 4096 * 8)
                val output = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(HrtfTrialSignals.SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                    .setBufferSizeInBytes(capacity)
                    .setTransferMode(AudioTrack.MODE_STREAM).build()
                track = output
                check(output.state == AudioTrack.STATE_INITIALIZED && output.setPreferredDevice(target)) {
                    "Không thể mở đường phát qua tai nghe đã chọn."
                }
                val coroutine = currentCoroutineContext()
                fun checkFocus() {
                    coroutine.ensureActive()
                    check(!focusLost.get()) { "Bài nghe bị gián đoạn hoặc tai nghe đã ngắt." }
                }
                var lastVolumeCheck = 0L
                fun checkRoute(forceVolume: Boolean = false) {
                    checkFocus()
                    val actual = output.routedDevice
                    check(actual != null && actual.id == target.id && isHeadphone(actual)) {
                        "Đường phát đã thay đổi. Bài nghe bị dừng."
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (expectedRoute != null && (forceVolume || now - lastVolumeCheck >= 100L)) {
                        check(manager.getStreamVolume(AudioManager.STREAM_MUSIC) == expectedRoute.mediaVolume) {
                            "Âm lượng thay đổi trong bài nghe. Hãy khởi động lại hiệu chuẩn."
                        }
                        lastVolumeCheck = now
                    }
                }
                // Start with silence only, verify the actual (not merely preferred)
                // hardware route before queuing any audible PCM.
                val silence = FloatArray(1024)
                var queued = 0L
                val primeBlocks = minOf(8, (capacity / 8 / 512).coerceAtLeast(1))
                repeat(primeBlocks) {
                    val n = output.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0 && n % 2 == 0) { "Không ghi được buffer âm thử." }
                    queued += n / 2
                }
                checkFocus()
                output.play()
                val start = SystemClock.elapsedRealtime()
                while (output.routedDevice?.id != target.id) {
                    checkFocus()
                    check(SystemClock.elapsedRealtime() - start < 2500L) { "Android không định tuyến âm thanh tới tai nghe đã chọn." }
                    val n = output.write(silence, 0, silence.size, AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0 && n % 2 == 0)
                    queued += n / 2
                    delay(5)
                }
                checkRoute()
                val initialUnderruns = output.underrunCount
                val audibleEnd = queued + stereo.size / 2
                fun checkAudioContinuity() {
                    val consumed = output.playbackHeadPosition.toLong() and 0xffffffffL
                    if (consumed < audibleEnd) check(output.underrunCount == initialUnderruns) {
                        "Âm thử bị gián đoạn; hãy phát lại trước khi đánh giá."
                    }
                }
                var offset = 0
                val deadline = SystemClock.elapsedRealtime() + 10_000L
                while (offset < stereo.size) {
                    checkRoute()
                    check(SystemClock.elapsedRealtime() < deadline) { "Hết thời gian phát âm thử." }
                    val n = output.write(stereo, offset, minOf(1024, stereo.size - offset), AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0 && n % 2 == 0) { "Lỗi phát âm thử." }
                    offset += n
                    queued += n / 2
                    // Check the audible end, not merely the last successful write.
                    checkAudioContinuity()
                    if (n == 0) delay(3)
                }
                // The playback head reports consumed frames, not physical earbud
                // output. Queue a fixed silent guard so pausing after drain is less
                // likely to truncate the last audible frame on buffered routes.
                var guardSamples = HrtfTrialSignals.SAMPLE_RATE * 2 * 400 / 1000
                while (guardSamples > 0) {
                    checkRoute()
                    checkAudioContinuity()
                    check(SystemClock.elapsedRealtime() < deadline) { "Hết thời gian xả đường phát âm thử." }
                    val n = output.write(silence, 0, minOf(silence.size, guardSamples), AudioTrack.WRITE_NON_BLOCKING)
                    check(n >= 0 && n % 2 == 0)
                    queued += n / 2
                    guardSamples -= n
                    if (n == 0) delay(3)
                }
                while ((output.playbackHeadPosition.toLong() and 0xffffffffL) < queued) {
                    checkRoute()
                    checkAudioContinuity()
                    check(SystemClock.elapsedRealtime() < deadline) { "Không xác nhận được âm thử đã phát hết." }
                    delay(5)
                }
                checkRoute(forceVolume = true)
            } finally {
                track?.let {
                    runCatching { it.pause() }
                    runCatching { it.flush() }
                    runCatching { it.release() }
                }
                if (focused) {
                    runCatching {
                        @Suppress("DEPRECATION")
                        if (Build.VERSION.SDK_INT >= 26 && request != null) manager.abandonAudioFocusRequest(request)
                        else manager.abandonAudioFocus(focusListener)
                    }
                }
                if (registered) runCatching { app.unregisterReceiver(noisy) }
            }
        }
    }
}
