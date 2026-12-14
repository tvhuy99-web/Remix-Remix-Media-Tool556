#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
src=app/src/main/cpp
flags=(-std=c++17 -Wall -Wextra -Werror -pthread -I"$src")
"${CXX:-c++}" "${flags[@]}" -O2 "$src/tests/stereo_pcm_ring_test.cpp" -o "$tmp/ring-test"
timeout 60s "$tmp/ring-test"
"${CXX:-c++}" "${flags[@]}" -O1 -g -fsanitize=undefined -fno-omit-frame-pointer "$src/tests/stereo_pcm_ring_test.cpp" -o "$tmp/ring-sanitized"
timeout 60s "$tmp/ring-sanitized"
"${CXX:-c++}" "${flags[@]}" -O2 "$src/tests/propagation_delay_test.cpp" -o "$tmp/propagation-test"
timeout 60s "$tmp/propagation-test"
"${CXX:-c++}" "${flags[@]}" -O1 -g -fsanitize=undefined -fno-omit-frame-pointer "$src/tests/propagation_delay_test.cpp" -o "$tmp/propagation-sanitized"
timeout 60s "$tmp/propagation-sanitized"
"${CXX:-c++}" "${flags[@]}" -O2 "$src/tests/environment_ambisonics_test.cpp" -o "$tmp/hoa-test"
timeout 60s "$tmp/hoa-test"

"${CXX:-c++}" "${flags[@]}" -O2 "$src/tests/spatial_path_alignment_test.cpp" -o "$tmp/alignment-test"
timeout 60s "$tmp/alignment-test"

"${CXX:-c++}" "${flags[@]}" -O2 "$src/tests/spatial_response_test.cpp" -o "$tmp/response-test"
timeout 60s "$tmp/response-test"

"${CXX:-c++}" "${flags[@]}" -O2 "$src/tests/environment_dsp_lane_pool_test.cpp" -o "$tmp/dsp-lane-test"
timeout 60s "$tmp/dsp-lane-test"
"${CXX:-c++}" "${flags[@]}" -O1 -g -fsanitize=undefined -fno-omit-frame-pointer "$src/tests/environment_dsp_lane_pool_test.cpp" -o "$tmp/dsp-lane-sanitized"
timeout 60s "$tmp/dsp-lane-sanitized"
