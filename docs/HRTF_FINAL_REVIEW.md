# Final HRTF/spatial review

This pass fixes confirmed code-level issues rather than altering acoustic quality tiers.
- Explicit BRIR selection is authoritative; only a configuration without any explicit room may select the first available room. Native BRIR and requested HRTF initialization now fail closed.
- Single/multi raw export rejects nonfinite input or invalid output. Multi-file export rejects partial frames, empty files, short reads and failed seeks instead of rendering silence for missing content. Incomplete raw output is removed. Environment export checks expected mono PCM size and finite samples and rejects invalid render output.
- Calibration checks underruns while submitted audible frames remain in the AudioTrack queue, including the silent guard. This is a best-effort hardware queue check, not a physical playback guarantee.
- For the Steam binaural bank in modes 1/3/4, remove the additional synthetic rear low-pass. The measured HRIR already has directional spectral cues. The original OpenAL default and EFX wet path, BRIR and environment acoustics are unchanged. This is a deliberate change to preserve calibration cues; subjective comparison on headphones remains necessary.
- Added ARM regression tests for missing selected BRIR and malformed PCM, and updated the ADB expected count.

Release and instrumentation compilation are separate from physical device acceptance. No claimed on-device measurements until a report is obtained.
