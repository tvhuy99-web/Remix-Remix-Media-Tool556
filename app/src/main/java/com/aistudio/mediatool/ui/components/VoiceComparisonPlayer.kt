package com.aistudio.mediatool.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.delay

/** A/B audition only. It never modifies exported samples. */
@Composable
internal fun VoiceComparisonPlayer(choice: AudioResultChoice, gain: Float) {
    val context = LocalContext.current
    val player = remember { ExoPlayer.Builder(context).build() }
    var position by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var loadedId by remember { mutableStateOf<String?>(null) }
    DisposableEffect(player) { onDispose { player.release() } }
    LaunchedEffect(choice.id, choice.uri) {
        val resume = loadedId != null && player.playWhenReady && player.playbackState != Player.STATE_ENDED
        val start = if (loadedId == null) 0L else player.currentPosition.coerceAtLeast(0)
        player.volume = gain.coerceIn(0f,1f)
        player.setMediaItem(MediaItem.fromUri(choice.uri), start)
        player.prepare()
        player.playWhenReady = resume
        loadedId = choice.id
    }
    LaunchedEffect(gain) { player.volume = gain.coerceIn(0f,1f) }
    LaunchedEffect(player) {
        while (true) {
            position = player.currentPosition.coerceAtLeast(0L)
            duration = player.duration.coerceAtLeast(0L)
            playing = player.isPlaying
            delay(100)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("A/B: ${choice.label} • ${position/1000} / ${duration/1000} giây")
        Slider(value = if (duration > 0) (position.toDouble()/duration).toFloat().coerceIn(0f,1f) else 0f,
            onValueChange = { if (duration > 0) player.seekTo((it*duration).toLong()) },
            enabled = duration > 0)
        OutlinedButton(onClick = {
            if (player.playWhenReady && player.playbackState != Player.STATE_ENDED) player.pause()
            else {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                player.play()
            }
        }, modifier = Modifier.fillMaxWidth()) { Text(if (playing) "Tạm dừng" else "Phát") }
    }
}
