#!/usr/bin/env bash
# Build only. Run from the repository root. No Gradle, app install or camera access.
set -euo pipefail
src=$(cd -- "$(dirname -- "$0")" && pwd -P)
out=${1:-build/llf-bench}
mkdir -p "$out"
: "${HALIDE_ROOT:=/usr}"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to your NDK directory}"
"${CXX:-c++}" -std=c++17 -O2 "$src/llf_generator.cpp" -I"$HALIDE_ROOT/include" \
  -L"$HALIDE_ROOT/lib" -Wl,-rpath,"$HALIDE_ROOT/lib" -lHalide_GenGen -lHalide -lpthread -ldl -o "$out/gen"
for s in root slide hybrid; do
  case "$s" in root) v=0 ;; slide) v=3 ;; hybrid) v=2 ;; esac
  "$out/gen" -g classic_llf -f "llf_$s" -o "$out" -e static_library,c_header,stmt target=arm-64-android-no_runtime folded_levels=$v
done
"$out/gen" -r llf_runtime -o "$out" -e static_library target=arm-64-android
"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android26-clang++" \
  -std=c++17 -static-libstdc++ -O3 -I"$out" -I"$src/../../halide/include" "$src/bench.cpp" \
  "$out/llf_root.a" "$out/llf_slide.a" "$out/llf_hybrid.a" "$out/llf_runtime.a" -llog -ldl -o "$out/llf_bench"
