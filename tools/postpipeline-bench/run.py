#!/usr/bin/env python3
"""Run installed isolated benchmark; preserve the user's allocator debug property."""
import argparse
import subprocess
from pathlib import Path


def adb(*args, **kwargs):
    return subprocess.run(["adb", *args], check=True, **kwargs)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package", default="com.particlesdevs.photoncamera.app.posttexturebench")
    parser.add_argument("--input", required=True, help="Readable device DNG path")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--runs", type=int, default=5)
    parser.add_argument("--denoise", choices=["true", "false"], default="true")
    parser.add_argument("--trace", action="store_true", help="Log per-allocation metadata; not for final timing")
    parser.add_argument("--modes", nargs="+", default=["off", "pool", "on"])
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    prop = "debug.photon.texture_allocator"
    properties = [prop, "debug.photon.texture_trace"]
    old = {key: adb("shell", "getprop", key, capture_output=True, text=True).stdout.strip()
           for key in properties}
    try:
        adb("shell", "setprop", properties[1], "1" if args.trace else "0")
        for index, mode in enumerate(args.modes):
            if mode not in {"off", "pool", "on"}:
                raise ValueError("Mode must be off, pool or on")
            adb("shell", "setprop", prop, mode)
            name = f"{index:02d}-{mode}"
            with (args.output / (name + "-logcat.txt")).open("w") as stream:
                logger = subprocess.Popen(["adb", "logcat", "-T", "1", "-v", "threadtime",
                                           "PostTextureBenchmark:I", "PostTextures:I", "TexturePool:I",
                                           "PostPipeline:I", "AndroidRuntime:E", "*:S"], stdout=stream)
                try:
                    command = ["shell", "am", "instrument", "-w", "-r", "-e", "class",
                               "com.particlesdevs.photoncamera.processing.postpipeline.PostTextureBenchmark",
                               "-e", "reprocessInput", args.input, "-e", "benchmarkRuns", str(args.runs),
                               "-e", "benchmarkDenoise", args.denoise,
                               "-e", "reprocessPreview", name + ".jpg",
                               args.package + ".test/androidx.test.runner.AndroidJUnitRunner"]
                    result = adb(*command, capture_output=True, text=True, timeout=1200)
                    (args.output / (name + "-instrumentation.txt")).write_text(result.stdout + result.stderr)
                    print(result.stdout, flush=True)
                    if "OK (1 test)" not in result.stdout:
                        raise RuntimeError(f"Benchmark {name} did not pass")
                finally:
                    logger.terminate()
                    logger.wait(timeout=10)
            with (args.output / (name + ".jpg")).open("wb") as stream:
                adb("exec-out", "run-as", args.package, "cat", "cache/" + name + ".jpg", stdout=stream)
            battery = adb("shell", "dumpsys", "battery", capture_output=True, text=True)
            (args.output / (name + "-battery.txt")).write_text(battery.stdout)
    finally:
        for key, value in old.items():
            adb("shell", "setprop", key, value or "\"\"")


if __name__ == "__main__":
    main()
