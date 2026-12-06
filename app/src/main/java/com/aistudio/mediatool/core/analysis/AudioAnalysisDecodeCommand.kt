package com.aistudio.mediatool.core.analysis

import com.aistudio.mediatool.core.media.MixRenderPlan

internal object AudioAnalysisDecodeCommand {
    fun build(input: String, output: String, source: AudioAnalysisSource): String {
        require(source.sampleRate in 8000..192000)
        require(source.channels == 1 && source.layout == "mono" || source.channels == 2 && source.layout == "stereo")
        val graph = "aformat=sample_rates=${source.sampleRate}:channel_layouts=${source.layout},aresample=osf=dbl"
        return "-y -nostdin -hide_banner -loglevel error -xerror -noauto_conversion_filters " +
            "-err_detect explode -protocol_whitelist file,saf,pipe -i ${MixRenderPlan.quoted(input)} " +
            "-map 0:a:0 -vn -sn -dn -af ${MixRenderPlan.quoted(graph)} -c:a pcm_f64le -f f64le ${MixRenderPlan.quoted(output)}"
    }
}
