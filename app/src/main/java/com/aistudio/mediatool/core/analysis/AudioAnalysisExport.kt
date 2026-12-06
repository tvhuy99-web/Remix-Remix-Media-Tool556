package com.aistudio.mediatool.core.analysis

import org.json.JSONArray
import org.json.JSONObject

internal object AudioAnalysisExport {
    fun json(report: AudioAnalysisReport): JSONObject = with(report) {
        fun optional(value: Double?) = value?.takeIf(Double::isFinite) ?: JSONObject.NULL
        JSONObject()
            .put("schema",1)
            .put("measurement_engine","libebur128 1.2.6; PFFFT 1.0.0; FFmpeg")
            .put("name",source.name).put("codec",source.codec).put("sample_rate_hz",source.sampleRate)
            .put("channels",source.channels).put("bits",source.bits ?: JSONObject.NULL)
            .put("sample_format",source.sampleFormat).put("analyzed_frames",frames).put("duration_ms",durationMs)
            .put("integrated_lufs",optional(integratedLufs)).put("loudness_range_lu",optional(loudnessRangeLu))
            .put("true_peak_dbtp",optional(truePeakDbtp)).put("sample_peak_dbfs",optional(samplePeakDbfs))
            .put("rms_dbfs",optional(rmsDbfs)).put("full_scale_samples",fullScaleSamples)
            .put("over_scale_samples",overScaleSamples).put("phase_correlation",optional(correlation))
            .put("channel_rms_dbfs",JSONArray(channelRmsDbfs.map { optional(it) }))
            .put("dc_offsets",JSONArray(dcOffsets)).put("average_spectrum_power",JSONArray(spectrum))
            .put("spectrum_fft",4096).put("spectrum_bands",64)
            .put("timeline",JSONArray(timeline.map { p ->
                JSONObject().put("start_frame",p.startFrame).put("frames",p.frames)
                    .put("minimum",p.minimum).put("maximum",p.maximum).put("rms_power",p.rmsPower)
                    .put("peak",p.peak).put("full_scale_samples",p.fullScale).put("over_scale_samples",p.overScale)
                    .put("min_block_correlation",optional(p.minCorrelation))
                    .put("last_shortterm_lufs",optional(p.shortTermLufs)).put("spectrum_power",JSONArray(p.bands))
            }))
            .put("notes","Null: undefined, silence or insufficient duration. Spectrum is an estimated chart, not a quality or lossless-provenance score. First audio stream only.")
    }
}
