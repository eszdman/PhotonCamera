#!/usr/bin/env bash
# Build the gallery AOT package with a host Halide 21.0.0 installation.
set -euo pipefail
src=$(cd -- "$(dirname -- "$0")" && pwd -P)
out=${1:-$src}
abi=${2:-all}
if [[ $# -gt 2 || ! $abi =~ ^(all|arm64-v8a|armeabi-v7a)$ ]]; then
    echo "Usage: $0 [output-directory [all|arm64-v8a|armeabi-v7a]]" >&2; exit 2
fi
: "${HALIDE_ROOT:=/usr}"
work=$(mktemp -d "${TMPDIR:-/tmp}/gallery-aot.XXXXXXXX")
trap 'if [[ $(realpath -- "$work") == "$work" && ${work##*/} == gallery-aot.* ]]; then rm -rf -- "$work"; fi' EXIT
"${CXX:-c++}" -O2 -std=c++17 "$src/generator.cpp" -I"$HALIDE_ROOT/include" -L"$HALIDE_ROOT/lib" \
    -Wl,-rpath,"$HALIDE_ROOT/lib" -lHalide_GenGen -lHalide -lpthread -ldl -o "$work/gen"
for arch in arm64-v8a armeabi-v7a; do
    [[ $abi == all || $abi == "$arch" ]] || continue
    case $arch in
        arm64-v8a) target=arm-64-android ;;
        armeabi-v7a) target=arm-32-android ;;
    esac
    mkdir -p "$out/$arch"
    # Halide includes -o in header guards: use a stable relative path.
    (
        cd -- "$out/$arch"
        for kernel in hist_serial hist_parallel hist_scene hist_half hist_unorm hist_preview develop_preview preview_meter; do
            "$work/gen" -g "$kernel" -f "$kernel" -o . -e static_library,c_header target="$target-no_runtime"
        done
        "$work/gen" -r hist_runtime -o . -e static_library target="$target"
    )
done
