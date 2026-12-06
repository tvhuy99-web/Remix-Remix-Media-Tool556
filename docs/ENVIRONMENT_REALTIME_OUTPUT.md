# Environment realtime output (Oboe/AAudio)

Scope: interactive Steam Audio environment (mode 5). Other spatial modes and offline exporters are unchanged. No quality preset, IR, ray count, HRTF, sample rate or DSP block changes.

## Architecture and lifecycle

- Oboe 1.9.3 pinned to its release commit; statically linked. On API 27+ try exact 48 kHz stereo Float32 AAudio, requesting LowLatency and Exclusive then Shared. No Oboe resampling or channel/format conversion. Actual performance/sharing modes are logged, not assumed.
- If an exact stream cannot open, use Float32 AudioTrack before reading source PCM. No automatic mid-stream fallback. Both paths retain the Android spatialization opt-out where the API provides it.
- A single dedicated producer thread (Android audio priority, best effort) reads sources and invokes the existing C++ DSP. It reserves room for a complete 512-frame block before rendering to AAudio. The callback only copies available PCM from the bounded SPSC ring and zero-fills underflow; no allocations, file I/O, Kotlin/JNI calls, logging or locks in application callback code.
- Initial software queue is two DSP blocks (1024 frames, 21.33 ms at 48 kHz), rounded up if the device burst needs more. Hardware buffer requests two bursts. Capacity is 8192 frames; repeated underruns may grow the software target by one block and repeated AAudio xruns may grow hardware buffer by one burst. This adjusts latency only, never acoustic quality. Actual end-to-end latency depends on route, device and DSP load.
- On normal EOF or pause, render the existing acoustic tail, drain all accepted content, then close the stream. AAudio uses presentation timestamps when available; a 400 ms guard after reported consumption is a best-effort fallback when they are unavailable, not proof of physical headphone presentation. AudioTrack uses its playback head and a silent startup guard for short clips. Guard silence is not content. Drain and producer stalls time out with an explicit error.
- On focus loss/noisy event or output disconnection, stop and flush rather than automatically route music/SFX to a different device. User must request playback again. An abnormal stop may discard queued PCM; the next play starts from the render cursor, not a guaranteed sample-exact hardware presentation cursor. Android hardware routing changes and Bluetooth latency must be verified on devices.
- Output diagnostics: actual backend, burst and buffer sizes, queue target, separate callback missing frames/underruns and AAudio xruns, accepted and callback-consumed frame totals, drain method and estimated pending device frames. Existing DSP render P99 and simulation diagnostics remain in place.

## Verification

Host: `bash scripts/test_environment_pcm_ring.sh`. The test uses the production header, exact sequence/channel checks for 2,000,000 stereo frames with independent producer/consumer threads, full/empty/partial operations, wrap, dynamic limits, zero-fill and final content endpoint. The CI step runs optimized and UBSan versions.

ARM device: install matching debug app + androidTest APK from the Spatial Quality Test Kit. Run:

```sh
python3 scripts/run_spatial_quality_checks.py --commit "$(cat spatial-quality-commit.txt)" --require-aaudio
```

EnvironmentRealtimeOutputTest uses silent PCM to test actual AudioTrack fallback and exact Float32 AAudio output, short startup clips, partial final blocks, drain accounting and repeated reopen. If AAudio is unavailable, the default suite reports it explicitly; --require-aaudio makes that a failure. Test does not measure acoustic presentation or assert zero sustained xruns. 

Physical acceptance before declaring realtime stability:
- Test wired, USB and Bluetooth routes; record actual backend, sample rate, burst, sharing and performance modes.
- Compare the same build's AAudio vs forced AudioTrack test and baseline transport on the same phone; measure motion-to-sound and output latency by external loopback when possible. Do not confuse software queue depth or callback timestamps with total earbud latency.
- Run at least 10 minutes of music, 6 speakers plus SFX and each supported quality tier. Record render P95/P99, callback underruns/missing frames, AAudio xruns, PSS and thermal status. Aim for zero sustained underruns. Do not automatically lower quality.
- Check pause/tail, one-shot SFX, EOF, seek, repeated room open/close, audio focus loss/duck/gain, headphone disconnect, reconnect, foreground/background and explicit resume; verify no unexpected speaker playback or native crash. These physical tests are not performed by APK compilation.
