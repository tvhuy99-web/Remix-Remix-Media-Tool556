# Higher-order Ambisonics — mode 5

## Selected quality

| Tier | Active order / channels | Allocated reflection capacity | Algorithm | Rays | Bounces | IR |
|---|---|---|---|---:|---:|---:|
| Balanced | 1 / 4 | 2 / 9 | Hybrid | 1024 | 5 | 1.5 s |
| High Fidelity | 2 / 9 | 2 / 9 | Hybrid | 2048 | 8 | 2 s |
| Ultra | 3 / 16 | 3 / 16 | Full Convolution | 4096 | 12 | 2.5 s |

The same selector controls interactive and static offline rendering. Output stays binaural stereo, with the selected HRTF. The direct HRTF, propagation, Doppler, headphone EQ, Oboe/AAudio, occlusion/transmission and export format remain unchanged. No automatic reduction of order or other acoustic parameters.

Steam Audio 4.8.1's HRTF map declares kMaxAmbisonicsOrder = 3 (24 virtual speakers for decoding). Reference: https://github.com/ValveSoftware/steam-audio/blob/v4.8.1/core/src/core/hrtf_map.h. The library generates/stores HRTFs for only that many coefficients. Raising a reflection order beyond 3 without replacing the decoder would be unsafe; no order-4 option is exposed.

## Resource transaction

A live room advertises order-3 capability but starts with the original order-2 reflection capacity, including simulator, per-source convolution, scratch buffers and HRTF decoder. Only Ultra prepares order 3. After pause and complete drain, stage the new simulator, source handles, existing prepared reflection effects, two Ambisonics buffers and decoder. Confirm initial active-source SDK IR channel counts and lengths, then commit. Failure frees staged resources and preserves the old simulator/effects. Returning to lower tiers releases the old order-3 bank after the successful idle transaction. The original lower-tier lazy music-slot preparation stays in place. Offline allocates only the capacity needed by its selected tier and checks actual simulator IR dimensions before consuming PCM.

For six sources at 48 kHz and 2.5 s, raw 9-channel Float32 IR payload is 25.92 MB vs 46.08 MB at 16 channels (+77.8%). This is NOT total RAM or measured CPU; the simulator's energy fields, multiple IR/FFT partitions, SDK effects, buffers and temporary old/new banks also need memory. Admission checks account conservatively for candidate capacity, and the existing Ultra sustained-load warning remains diagnostic. If capacity cannot be admitted, report failure rather than silently choose order 2.

## HRTF and verification

SOFA validator version 2 probes orders 1–3. Seven separate impulse trials excite channels 9–15 without lower-order content; require finite non-silent response and completed SDK tail. Imported datasets are revalidated on library use when the validation version differs; existing bytes and profile IDs are unchanged. A native environment decoder always uses the actual allocated order and selected HRTF. No personal HRTF is silently replaced.

- Host compile-time/runtime capacity regression in the existing PCM-ring CI gate.
- UltraConvolutionIntegrationTest checks native simulation channels, IR length, active/allocated order, actual decoded order, nonzero summed degree-3 field, complete tail, and capacity restoration on idle switching. It rejects order 4 and Ultra with an order-2 ceiling. The third-order PCM scan is opt-in, not a continuous production cost.
- EnvironmentDryParityTest compares direct-only high and Ultra outputs, including HRTF and time-of-flight, independent of stochastic reflections.
- EnvironmentRenderBudgetTest measures actual six-source render and reports order, IR channels, P99, PSS, misses and thermal status.
- Optional HrtfSofaFixtureTest creates the real order-3 environment with each supplied measured dataset.

Physical ARM64 test kit and listening remain required: test asymmetric rooms, lateral/ceiling/back reflections, head rotation, actual selected SOFA, export vs live at fixed pose, six music sources plus two effects, transitions and EOF. Do not interpret successful build or isolated degree-3 signals as evidence of audible improvement or sustained realtime stability on every phone.
