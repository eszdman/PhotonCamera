"""Time cubic/Lanczos GPU passes on identical data; restore the installed APKs."""
import argparse
import json
import os
from pathlib import Path
import re
import statistics
import subprocess

ROOT = Path(__file__).resolve().parents[2]
OUT = ROOT / 'tools/burst-replay/outputs/synthetic-maze/lanczos-isolated'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--transport', required=True)
    args = parser.parse_args()
    adb = ['adb', '-t', args.transport]
    OUT.mkdir(parents=True, exist_ok=True)
    version = ROOT / 'app/version.properties'
    original_version = version.read_bytes()
    try:
        with (OUT / 'build.log').open('w') as log:
            subprocess.run(['./gradlew', ':app:assembleDebug', ':app:assembleDebugAndroidTest', '--offline'],
                           cwd=ROOT, env={**os.environ, 'JAVA_HOME': '/usr/lib/jvm/java-21-openjdk'},
                           stdout=log, stderr=subprocess.STDOUT, check=True)
    finally:
        version.write_bytes(original_version)

    installed = []
    for suffix in ['', '.test']:
        package = 'com.particlesdevs.photoncamera' + suffix
        paths = subprocess.check_output(adb + ['shell', 'pm', 'path', package], text=True).strip().splitlines()
        if len(paths) != 1 or not paths[0].startswith('package:'):
            raise RuntimeError('Expected one installed APK for ' + package)
        backup = OUT / ('installed' + suffix + '.apk')
        subprocess.run(adb + ['pull', paths[0][8:], str(backup)], check=True)
        installed.append(backup)

    apk_dir = ROOT / 'app/build/outputs/apk/debug'
    apk = apk_dir / json.loads((apk_dir / 'output-metadata.json').read_text())['elements'][0]['outputFile']
    test_apk = ROOT / 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
    logs = None
    try:
        for path in [apk, test_apk]:
            subprocess.run(adb + ['install', '-r', '-d', '-t', str(path)], check=True)
        with (OUT / 'timings.log').open('w') as log:
            logs = subprocess.Popen(adb + ['logcat', '-T', '1', '-v', 'brief', '-s', 'CfaSamplingBench:I', '*:S'],
                                    stdout=log, stderr=subprocess.STDOUT)
            test = subprocess.run(adb + ['shell', 'am', 'instrument', '-w', '-r',
                                  '-e', 'class', 'com.particlesdevs.photoncamera.processing.opengl.CfaResidualFusionDeviceTest#benchmarkCubicVersusLanczos',
                                  '-e', 'cfaSamplingBenchmark', 'true',
                                  'com.particlesdevs.photoncamera.test/androidx.test.runner.AndroidJUnitRunner'],
                                  capture_output=True, text=True, timeout=240)
            (OUT / 'instrumentation.log').write_text(test.stdout + test.stderr)
            print(test.stdout, flush=True)
            test.check_returncode()
            if 'OK (1 test)' not in test.stdout:
                raise RuntimeError('Instrumentation did not pass')
    finally:
        if logs is not None:
            logs.terminate()
            logs.wait(timeout=10)
        errors = []
        for path in installed:
            result = subprocess.run(adb + ['install', '-r', '-d', '-t', str(path)])
            if result.returncode:
                errors.append(str(path))
        if errors:
            raise RuntimeError('APK restoration failed: ' + ', '.join(errors))

    records = [dict(field=int(f), round=int(r), mode=int(m), milliseconds=float(ms))
               for f, r, m, ms in re.findall(r'TIMING field=(\d+) round=(\d+) mode=(\d+) per_frame_ms=([\d.]+)',
                                            (OUT / 'timings.log').read_text())][-64:]
    assert len(records) == 64, len(records)
    summary = []
    for field in [0, 1]:
        for residual in [False, True]:
            modes = [2, 3] if residual else [0, 1]
            medians = [statistics.median(r['milliseconds'] for r in records if r['field'] == field and r['mode'] == m)
                       for m in modes]
            pairs = []
            for round_ in range(8):
                values = {r['mode']: r['milliseconds'] for r in records if r['field'] == field and r['round'] == round_}
                pairs.append(100 * (values[modes[1]] / values[modes[0]] - 1))
            summary.append(dict(field='varying' if field else 'constant', residual=residual,
                                cubic_ms=medians[0], lanczos_ms=medians[1],
                                paired_percent_median=statistics.median(pairs), paired_percent=pairs))
    result = dict(raw_size=[4096, 3072], repeats_per_measurement=3, rounds=8,
                  textures='RGBA16F', timing='warm dispatches + glFinish; excludes compile, upload, and readback',
                  summary=summary, measurements=records)
    (OUT / 'results.json').write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(summary, indent=2))


if __name__ == '__main__':
    main()
