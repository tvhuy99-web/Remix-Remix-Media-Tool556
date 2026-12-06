#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
src="$root/app/src/main/cpp/audio_analysis"
ebur="$src/third_party/libebur128/ebur128"
fft="$src/third_party/pffft"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
: "${JAVA_HOME:?JDK is required for the JNI header}"
cc -std=gnu99 -O2 -I"$ebur" -I"$ebur/queue" -c "$ebur/ebur128.c" -o "$out/ebur.o"
cc -std=gnu99 -O2 -DPFFFT_STATIC_DEFINE -I"$fft/include/pffft" -I"$fft/src" -c "$fft/src/pffft.c" -o "$out/fft.o"
cc -std=gnu99 -O2 -DPFFFT_STATIC_DEFINE -I"$fft/include/pffft" -I"$fft/src" -c "$fft/src/pffft_common.c" -o "$out/fft_common.o"
c++ -std=c++17 -O2 -DPFFFT_STATIC_DEFINE -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -I"$ebur" -I"$fft/include/pffft" "$src/tests/analyzer_test.cpp" \
    "$out/ebur.o" "$out/fft.o" "$out/fft_common.o" -lm -o "$out/test"
"$out/test"
