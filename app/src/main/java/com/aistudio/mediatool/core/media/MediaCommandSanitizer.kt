package com.aistudio.mediatool.core.media

object MediaCommandSanitizer {
    data class Result(
        val command: String,
        val adjustments: Set<String> = emptySet(),
    )

    private val audioFilterArgument = Regex("-af\\s+\"([^\"]*)\"")
    private val timelineOption = Regex(":enable='[^']*'")
    private val denoiseNoiseFloor = Regex("^afftdn=nf=-([0-9]+(?:\\.[0-9]+)?)(.*)$")
    private val asetrate = Regex("^asetrate=([0-9]+(?:\\.[0-9]+)?)$")
    private val atempo = Regex("^atempo=([0-9]+(?:\\.[0-9]+)?)$")

    fun sanitize(command: String): Result {
        val match = audioFilterArgument.find(command) ?: return Result(command)
        val filters = splitFilterChain(match.groupValues[1]).toMutableList()
        val adjustments = linkedSetOf<String>()

        convertDenoiseParameter(filters, adjustments)
        bypassZeroWetReverb(filters, adjustments)
        disableVideoSilenceRemoval(command, filters, adjustments)
        stabilizeSpeedAndPitch(command, filters, adjustments)
        moveLoudnessToFinalStage(filters, adjustments)

        val replacement = if (filters.isEmpty()) {
            ""
        } else if (filters.any(::requiresTimelineGraph)) {
            require(!command.contains("-filter_complex")) { "Không thể kết hợp hai filter graph âm thanh" }
            adjustments += "unsupported_timeline_preserved"
            "-filter_complex \"${buildTimelineGraph(filters)}\""
        } else {
            "-af \"${filters.joinToString(",")}\""
        }
        val sanitized = command.replaceRange(match.range, replacement).trim()
        return Result(sanitized, adjustments)
    }

    private fun requiresTimelineGraph(filter: String): Boolean =
        (filter.startsWith("pan=") || filter.startsWith("apulsator=") ||
            filter.startsWith("acompressor=")) && timelineOption.containsMatchIn(filter)

    // Keep the filter state warm and select dry/wet branches by timeline.
    // Never broaden an unsupported timeline to the whole input.
    internal fun buildTimelineGraph(filters: List<String>): String {
        val graph = mutableListOf<String>()
        var input = "[0:a:0]"
        filters.forEachIndexed { index, filter ->
            val output = "[p0_fx_$index]"
            if (requiresTimelineGraph(filter)) {
                val timeline = checkNotNull(timelineOption.find(filter))
                val expression = timeline.value.removePrefix(":enable='").removeSuffix("'")
                val effect = filter.replaceRange(timeline.range, "")
                val dry = "[p0_dry_$index]"
                val wet = "[p0_wet_$index]"
                val dryOut = "[p0_dry_out_$index]"
                val wetOut = "[p0_wet_out_$index]"
                val format = if (effect.startsWith("pan=stereo") || effect.startsWith("apulsator="))
                    "aformat=channel_layouts=stereo," else ""
                graph += "${input}${format}asplit=2$dry$wet"
                val envelope = wetEnvelope(expression)
                graph += "${dry}aeval=exprs='val(ch)*(1-($envelope))':c=same$dryOut"
                graph += "${wet}$effect,aeval=exprs='val(ch)*($envelope)':c=same$wetOut"
                graph += "$dryOut${wetOut}amix=inputs=2:duration=first:dropout_transition=0:normalize=0$output"
            } else {
                graph += "$input$filter$output"
            }
            input = output
        }
        // Unlabelled audio output retains FFmpeg's automatic video selection.
        graph += "${input}anull"
        return graph.joinToString(";")
    }

    private data class Interval(val start: Double, val end: Double?)

    // 5 ms linear transition, fully inside the selected intervals, evaluated
    // per sample to avoid discontinuities at arbitrary audio frame boundaries.
    internal fun wetEnvelope(expression: String): String {
        val rangePattern = Regex("""between\(t,([^,()]+),([^,()]+)\)""")
        val openPattern = Regex("""gte\(t,([^,()]+)\)""")
        val intervals = expression.split('+').map { term ->
            val range = rangePattern.matchEntire(term)
            val open = openPattern.matchEntire(term)
            val start = (range?.groupValues?.get(1) ?: open?.groupValues?.get(1))?.toDoubleOrNull()
            val end = range?.groupValues?.get(2)?.toDoubleOrNull()
            if (start == null || !start.isFinite() || start < 0 ||
                (range != null && (end == null || !end.isFinite() || end <= start))) {
                return "if(gt($expression,0),1,0)"
            }
            Interval(start, end)
        }.sortedBy { it.start }
        val merged = mutableListOf<Interval>()
        intervals.forEach { next ->
            val previous = merged.lastOrNull()
            if (previous != null && (previous.end == null || next.start <= previous.end)) {
                val end = if (previous.end == null || next.end == null) null else maxOf(previous.end, next.end)
                merged[merged.lastIndex] = Interval(previous.start, end)
            } else {
                merged += next
            }
        }
        return merged.map { interval ->
            val fade = minOf(0.005, interval.end?.let { (it - interval.start) / 2.0 } ?: 0.005)
            val fadeIn = if (interval.start == 0.0) "1" else "clip((t-${interval.start})/$fade,0,1)"
            val fadeOut = interval.end?.let { "clip(($it-t)/$fade,0,1)" } ?: "1"
            "($fadeIn)*($fadeOut)"
        }.reduce { a, b -> "max($a,$b)" }
    }

    private fun convertDenoiseParameter(
        filters: MutableList<String>,
        adjustments: MutableSet<String>,
    ) {
        val gateNoiseFloorIndices = filters.indices
            .filter { filters[it].startsWith("agate=") }
            .mapNotNull { gateIndex ->
                (gateIndex - 1).takeIf { it >= 0 && filters[it].startsWith("afftdn=nf=") }?.also { floorIndex ->
                    // The gate's auxiliary denoiser must respect the same time range.
                    val timeline = timelineOption.find(filters[gateIndex])?.value
                    if (timeline != null && !timelineOption.containsMatchIn(filters[floorIndex])) {
                        filters[floorIndex] += timeline
                        adjustments += "gate_prefilter_timeline_preserved"
                    }
                }
            }
            .toSet()

        filters.indices.forEach { index ->
            if (index in gateNoiseFloorIndices) return@forEach
            val match = denoiseNoiseFloor.matchEntire(filters[index]) ?: return@forEach
            val requested = match.groupValues[1].toFloatOrNull() ?: return@forEach
            val suffix = match.groupValues[2]
            val safe = MediaEffectRules.denoiseReductionDb(requested)
            filters[index] = "afftdn=nr=${format(safe, 2)}$suffix"
            adjustments += "denoise_parameter_corrected"
        }
    }

    private fun bypassZeroWetReverb(
        filters: MutableList<String>,
        adjustments: MutableSet<String>,
    ) {
        val iterator = filters.listIterator()
        while (iterator.hasNext()) {
            val filter = iterator.next()
            if (!filter.startsWith("aecho=")) continue
            val parts = filter.removePrefix("aecho=").split(':')
            if (parts.size < 4) continue
            val decays = parts[3].split('|').mapNotNull(String::toDoubleOrNull)
            if (decays.isNotEmpty() && decays.all { it <= 0.0 }) {
                iterator.remove()
                adjustments += "zero_wet_reverb_bypassed"
            }
        }
    }

    private fun disableVideoSilenceRemoval(
        command: String,
        filters: MutableList<String>,
        adjustments: MutableSet<String>,
    ) {
        if (!command.contains("-c:v copy")) return
        if (filters.removeAll { it.startsWith("silenceremove=") }) {
            adjustments += "video_silence_removal_disabled"
        }
    }

    private fun stabilizeSpeedAndPitch(
        command: String,
        filters: MutableList<String>,
        adjustments: MutableSet<String>,
    ) {
        var index = 0
        while (index < filters.size) {
            val rateMatch = asetrate.matchEntire(filters[index])
            if (rateMatch == null) {
                index++
                continue
            }

            // The rate following asetrate is the original rate chosen by the builder.
            val baseRate = filters.getOrNull(index + 1)
                ?.takeIf { it.startsWith("aresample=") }
                ?.substringAfter("=")?.toIntOrNull()?.takeIf { it in 8_000..192_000 }
                ?: 44_100
            val sourceResample = "aresample=$baseRate"
            if (index == 0 || filters[index - 1] != sourceResample) {
                filters.add(index, sourceResample)
                adjustments += "source_sample_rate_normalized"
                index++
            }

            val shiftedRate = rateMatch.groupValues[1].toDoubleOrNull() ?: baseRate.toDouble()
            var cursor = index + 1
            if (cursor < filters.size && filters[cursor] == sourceResample) cursor++
            val tempoStart = cursor
            while (cursor < filters.size && atempo.matches(filters[cursor])) cursor++

            if (command.contains("-c:v copy")) {
                repeat(cursor - tempoStart) { filters.removeAt(tempoStart) }
                val pitch = (shiftedRate / baseRate.toDouble()).coerceIn(0.5, 2.0)
                val replacement = MediaEffectRules.atempoFilters((1.0 / pitch).toFloat())
                filters.addAll(tempoStart, replacement)
                adjustments += "hidden_video_speed_neutralized"
                cursor = tempoStart + replacement.size
            }
            index = cursor
        }
    }

    private fun moveLoudnessToFinalStage(
        filters: MutableList<String>,
        adjustments: MutableSet<String>,
    ) {
        val loudness = mutableListOf<String>()
        var index = 0
        while (index < filters.size) {
            if (!filters[index].startsWith("loudnorm=")) {
                index++
                continue
            }
            loudness += filters.removeAt(index)
            if (index < filters.size && filters[index] == "aresample=48000") {
                loudness += filters.removeAt(index)
            }
        }
        if (loudness.isEmpty()) return

        val limiterIndex = filters.indexOfFirst { it.startsWith("alimiter=") }
            .let { if (it < 0) filters.size else it }
        // Loudness normalization must run BEFORE the oversampling stage, not
        // between the oversampler and the limiter (which would undo oversampling).
        val insertionIndex = if (limiterIndex > 0 &&
            filters[limiterIndex - 1].startsWith("aresample=") &&
            filters[limiterIndex - 1].contains(TruePeakLimiter.RESAMPLER_QUALITY)) limiterIndex - 1
            else limiterIndex
        filters.addAll(insertionIndex, loudness)
        adjustments += "loudness_moved_to_final_stage"
    }

    internal fun splitFilterChain(value: String): List<String> {
        if (value.isBlank()) return emptyList()
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var insideSingleQuotes = false
        value.forEach { char ->
            when {
                char == '\'' -> {
                    insideSingleQuotes = !insideSingleQuotes
                    current.append(char)
                }
                char == ',' && !insideSingleQuotes -> {
                    current.toString().trim().takeIf(String::isNotEmpty)?.let(result::add)
                    current.clear()
                }
                else -> current.append(char)
            }
        }
        current.toString().trim().takeIf(String::isNotEmpty)?.let(result::add)
        return result
    }

    private fun format(value: Float, decimals: Int): String =
        java.lang.String.format(java.util.Locale.US, "%.${decimals}f", value)
}
