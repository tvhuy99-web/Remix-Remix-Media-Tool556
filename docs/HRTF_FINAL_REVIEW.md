# Final HRTF/spatial review

This pass fixes confirmed code-level issues rather than altering acoustic quality tiers.
- Explicit BRIR selection is authoritative; only a configuration without any explicit room may select the first available room. Native BRIR and requested HRTF initialization now fail closed.
- Single/multi raw export rejects nonfinite input or invalid output. Multi-file export rejects partial frames, empty files, short reads and failed seeks instead of rendering silence for missing content. Incomplete raw output is removed. Environment export checks expected mono PCM size and finite samples and rejects invalid render output.
- Calibration checks underruns while submitted audible frames remain in the AudioTrack queue, including the silent guard. This is a best-effort hardware queue check, not a physical playback guarantee.
- For the Steam binaural bank in modes 1/3/4, remove the additional synthetic rear low-pass. The measured HRIR already has directional spectral cues. The original OpenAL default and EFX wet path, BRIR and environment acoustics are unchanged. This is a deliberate change to preserve calibration cues; subjective comparison on headphones remains necessary.
- Added ARM regression tests for missing selected BRIR and malformed PCM, and updated the ADB expected count.

Release and instrumentation compilation are separate from physical device acceptance. No claimed on-device measurements until a report is obtained.

## Recovery and export lifecycle
- A corrupt content-addressed SOFA can be repaired only with freshly SDK-validated identical SHA-256 bytes. Catalog entries can be checked again; a new dataset never silently replaces an old profile ID.
- The single-mix/BRIR export stages decoded Float32 PCM rather than using a blocking FIFO. This intentionally trades disk space (preflight plus exact post-decode estimate) for bounded file I/O and failure handling. No new audio compression or quality reduction. At 48 kHz stereo, staging requires about 1.38 GB/hour; 8-channel PCM requires about 5.53 GB/hour. On insufficient space the operation refuses to export.
- Environment stereo imports require exactly equal and frame-aligned decoded channels. Native source state is published before the corresponding UI/render snapshot. Pause/start during stem separation or speaker loading is gated at the screen.
- Calibration's Steam reference is explicitly distinguished from the legacy OpenAL default when saving, including when no challenger is recommended.

## Native lifecycle and EOF
- The binaural bank measures direct delay and tail capacity across the full SDK impulse drain at initialization. Realtime EOF budgets use the measured capacity even if the final partial block has not yet entered DSP; offline export still queries actual pending tail. Alignment beyond the existing 8192-sample delay-line capacity fails explicitly.
- The environment's optional in-place HRTF setter now requires a drained idle engine and commits the HRTF, all binaural effects and the Ambisonics decoder as a single transaction. No partial update or tail reset on allocation failure. Normal UI profile changes still rebuild while paused.
- Additional ARM tests exercise precomputed drain budget, idle-only replacement and dry rear spectral parity against the calibration engine. These are regression gates pending device execution.
