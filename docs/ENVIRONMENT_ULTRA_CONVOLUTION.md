# Ultra Full Convolution — realtime and export

One shared environment quality selector replaces independent live/export settings. The existing enum key ULTRA_OFFLINE is retained for compatibility; its visible name is Ultra. Balanced and High Fidelity remain Hybrid. Ultra uses IPL_REFLECTIONEFFECTTYPE_CONVOLUTION in the simulator, per-source effect creation and each render call. Existing 4096 rays, 12 bounces, 2.5 s IR, 64 occlusion samples and four transmission rays are unchanged. Ultra now uses third-order (16-channel) Ambisonics; see [ENVIRONMENT_HOA.md](ENVIRONMENT_HOA.md). No change to HRTF, Float32, block size, Oboe/AAudio or the offline encoder. No automatic tier reduction.

Changing tier pauses music, waits for the old SDK tail and output stream to drain, then applies on an IO worker. Existing source PCM, cursor positions, placements, listener and HRTF/EQ stay in the room. The native reflection-algorithm transaction builds the replacement simulator/sources/effects first; the old resources and IR handles are restored if candidate allocation or initial active-source reflection validation fails. Same-algorithm tier changes are rejected while tails are pending. Explicit resume after switching. An allocation failure leaves the previous selected tier and shows an error. The transient memory admission estimate reserves conservative headroom for the old/new SDK allocations; it is not an exact SDK footprint or guarantee against OS memory pressure.

The offline engine is created with the same algorithm/quality as the selected live tier. Ultra export pauses/drains live playback to avoid concurrent full-quality processing, but still needs enough RAM for two allocated engines. Source-count compaction is unchanged. Simulation movement updates remain asynchronous, using the most recently completed IR rather than blocking the callback.

Realtime sustained load guard: two consecutive approximately five seconds of rendered music blocks with >=10% late DSP blocks or >=3 reported transport underruns show a warning once per active run. This is diagnostic and does not change the quality. Device performance still needs measurement. The app uses per-source full convolution and sums Ambisonics before HRTF decode; no speculative approximation or reduced IR.

Tests:
- UltraRealtimeLoadGuardTest covers consecutive windows and unchanged tier constants.
- UltraConvolutionIntegrationTest checks actual native algorithm choice, idle switch, rejection during tail, source retention, direct Ultra creation, late impulse response and insufficient capacity rejection.
- SteamAudioQualityTest and EnvironmentRenderBudgetTest explicitly create each native algorithm and retain existing drain/6-source tests.
- Run the ARM64 test kit on a real device; compare P95/P99, underruns, memory, thermal state, late energy and listening across tiers. Use the same room and pose for realtime vs offline. A successful APK build is not device acceptance.
