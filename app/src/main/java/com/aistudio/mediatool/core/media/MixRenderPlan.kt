package com.aistudio.mediatool.core.media

/** One sample-aligned graph for preview and export. Starts are placement offsets;
 * a specified end limits the placed segment. Independent segments restart the source.
 */
internal data class MixTrackConfig(
    val input: String,
    val durationMs: Long,
    val segments: List<TimelineSegment>,
    val gain: Float,
    val pan: Int,
    val segmentPans: List<Int> = emptyList(),
    val hasAudio: Boolean = true,
)

internal data class MixRenderPlan(
    val inputs: String,
    val graph: String,
    val durationMs: Long,
) {
    fun previewCommand(pipe: String, startMs: Long): String {
        require(startMs in 0 until durationMs) { "Mốc nghe thử nằm ngoài timeline" }
        val startFrame = Math.multiplyExact(startMs, FRAMES_PER_MS)
        val previewGraph = "$graph;[outa]atrim=start_sample=$startFrame,asetpts=N/SR/TB[preview]"
        return "-y -nostdin -hide_banner -loglevel error $inputs " +
            "-filter_complex ${quoted(previewGraph)} -map ${quoted("[preview]")} -vn -sn -dn " +
            "-ar $SAMPLE_RATE -ac 2 -c:a pcm_f32le -f f32le ${quoted(pipe)}"
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        private const val FRAMES_PER_MS = 48L
        private const val FORMAT = "aresample=48000,aformat=sample_fmts=fltp:channel_layouts=stereo"
        internal fun quoted(value: String): String = buildString {
            append(34.toChar())
            value.forEach { ch ->
                if (ch.code == 34 || ch.code == 92) append(92.toChar())
                append(ch)
            }
            append(34.toChar())
        }

        private fun frames(ms: Long): Long = Math.multiplyExact(ms, FRAMES_PER_MS)
        private fun placedLength(track: MixTrackConfig, segment: TimelineSegment): Long =
            minOf(track.durationMs, segment.endMs?.minus(segment.startMs) ?: track.durationMs)
        private fun timelineEnd(track: MixTrackConfig): Long =
            track.segments.maxOf { Math.addExact(it.startMs, placedLength(track, it)) }

        fun build(
            base: MixTrackConfig, backgrounds: List<MixTrackConfig>, videoMode: Boolean,
            muteBase: Boolean, loopBackground: Boolean, autoDuck: Boolean, fadeSeconds: Double,
        ): MixRenderPlan {
            require(backgrounds.size in 1..5) { "Cần từ 1 đến 5 nhạc nền" }
            (listOf(base) + backgrounds).forEach { track ->
                require(track.durationMs > 0 && track.segments.isNotEmpty() && track.gain.isFinite())
                require(track.segments.all { it.startMs >= 0 && (it.endMs == null || it.endMs > it.startMs) })
            }
            val baseEnd = if (videoMode || !base.hasAudio || muteBase) base.durationMs else timelineEnd(base)
            val boundToBase = videoMode || loopBackground
            val mixEnd = if (boundToBase) baseEnd else maxOf(baseEnd, backgrounds.maxOf(::timelineEnd))
            require(mixEnd > 0)
            val inputArgs = buildString {
                append("-i ${quoted(base.input)} ")
                backgrounds.forEach { track ->
                    if (loopBackground) append("-stream_loop -1 ")
                    append("-i ${quoted(track.input)} ")
                }
            }.trimEnd()
            val filters = mutableListOf<String>()
            fun silence(label: String, durationMs: Long) {
                filters += "anullsrc=r=$SAMPLE_RATE:cl=stereo,atrim=end_sample=${frames(durationMs)},asetpts=N/SR/TB[$label]"
            }

            fun addTrack(index: Int, track: MixTrackConfig, loop: Boolean) {
                val placed = track.segments.mapIndexedNotNull { segmentIndex, segment ->
                    val duration = if (loop) {
                        val remaining = (baseEnd - segment.startMs).coerceAtLeast(0L)
                        minOf(segment.endMs?.minus(segment.startMs) ?: remaining, remaining)
                    } else placedLength(track, segment)
                    if (duration <= 0L) null else Triple(segmentIndex, segment, duration)
                }
                if (!track.hasAudio || placed.isEmpty()) {
                    silence("a$index", if (boundToBase) baseEnd else track.durationMs)
                    return
                }
                filters += "[$index:a:0]$FORMAT[fmt_$index]"
                val labels = placed.indices.joinToString("") { "[split_${index}_$it]" }
                filters += if (placed.size == 1) "[fmt_$index]anull$labels" else "[fmt_$index]asplit=${placed.size}$labels"
                placed.forEachIndexed { i, (segmentIndex, segment, duration) ->
                    val gain = AudioMath.stereoPan(track.segmentPans.getOrNull(segmentIndex) ?: track.pan)
                    val durationFrames = frames(duration)
                    val fade = (AudioMath.clampedFadeDuration(fadeSeconds, duration / 1000.0) * SAMPLE_RATE)
                        .toLong().coerceIn(0L, durationFrames / 2L)
                    val chain = mutableListOf<String>()
                    // Metadata durations may be rounded. Never trim an open-ended
                    // non-looping source merely because its estimated length is shorter.
                    if (loop) chain += "atrim=end_sample=$durationFrames"
                    else segment.endMs?.let { chain += "atrim=end_sample=${frames(it - segment.startMs)}" }
                    chain += "asetpts=N/SR/TB"
                    chain += "volume=${track.gain.coerceIn(0f, 1.5f)}"
                    chain += "pan=stereo|c0=${gain.left}*c0|c1=${gain.right}*c1"
                    if (fade > 0) {
                        chain += "afade=t=in:ss=0:ns=$fade"
                        chain += "afade=t=out:ss=${durationFrames - fade}:ns=$fade"
                    }
                    if (segment.startMs > 0L) chain += "adelay=${segment.startMs}|${segment.startMs}"
                    filters += "[split_${index}_$i]${chain.joinToString(",")}[seg_${index}_$i]"
                }
                val mixed = placed.indices.joinToString("") { "[seg_${index}_$it]" }
                filters += if (placed.size == 1) "${mixed}anull[a$index]"
                else "${mixed}amix=inputs=${placed.size}:duration=longest:dropout_transition=0:normalize=0[a$index]"
            }

            if (!base.hasAudio || muteBase) silence("a0", base.durationMs) else addTrack(0, base, false)
            backgrounds.forEachIndexed { index, track -> addTrack(index + 1, track, loopBackground) }
            val baseLabel = if (videoMode) {
                // Preserve the video bitstream and its duration: pad/trim the
                // placed base audio, so preview and export share the same clock.
                filters += "[a0]apad,atrim=end_sample=${frames(base.durationMs)}[base_video]"
                "[base_video]"
            } else "[a0]"
            val durationPolicy = if (boundToBase) "first" else "longest"
            val backgroundLabels = backgrounds.indices.joinToString("") { "[a${it + 1}]" }
            if (autoDuck && base.hasAudio && !muteBase) {
                filters += if (backgrounds.size == 1) "${backgroundLabels}anull[bg_mixed]"
                else "${backgroundLabels}amix=inputs=${backgrounds.size}:duration=longest:dropout_transition=2:normalize=0[bg_mixed]"
                filters += "${baseLabel}asplit=2[base_out][base_sc]"
                filters += "[base_sc]apad[base_sc_padded]"
                filters += "[bg_mixed][base_sc_padded]sidechaincompress=threshold=0.08:ratio=5.0:attack=100:release=1000[bg_ducked]"
                filters += "[base_out][bg_ducked]amix=inputs=2:duration=$durationPolicy:dropout_transition=2:normalize=0[mixed_uncapped]"
            } else {
                filters += "${baseLabel}${backgroundLabels}amix=inputs=${backgrounds.size + 1}:duration=$durationPolicy:dropout_transition=2:normalize=0[mixed_uncapped]"
            }
            filters += "[mixed_uncapped]alimiter=limit=0.9886:level=0:latency=1[outa]"
            return MixRenderPlan(inputArgs, filters.joinToString(";"), mixEnd)
        }
    }
}
