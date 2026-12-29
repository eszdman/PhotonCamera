# Classic LLF at 320 × 240: Halide ARM64 scheduling benchmark

The hybrid is the best of these three schedules for the tested phone. Keep the 80 × 60 and smaller reconstructions at `compute_root`, fold the 160 × 120 reconstruction into four rows, and compute the 320 × 240 reconstruction a row at a time alongside RGB output. Compared with folding all three levels, this avoids restarting the 80 × 60 producer's row window inside the 160 × 120 producer. Compared with materializing everything, it removes a full-size intermediate.

## On-device measurements

Android 2304FPN6DG, SM8550 (Snapdragon 8 Gen 2), Halide 21 ARM64 AOT, four-wide float vectors, one pinned calling thread. Times are **median / p95 milliseconds per frame**. Two separate paired experiments used the same materialized baseline. Each row has 540 pairs (3 runs × 60 pairs × 3 inputs). Paired change is the median of `(alternative_ns / root_ns - 1) × 100`, not the ratio of the two separate medians.

| Core | Materialized | Alternative | Alternative time | Paired change |
|---|---:|---|---:|---:|
| 3, performance | 3.494 / 3.628 | sliding | 4.033 / 4.135 | +15.1% |
| 0, efficiency | 9.955 / 11.237 | sliding | 11.184 / 12.735 | +12.3% |
| 3, performance | 3.478 / 3.591 | hybrid | 3.351 / 3.469 | −3.7% |
| 0, efficiency | 10.269 / 11.464 | hybrid | 9.749 / 11.442 | −4.3% |

Peak live Halide heap requests: **768,000 bytes** materialized, **547,200 bytes** sliding or hybrid (28.75% less). Counts exclude buffers on the stack, input, output, remap table, allocator padding and retained pool capacity. They are not process RSS. The final runs had no migration discards. No clocks were locked. Battery drain, concurrent camera load and GPU parity were not measured.

## Scope

The benchmark models the Classic path in LocalLaplacian2, not Low Halo or color protection. All variants share the same algorithm, differ only in reconstruction storage and scheduling, and produced bit-identical RGBA8 output on all three synthetic inputs. The timing includes luminance conversion, the 5-tap binomial pyramid through 2 × 1, 24 remapped anchor planes starting at 40 × 30, coarse and fine reconstruction, RGB gain and byte packing. Fine levels interpolate a 512 × 24 table per tap. The table uses default detail 0.2, midtone 0.5 and zero highlight/shadow slopes. It is generated before timing. This is an isolated post-tone RGBA8 input/output benchmark with FP32 internals, not a bit-exact GPU test or an end-to-end camera measurement.

The runner tests a gradient, a high-contrast simulated interior and random RGB noise. It compares output before and after timing. Each process warms up for 48 calls after initial validation; every input alternates which kernel runs first. A custom scratch allocator reuses the same memory blocks. Each timed interval covers only one AOT call; setup, synthetic frame generation, affinity checks, validation, and CSV emission are excluded.

## Reproduce from the repository root

Linux x86-64, Halide 21 with GenGen, Android NDK (tested 28.2.13676358), Bash, Python 3, adb and one authorized arm64 Android device. `HALIDE_ROOT` defaults to `/usr`. Select CPUs available to the shell on that phone; use the same IDs in each run. If using the standalone archive instead of the repository, first copy the Halide 21 header `HalideRuntime.h` from your installation into `app/src/main/cpp/halide/include/` (create this directory). The archive's `results/slide` and `results/hybrid` contain raw CSV timings and validation logs. Run `python3 app/src/main/cpp/microPipeline/bench/report.py results/slide/*.csv` or substitute `hybrid`.

```bash
set -eu
b=app/src/main/cpp/microPipeline/bench
d=build/llf-bench
export ANDROID_NDK_HOME="$HOME/Android/Sdk/ndk/28.2.13676358"
bash "$b/build.sh" "$d"
remote=$(adb shell -T 'mktemp -d /data/local/tmp/photon-llf.XXXXXXXX')
[[ "$remote" =~ ^/data/local/tmp/photon-llf\.[a-zA-Z0-9]{8}$ ]]
adb push "$d/llf_bench" "$remote/bench"
adb shell "chmod 700 '$remote/bench'"
for variant in 0 1; do
  for run in 1 2 3; do
    for cpu in 3 0; do
      stem="$d/v$variant-cpu$cpu-run$run"
      adb shell -T "$remote/bench 60 $cpu $variant" > "$stem.csv" 2> "$stem.log"
    done
  done
  python3 "$b/report.py" "$d"/v"$variant"-*.csv
done
[[ $(adb shell -T "realpath '$remote/bench'") == "$remote/bench" ]]
adb shell "rm '$remote/bench' && rmdir '$remote'"
```

The last runner argument selects sliding (0) or hybrid (1) versus materialized. To inspect the window bounds and allocation sizes, open the generated Halide `.stmt` files. The benchmark is not linked into the APK.
