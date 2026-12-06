# P2-HRTF-07 — acceptance and regression checks

The new gates compare declared-latency-aligned, low-level, dry static Float32 PCM before encoding, without fitting gain or delay. Full Mix, Multi-Layer and Multi-Speaker must retain waveform, level and stereo balance across realtime and no-tail offline export. The separate audio export test uses a final impulse on a non-block-aligned frame and verifies its energy survives. BRIR must not be changed by a personal HRTF, and missing/corrupt BRIR must fail rather than render another engine. The calibration test renders all 14 directions and reports per-ear energy, ILD and integer interaural correlation lag. It is not an objective measurement of subjective externalization.

Native tests are ARM64 instrumentation tests. In addition, SteamAudioQualityTest covers actual late reflections, source removal and end-of-stream drain in all three quality tiers. Existing HrtfProfileStoreTest checks persistent profiles, and HrtfEngineIntegrationTest/SofaNativeProbeTest check strict engine admission. All thresholds are initial engineering gates (not established perceptual limits). UltraConvolutionIntegrationTest additionally checks native order-3 IR dimensions, actual decoded order, nonzero degree-3 field, retained lower-tier capacity and rejection of unsupported order. EnvironmentDryParityTest compares HOA2/HOA3 direct-only PCM. Do not mark listening/device acceptance as passed based on a successful APK build or a JVM metric test.

## Physical-device acceptance
1. Install the matching debug and instrumentation APKs (separate .debug application ID; do not replace Release). Use scripts/run_spatial_quality_checks.py with a single authorized ARM64 device connected via ADB. Record model, OS, build SHA, headphone route, quality tier and output of every test.
2. Use trusted SADIE II SOFA files and validate on the device. Check HRTF default and at least two custom files; compare with matched-level blind listening and retain the current choice if not better. Test wired and Bluetooth separately; note device EQ/spatial effects.
3. Verify all five modes, 44.1/48 kHz inputs (96 kHz when available), seek/pause/resume, last-frame audio export, 24-bit WAV/FLAC, profile selection after restart and invalid/missing asset rejection. BRIR ignores HRTF; modes 1/3/4 use personal direct HRTF with existing EFX wet path; mode 5 uses the chosen HRTF for direct and reflection decoding.
4. Measure sustained performance after warm-up (at least 10 minutes per representative workload, including 6 sources and high fidelity/ultra where supported). Capture SpatialPerformance render windows, simulation timings, underruns and PSS/thermal state. Aim for zero sustained underruns, P99 below block deadline (10.667 ms at 48 kHz/512 frames, adjusted for speed). These are device goals, not enforced by the offline smoke test. Never reduce rays, order or IR length silently.
5. Listen for front/back and elevation errors, externalization, tonal coloration, continuity of reflections, clipping and missing tails. Check TalkBack labels and focus, disconnection, and no automatic profile switch. Document failures and listen again after fixes.

The tests do not certify all external SOFA datasets or prove quality on every phone. Keep build status, automated PCM regression, on-device instrumentation and listening acceptance as separate gates.

## Running the test kit

The branch-only "Build Spatial Quality Test APKs" workflow builds both debug APKs and uploads the matching runner. A successful workflow means the test APK compiled, not that native tests ran. On a computer with Python 3 and Android platform-tools, unzip the artifact, enable USB debugging on a physical ARM64 phone and authorize the computer. From the extracted directory:

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
python3 scripts/run_spatial_quality_checks.py --commit "$(cat spatial-quality-commit.txt)"
# Optional trusted measured datasets on the computer (one or more):
python3 scripts/run_spatial_quality_checks.py --commit "$(cat spatial-quality-commit.txt)" --sofa H4.sofa --sofa H8.sofa
```

The runner verifies the device ABI and installed instrumentation, executes each required class separately, checks expected successful test-end statuses (including rejecting skips), and writes spatial-quality-report.json. It stages optional SOFA files only in the debug app and cleans them up; the SHA-256 is recorded. It does not collect microphone data, headphone addresses or device serials in the report. A six-source unpaced benchmark reports per-tier P50/P95/P99/max, missed render deadlines, PSS and thermal status. These timings are diagnostic, not proof of realtime playback; the 10-minute physical AudioTrack checks are still required. No headset is needed for the offline instrumentation itself.

## Full-band BRIR, separated stems and multi-source DSP

- BRIR has an independent full-band/keep-bass choice; full-band sends all measured speaker bands through the IR. LFE is still separate, and IR normalization, EQ, Wet/Dry and peak protection remain intentional. Previous settings migrate from the legacy bass flag.
- Stem loading streams the exact PCM before committing a replacement. Non-finite samples fail admission. Duration spread, peak, RMS, stereo and signed pairwise correlation are diagnostics; they do not imply model quality or justify automatic phase/time/gain correction. For in-screen separation only, the captured original URI is decoded into temporary Float32 PCM for unaligned reconstruction error, correlation and gain comparison, then deleted. The three-window signed correlation lag estimator searches ±250 ms and refines to integer frames; ambiguous or insufficient windows give no stable estimate. It measures the aggregate mix, not individual stem timing. Reference access/storage failure leaves the stem-only report, never substitutes the currently selected file.
- Native regression adds analytic multitone FIR transfer (40 Hz–10 kHz, 44.1/48/96 kHz), full-band BRIR live/export parity and bass-option distinction, six-source low-level superposition and opposite polarity cancellation, shared limiter ceiling/stereo linkage under overload, and environment direct-only six-source superposition. Tests are engineering gates pending real ARM execution; stochastic room reflections and subjective localization still require device acceptance.
