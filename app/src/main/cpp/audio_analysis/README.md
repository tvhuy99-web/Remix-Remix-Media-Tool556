# Audio Analyzer dependencies

Vendored libebur128 v1.2.6 (MIT) and PFFFT v1.0.0 (FFTPACK/UCAR BSD terms), with original notices. The bundled queue header carries its own BSD notice. Only required single-precision FFT files are included; no network downloads during builds or runtime.

## Upstream Git blob IDs
- jiixyj/libebur128@v1.2.6:COPYING: e3cebca683fcb5961b11b50150d6ed44e0dd4660
- jiixyj/libebur128@v1.2.6:ebur128/ebur128.c: 6550e899f1d2589c6768e2ec52fe4cbc97b4b7a5
- jiixyj/libebur128@v1.2.6:ebur128/ebur128.h: 707bec00c44b47b8bd5ad5077691c08792bba4f5
- jiixyj/libebur128@v1.2.6:ebur128/queue/sys/queue.h: daf4553d33e9a21d4fa8d730e00a1d34b48ee66d
- marton78/pffft@v1.0.0:LICENSE.txt: 1ee09cd56c1767a1ca1f81df90b4e62d9d33bab1
- marton78/pffft@v1.0.0:include/pffft/pffft.h: c332eabff0425a932705b7dcf00340f54dd8476d
- marton78/pffft@v1.0.0:src/pffft.c: 4862a4f840454620f0e1782dcb2afa01bea13cc1
- marton78/pffft@v1.0.0:src/pffft_common.c: 955889f7ea507006f0e68f4292fbb00e2f10e15f
- marton78/pffft@v1.0.0:src/pffft_priv_impl.h: cc88ba8fe8a30d4a3f691a1e963bb7b374cb52f3
- marton78/pffft@v1.0.0:src/simd/pf_float.h: eab27230e3762872168e4667f50abbf3afa5fda7
- marton78/pffft@v1.0.0:src/simd/pf_sse1_float.h: df73c2eeef7e1c7dfb1e9d191d2d9bd43044b000
- marton78/pffft@v1.0.0:src/simd/pf_neon_float.h: c7a547f017ca126fa7a3ab34a1a7fedd7aca316a
- marton78/pffft@v1.0.0:src/simd/pf_altivec_float.h: ef2526df317f7f91c84997206859088caec8e53e
- marton78/pffft@v1.0.0:src/simd/pf_scalar_float.h: 4588588a53346f60fb98f2cc9d3cbc62c34f4071

## Measurement contract (P3 audit)

- FFprobe reads only required metadata; FFmpeg decoding rejects rate/layout changes and reported decoder errors. The explicit aresample filter converts sample format only to float64. Input is opened read-only; no decoded intermediate file.
- Integrated loudness/LRA use libebur128 histogram mode (approximately 0.1 LU bins). True-peak method is 4x below 96 kHz, 2x below 192 kHz, sample peak only at 192 kHz. These are estimates, not a claim of complete EBU certification.
- FFT energy is grouped directly by FFT-bin frequency for the three broad bands; DC is excluded. The 64-band display cannot resolve frequencies below the FFT resolution. Short-term loudness is queried approximately once per second.
- Full-scale warning ranges store exact first/last hit frames per block, then group nearby hits (up to 100 ms between groups); they do not imply continuous clipping. Quiet intervals are consecutive complete blocks with peak <= -60 dBFS for at least one second. Both lists are capped at 128 entries, with omitted counts. Timeline timestamps are decoded sample positions, not a guarantee of container PTS alignment.
- Native CI tests exercise the host C++ implementation. Android instrumented tests exercise FFmpegKit, SAF, JNI, source preservation and lease release; these require a compatible ARM64 device and are not run by the existing host CI.
