# Third-party notices

- AndroidX, Jetpack Compose, Kotlin, kotlinx.coroutines và OkHttp: Apache License 2.0.
- ONNX Runtime: MIT.
- LiteRT: Apache License 2.0.
- FFmpegKit maintained, FFmpeg và codec đi kèm: theo giấy phép của gói phân phối.
- Smart Exception Java/Common 0.2.1: BSD 3-Clause.
- `jackjiangxinfa/demucs-onnx`: Apache License 2.0 theo metadata nguồn.
- `gyoom-sa/UVR-MDX-LiteRT`: MIT theo metadata nguồn.
- `modelscope/ClearerVoice-Studio`, model `MossFormer2_SE_48K`: Apache License 2.0.
- Bản xuất ONNX `TigreGotico/audiosronnx-mossformer2`: Apache License 2.0, kế thừa từ ClearerVoice-Studio.

Các model được tải khi chạy và không nằm trong kho mã nguồn.
- Steam Audio SDK 4.8.1: Apache License 2.0; binary Android ARM64 và header được ghim bằng SHA-256 trong `app/src/main/cpp/third_party/steam_audio/METADATA.json`.

## Bundled BRIR / HRTF Impulse Responses (48 kHz True-Stereo)
- **WDR Control Room 1 BRIR (KU100)** — TH Köln (Stade, Bernschütz & Rühl 2012), CC BY-SA 3.0.
- **TH Köln KU100 HRTF** — TH Köln (Bernschütz), CC BY-SA 3.0.
- **FABIAN HRTF (TU Berlin)** — TU Berlin (Brinkmann et al., JAES 2017), CC BY 4.0.
- **Synthetic Binaural Room** — M0Rf30/easyeffects-presets (MIT).

## PFFFT (Pretty Fast FFT)
- Source: https://github.com/marton78/pffft (derived from Julien Pommier's PFFFT)
- License: BSD-like (see `app/src/main/cpp/third_party/pffft/LICENSE.txt`)

## Oboe
- Google Oboe 1.9.3, commit b15f5e39c01a7ada306d959e5129620b145fb8b4 — Apache License 2.0; statically linked into mediatool_spatial. Source: https://github.com/google/oboe/tree/b15f5e39c01a7ada306d959e5129620b145fb8b4. License: app/src/main/assets/licenses/oboe_apache_2.txt.
