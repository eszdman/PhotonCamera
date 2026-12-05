#!/usr/bin/env python3
"""Validate the production spatial Java fitter before caps or persistent storage.

Uses the exact progressive Gaussian blend, raw integer/FP16 staging, lower
64*sqrt(3) RAW fitting axis, and the current native CFA-aware four-tap binning
(interior taps; histogram borders are excluded). No Android runtime is needed.

Run:
  python3 tools/noise-blend-calibration/spatial_validation.py
  python3 tools/noise-blend-calibration/spatial_validation.py --quick --json report.json

The optional report is evidence, not a calibration file loaded by the app.
No production source or device data is modified by this script.
"""
from __future__ import annotations

import argparse
import collections
import csv
import io
import json
import math
from pathlib import Path
import struct
import subprocess
import tempfile

import numpy as np

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
HELPER = REPO / 'app/src/main/java/com/particlesdevs/photoncamera/util/AdaptiveNoiseModel.java'
CALIBRATION = HELPER.with_name('NoiseHistogramCalibration.java')
GRID = [(0, 0), (1, 0), (-1, 0), (0, 1), (0, -1), (1, 1), (1, -1), (-1, 1), (-1, -1)]
GAUSS = np.array([math.exp(-.5*(x*x+y*y)) for x, y in GRID])
GAUSS /= GAUSS.sum()
BINS = 64
BRIGHTNESS_SCALE = BINS * math.sqrt(3)
LEGACY = [.23862, .17435, .14193, .12277, .10907, .10082, .09468, .08916, .08433]
BLACK, RANGE = 64, 959


def native_taps(ox: int, oy: int, cfa: int):
    """Interior raw coordinates for one binned output, matching allocator.cpp."""
    x, y = 2*ox+1, 2*oy+1
    odd = cfa in (0, 3)
    green = ((ox-oy) % 2 != 0) if odd else ((ox-oy) % 2 == 0)
    if green and odd:
        return [(x, y-1), (x, y+1), (x-1, y), (x+1, y)]
    if green:
        return [(x-1, y-1), (x+1, y+1), (x, y-2), (x, y+2)]
    if ox % 2 == 0 and oy % 2 == 0:
        return [(x-1, y-1), (x+1, y-1), (x-1, y+1), (x+1, y+1)]
    if ox % 2 == 1 and oy % 2 == 1:
        return [(x-2, y), (x+2, y), (x, y-2), (x, y+2)]
    if oy % 2 == 0:
        return [(x-2, y-1), (x+2, y-1), (x-2, y+1), (x+2, y+1)]
    return [(x-1, y-2), (x+1, y-2), (x-1, y+2), (x+1, y+2)]


def spatial_response(binned=False, cfa=0):
    """STD of residual / STD of one output pixel for uniform white noise.

    Full resolution: a quad mean contributes a .5 STD factor.
    Binned: compose luma + H with the native input taps, including CFA packing
    shift. Each raw coefficient is H/16; output-pixel variance is raw variance/4.
    """
    highpass = -GAUSS.copy()
    highpass[0] += 1
    if not binned:
        return .5 * float(np.linalg.norm(highpass))
    sx, sy = (cfa % 2, cfa // 2) if cfa in (1, 2) else (0, 0)
    coefficients = collections.defaultdict(float)
    for (dx, dy), weight in zip(GRID, highpass):
        for by in range(2):
            for bx in range(2):
                for x, y in native_taps(2*dx-sx+bx, 2*dy-sy+by, cfa):
                    coefficients[x, y] += weight / 16
    return math.sqrt(4 * sum(v*v for v in coefficients.values()))


def response(frames, binned=False, cfa=0):
    weights = GAUSS[:frames] / GAUSS[:frames].sum()
    return spatial_response(binned, cfa) * float(np.linalg.norm(weights))


def variance_scale(c, s, o, raw_step):
    """Mirror Java only to construct bins; the runner verifies the actual API."""
    sensor_range = max(min(4*math.sqrt(s/3+o), 1), 8*raw_step, .00025)
    return (BINS-1)/(c*sensor_range)


def shift(a, dx, dy):
    ys = np.clip(np.arange(a.shape[0])+dy, 0, a.shape[0]-1)
    xs = np.clip(np.arange(a.shape[1])+dx, 0, a.shape[1]-1)
    return a[ys[:, None], xs[None, :]]


def bayer_bin(raw, cfa):
    """Native linear taps with edge clamping (excluded from fit statistics)."""
    out = np.empty((raw.shape[0]//2, raw.shape[1]//2))
    for py in range(2):
        ys = np.arange(py, out.shape[0], 2)
        for px in range(2):
            xs = np.arange(px, out.shape[1], 2)
            value = np.zeros((len(ys), len(xs)))
            for tx, ty in native_taps(px, py, cfa):
                dx, dy = tx-(2*px+1), ty-(2*py+1)
                iy = np.clip(2*ys+1+dy, 0, raw.shape[0]-1)
                ix = np.clip(2*xs+1+dx, 0, raw.shape[1]-1)
                value += raw[iy[:, None], ix[None, :]]
            out[ys[:, None], xs[None, :]] = value
    return np.minimum(out, 65535)


def pack(raw, cfa):
    sx, sy = (cfa % 2, cfa // 2) if cfa in (1, 2) else (0, 0)
    ys = 2*np.arange(raw.shape[0]//2+sy)-sy
    xs = 2*np.arange(raw.shape[1]//2+sx)-sx
    return np.stack([raw[np.clip(ys+dy, 0, raw.shape[0]-1)[:, None],
                         np.clip(xs+dx, 0, raw.shape[1]-1)[None, :]]
                     for dy, dx in ((0, 0), (0, 1), (1, 0), (1, 1))], axis=-1)


def blur(a, sigma=1.2):
    radius = int(math.ceil(3*sigma))
    weights = np.exp(-np.arange(-radius, radius+1)**2/(2*sigma*sigma))
    weights /= weights.sum()
    out = sum(w*shift(a, k-radius, 0) for k, w in enumerate(weights))
    return sum(w*shift(out, 0, k-radius) for k, w in enumerate(weights))


def scene_for(name, raw_size, seed):
    rng = np.random.default_rng(seed)
    y, x = np.mgrid[:raw_size, :raw_size] / (raw_size-1)
    base = .02 + .24*x + .015*y
    field = .7*blur(rng.standard_normal(base.shape)) + .3*rng.standard_normal(base.shape)
    field *= .025 / field.std()
    if name in ('device_gradient', 'device_tiles'):
        # Same coverage shape as the phone regression: most RAW values are
        # outside the deliberately lower fitting region.
        scene = .9*x*(.55+.45*y)
        scene[:, :16] = 0
        if name == 'device_tiles':
            yy, xx = np.mgrid[:raw_size, :raw_size]
            scene += 2*field*((xx//64+yy//64) % 3 == 0)
    elif name == 'localized_texture':
        # The clean and textured brightness ranges are adjacent in the same RAW region.
        scene = base + field*((base >= .08) & (base <= .16))
    elif name == 'all_texture':
        scene = base + field
    elif name == 'dark_clipping':
        scene = -.015 + .15*x + .01*y
    elif name == 'smooth':
        scene = base
    else:
        raise ValueError(name)
    return np.clip(scene, 0, .98)


def measure(scene, s, o, frames, seed, binned=False, cfa=0, quantized=True):
    rng = np.random.default_rng(seed)
    weights = GAUSS[:frames] / GAUSS[:frames].sum()
    acc = None
    for (dx, dy), weight in zip(GRID[:frames], weights):
        # Controlled small motion; source texture remains correlated across the burst.
        hx, hy = rng.integers(-2, 3, size=2)
        intensity = shift(scene, hx, hy)
        noisy = intensity + rng.standard_normal(scene.shape)*np.sqrt(s*intensity+o)
        if quantized:
            raw = np.clip(np.rint(BLACK + RANGE*noisy), 0, 65535)
            if binned:
                raw = bayer_bin(raw, cfa)
            normalization = RANGE*(4 if binned else 1)
            black = BLACK*(4 if binned else 1)
            normalized = np.clip((raw-black)/normalization, 0, 1)
        else:
            normalized = np.clip(bayer_bin(noisy, cfa)/4 if binned else noisy, 0, 1)
        packed = pack(normalized.astype(np.float16).astype(np.float32), cfa)
        value = shift(packed, dx, dy)*weight
        acc = value if acc is None else acc+value
        acc = acc.astype(np.float16).astype(np.float32)
    luma = acc.mean(axis=-1)
    mean = sum(np.float32(w)*shift(luma, dx, dy) for (dx, dy), w in zip(GRID, GAUSS))
    statistic = np.abs(luma-mean)
    brightness = np.sqrt(np.maximum(mean, 0)+1e-8)
    # Adaptive production sampling keeps at least ~16k positions where the
    # packed image permits it, then excludes the two-pixel calibrated border.
    stride = 3
    while stride > 1 and luma.size/(stride*stride) < 16384:
        stride -= 1
    start = math.ceil(2/stride)*stride
    return brightness[start:-2:stride, start:-2:stride], statistic[start:-2:stride, start:-2:stride]


def histogram(br, statistic, scale):
    rows = np.minimum(BINS-1, (br*BRIGHTNESS_SCALE).astype(int))
    cols = np.minimum(BINS-1, (statistic*scale).astype(int))
    return np.bincount((rows*BINS+cols).ravel(), minlength=BINS*BINS).astype('>i4')


def build_cases(quick):
    result = []
    seeds = (8,) if quick else (8, 19, 71)
    for seed in seeds:
        for s, o in ((5e-5, 1e-7), (5e-4, 1e-6)):
            for frames in (1, 3, 5, 9):
                for name in ('smooth', 'localized_texture', 'all_texture', 'dark_clipping'):
                    result.append(dict(name=name, s=s, o=o, frames=frames, seed=seed,
                                       binned=False, cfa=0, raw_size=512, prior_scale=1))
        for cfa in (0, 1, 2, 3):
            for name in ('smooth', 'localized_texture'):
                result.append(dict(name=name, s=5e-5, o=1e-7, frames=9, seed=seed,
                                   binned=True, cfa=cfa, raw_size=1024, prior_scale=1))
        # Range-selection sensitivity: the prior only chooses the histogram axis.
        for prior in (.25, 4):
            result.append(dict(name='smooth', s=5e-5, o=1e-7, frames=9, seed=seed,
                               binned=False, cfa=0, raw_size=512, prior_scale=prior))
        for frames in (1, 3, 5, 9):
            for name in ('smooth', 'localized_texture'):
                result.append(dict(name=name, s=5e-5, o=1e-7, frames=frames, seed=seed,
                                   binned=False, cfa=0, raw_size=256, prior_scale=1))
        for name in ('sparse_dips', 'sparse_only', 'overflow_only'):
            result.append(dict(name=name, s=5e-5, o=1e-7, frames=9, seed=seed,
                               binned=False, cfa=0, raw_size=0, prior_scale=1))
        for frames in (1, 3, 5, 9):
            for name in ('device_gradient', 'device_tiles'):
                result.append(dict(name=name, s=.005, o=1e-5, frames=frames, seed=seed,
                                   binned=False, cfa=0, raw_size=256, prior_scale=3))
    return result


def decode_model(text):
    if text == 'null':
        return None
    s, o, points, rows, texture_rows = text.split(',')
    return dict(s=float(s), o=float(o), points=int(points), rows=int(rows), texture_rows=int(texture_rows))


def synthetic_histogram(item, scale, c):
    """Known half-normal rows with isolated low-variance anomalies/censoring."""
    rng = np.random.default_rng(item['seed'])
    hist = np.zeros((BINS, BINS), dtype=np.int32)
    for row in range(17, 58):
        if item['name'] == 'sparse_only' and row not in (18, 29, 43, 55):
            continue
        if item['name'] == 'overflow_only':
            hist[row, -1] = 128
            continue
        b = ((row+.5)/BRIGHTNESS_SCALE)**2
        variance = item['s']*b+item['o']
        if item['name'] == 'sparse_dips' and row in (20, 32, 46, 54):
            variance *= .15
        residual = np.abs(rng.standard_normal(128))*c*math.sqrt(variance)
        columns = np.minimum(BINS-1, (residual*scale).astype(int))
        hist[row] = np.bincount(columns, minlength=BINS)
    return hist.astype('>i4').ravel()


def evaluate(quick=False):
    cases = build_cases(quick)
    payload = io.BytesIO()
    payload.write(struct.pack('>i', len(cases)))
    for item in cases:
        marginal_scale = .25 if item['binned'] else 1
        s, o = item['s']*marginal_scale, item['o']*marginal_scale
        c = response(item['frames'], item['binned'], item['cfa'])
        prior_s, prior_o = item['prior_scale']*s, item['prior_scale']*o
        raw_step = 1/(RANGE*(4 if item['binned'] else 1))
        scale = variance_scale(c, prior_s, prior_o, raw_step)
        legacy_scale = (BINS-1)/(LEGACY[item['frames']-1]*.12)
        payload.write(struct.pack('>iiddddd', BINS, BINS, BRIGHTNESS_SCALE, scale,
                                  c, legacy_scale, LEGACY[item['frames']-1]))
        payload.write(struct.pack('>iiiddd', item['frames'], int(item['binned']), item['cfa'],
                                  prior_s, prior_o, raw_step))
        if item['raw_size'] == 0:
            payload.write(synthetic_histogram(item, scale, c).tobytes())
            payload.write(synthetic_histogram(item, legacy_scale, c).tobytes())
        else:
            br, statistic = measure(scene_for(item['name'], item['raw_size'], item['seed']),
                                    item['s'], item['o'], item['frames'], item['seed']+100,
                                    item['binned'], item['cfa'])
            payload.write(histogram(br, statistic, scale).tobytes())
            payload.write(histogram(br, statistic, legacy_scale).tobytes())
    with tempfile.TemporaryDirectory(prefix='photon-spatial-') as temporary:
        subprocess.run(['javac', '-d', temporary, str(HELPER), str(CALIBRATION),
                        str(HERE/'SpatialFitRunner.java')], check=True)
        completed = subprocess.run(['java', '-cp', temporary, 'SpatialFitRunner'], input=payload.getvalue(),
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True)
    lines = completed.stdout.decode().splitlines()
    if len(lines) != len(cases):
        raise RuntimeError('Java runner returned an incomplete result')
    for line in lines:
        index, fitted, legacy = line.split('\t')
        item = cases[int(index)]
        item['fitted'] = decode_model(fitted)
        item['legacy'] = decode_model(legacy)
        for policy in ('fitted', 'legacy'):
            m = item[policy]
            if m is None:
                continue
            scale = .25 if item['binned'] else 1
            m['sigma_ratios'] = {str(b):math.sqrt((m['s']*b+m['o'])/(scale*(item['s']*b+item['o'])))
                                 for b in (.03, .1, .2)}
    return cases


def verify_response():
    """Independent white-noise Monte Carlo check of the composed tap energies."""
    records = []
    for binned, cfa in ((False, 0), (True, 0), (True, 1), (True, 2), (True, 3)):
        size = 1024 if binned else 512
        for frames in (1, 3, 5, 9):
            _, statistic = measure(np.full((size, size), .1), 0, 1e-4, frames,
                                    1900+frames, binned, cfa)
            marginal_sigma = .005 if binned else .01
            observed = float(np.sqrt(np.mean(statistic**2)))/marginal_sigma
            expected = response(frames, binned, cfa)
            ratio = observed/expected
            records.append(dict(binned=binned, cfa=cfa, frames=frames,
                                expected=expected, observed=observed, ratio=ratio))
            if not .96 < ratio < 1.04:
                raise AssertionError(f'White-noise response does not match: {records[-1]}')
    return records


def check_cases(cases):
    """Report every miss; broad texture-only ambiguity is an explicit limitation."""
    failures = []
    limitations = []
    for item in cases:
        model = item['fitted']
        identity = {k:v for k,v in item.items() if k not in ('fitted', 'legacy')}
        if item['name'] == 'all_texture' and item['s'] > 1e-4:
            if model is not None:
                limitations.append(dict(case=identity, reason='texture resembles valid noise curve',
                                        sigma_ratios=model['sigma_ratios']))
            continue
        if item['name'] in ('sparse_only', 'overflow_only', 'all_texture'):
            if model is not None:
                failures.append(dict(case=identity, reason='expected uncertain fallback',
                                     sigma_ratios=model['sigma_ratios']))
            continue
        if model is None:
            failures.append(dict(case=identity, reason='expected known-noise recovery'))
            continue
        ratios = model['sigma_ratios']
        if not all(.7 <= value <= 1.4 for value in ratios.values()):
            failures.append(dict(case=identity, reason='raw sigma outside .7..1.4 of injected truth',
                                 sigma_ratios=ratios))
    return failures, limitations


def write_csv(path, cases):
    fields = ['name', 'seed', 's', 'o', 'frames', 'raw_size', 'binned', 'cfa', 'prior_scale',
              'policy', 'fit_s', 'fit_o', 'rows', 'texture_rows', 'sigma_ratio_0.03',
              'sigma_ratio_0.1', 'sigma_ratio_0.2']
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('w', newline='') as target:
        writer = csv.DictWriter(target, fieldnames=fields)
        writer.writeheader()
        for item in cases:
            for policy in ('fitted', 'legacy'):
                row = {k:item[k] for k in fields if k in item}
                row['policy'] = policy
                model = item[policy]
                if model is not None:
                    row.update(fit_s=model['s'], fit_o=model['o'], rows=model['rows'],
                               texture_rows=model['texture_rows'])
                    row.update({f'sigma_ratio_{b}':model['sigma_ratios'][str(b)]
                                for b in (.03, .1, .2)})
                writer.writerow(row)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--quick', action='store_true', help='one seed instead of three')
    parser.add_argument('--json', type=Path, help='optional result path')
    parser.add_argument('--csv', type=Path, help='optional flat comparison path')
    parser.add_argument('--check', action='store_true', help='exit nonzero on raw recovery/fallback misses')
    parser.add_argument('--verify-response', action='store_true', help='also simulate white-noise tap response')
    parser.add_argument('--responses-only', action='store_true')
    args = parser.parse_args()
    print('Spatial responses, full / binned CFA0,3 / binned CFA1,2:',
          spatial_response(), spatial_response(True, 0), spatial_response(True, 1))
    if args.responses_only:
        for f in range(1, 10):
            print(f, response(f), response(f, True, 0), response(f, True, 1))
        return
    cases = evaluate(args.quick)
    response_checks = verify_response() if args.verify_response else []
    failures, limitations = check_cases(cases)
    for item in cases:
        def cell(policy):
            model = item[policy]
            return 'fallback' if model is None else '/'.join(f'{x:.2f}' for x in model['sigma_ratios'].values())
        print(f"{item['name']:18} S={item['s']:.0e} f={item['frames']} "
              f"seed={item['seed']} size={item['raw_size']} bin={item['binned']} CFA={item['cfa']} prior={item['prior_scale']:<4} "
              f"raw sigma ratios new[{cell('fitted')}] old[{cell('legacy')}]")
    print(f'{len(cases)} cases; {len(failures)} recovery/fallback misses; '
          f'{len(limitations)} texture-only identifiability limitations')
    for failure in failures:
        print('FAIL:', failure)
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps({'note':'Raw fits before caps/storage; no ground-truth device claim.',
                                         'brightness_scale':BRIGHTNESS_SCALE,
                                         'failures':failures, 'limitations':limitations,
                                         'response_checks':response_checks, 'cases':cases}, indent=2)+'\n')
    if args.csv:
        write_csv(args.csv, cases)
    if args.check and failures:
        raise SystemExit(1)


if __name__ == '__main__':
    main()
