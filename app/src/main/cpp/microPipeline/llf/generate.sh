#!/usr/bin/env bash
# Host Halide 21. Reuse the histogram runtime; emit no runtime or extra objects.
set -euo pipefail
src=$(cd -- "$(dirname -- "$0")" && pwd -P)
out=${1:-$src}
abi=${2:-all}
if [[ $# -gt 2 || ! $abi =~ ^(all|arm64-v8a|armeabi-v7a)$ ]]; then
    echo "Usage: $0 [output-directory [all|arm64-v8a|armeabi-v7a]]" >&2; exit 2
fi
: "${HALIDE_ROOT:=/usr}"
work=$(mktemp -d "$(realpath -- "${TMPDIR:-/tmp}")/micro-llf.XXXXXXXX")
trap 'if [[ $(realpath -- "$work") == "$work" && ${work##*/} == micro-llf.???????? ]]; then rm -f -- "$work/gen"; rmdir -- "$work"; fi' EXIT
"${CXX:-c++}" -O2 -std=c++17 "$src/generator.cpp" -I"$HALIDE_ROOT/include" -L"$HALIDE_ROOT/lib" \
    -Wl,-rpath,"$HALIDE_ROOT/lib" -lHalide_GenGen -lHalide -lpthread -ldl -o "$work/gen"
for arch in arm64-v8a armeabi-v7a; do
    [[ $abi == all || $abi == "$arch" ]] || continue
    case $arch in
        arm64-v8a) target=arm-64-android ;;
        armeabi-v7a) target=arm-32-android ;;
    esac
    mkdir -p "$out/$arch"
    # Relative output paths keep Halide's generated header guards stable.
    (
        cd -- "$out/$arch"
        generate() {
            local kernel=$1
            shift
            "$work/gen" -g micro_llf -f "micro_llf_$kernel" -o . -e static_library,c_header \
                target="$target-no_runtime-user_context" "$@"
        }
        generate tilt  analytic=true stripes=2
        generate three analytic=true stripes=3
        generate four  analytic=true stripes=4
        generate lut   analytic=false
    )
done
