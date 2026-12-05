"""Estimate a burst-specific, sensor-domain variance curve without resampling.

Independent frames select spatially quiet 64x64 RAW blocks; the remaining frames
measure temporal variance after per-frame planar detrending. A spatial checkerboard
holds out half the blocks from fitting. No demosaic, clipping, warping, or merge is
used. A same-color Haar MAD on the measurement frames cross-checks temporal noise.
Residual scene motion can inflate temporal variance; the smooth-block selection,
held-out checks, and selection-fraction sensitivity are reported rather than hidden.
"""
import argparse
import json
from pathlib import Path

import numpy as np
import tifffile
from scipy.optimize import nnls


def detrend(blocks):
    side = blocks.shape[-1]
    axis = np.arange(side, dtype=np.float32) - (side - 1) / 2
    centered = blocks - blocks.mean(axis=(-1, -2), keepdims=True)
    x = (centered * axis).mean(axis=(-1, -2), keepdims=True) / np.mean(axis**2)
    y = (centered * axis[:, None]).mean(axis=(-1, -2), keepdims=True) / np.mean(axis**2)
    return centered - x * axis - y * axis[:, None]


def measure(folder):
    manifest = json.loads((folder / 'manifest.json').read_text())
    frames = manifest['frames']
    assert len(frames) >= 12
    assert len({(f['exif']['ISO'], f['exif']['ExposureTime']) for f in frames}) == 1
    raw = [tifffile.memmap(folder / f['name']) for f in frames]
    h, w = raw[0].shape
    margin, block = 32, 64
    ny, nx = (h-2*margin)//block, (w-2*margin)//block
    yy, xx = np.mgrid[:ny, :nx]
    selection = np.arange(len(frames)) % 4 == 0
    rows = []
    cfa = np.fromstring(frames[0]['exif']['CFAPattern2'], sep=' ', dtype=int)
    black = np.fromstring(frames[0]['exif']['BlackLevel'], sep=' ')
    for site in range(4):
        sy, sx = divmod(site, 2)
        arrays = []
        for f, pixels in zip(frames, raw):
            bl = np.fromstring(f['exif']['BlackLevel'], sep=' ')[site % len(black)]
            plane = (pixels[margin+sy:margin+ny*block:2, margin+sx:margin+nx*block:2].astype('f4')-bl)/(f['exif']['WhiteLevel']-bl)
            arrays.append(plane.reshape(ny, 32, nx, 32).transpose(0, 2, 1, 3).reshape(-1, 32, 32))
        a = np.stack(arrays)
        del arrays
        guide = a[selection].mean(axis=0)
        texture = np.mean(detrend(guide)**2, axis=(-1, -2))
        measured = a[~selection]
        residual = detrend(measured)
        # Three planar coefficients are fitted to each 32x32 same-color patch.
        variance = np.var(residual, axis=0, ddof=1).mean(axis=(-1, -2))*1024/1021
        mean = guide.mean(axis=(-1, -2))
        # Unit-energy HH Haar rejects constant and planar scene structure.
        haar = (measured[..., 0::2, 0::2] - measured[..., 0::2, 1::2]
                - measured[..., 1::2, 0::2] + measured[..., 1::2, 1::2])*.5
        haar = haar.transpose(1, 0, 2, 3).reshape(len(mean), -1)
        haar_sigma = np.median(abs(haar-np.median(haar, axis=1)[:, None]), axis=1)/.6744897501960817
        # Independent halves test whether motion/illumination is time dependent.
        half = len(measured)//2
        va = np.var(residual[:half], axis=0, ddof=1).mean(axis=(-1, -2))*1024/1021
        vb = np.var(residual[half:], axis=0, ddof=1).mean(axis=(-1, -2))*1024/1021
        lower = -float(black[site])/(frames[0]['exif']['WhiteLevel']-float(black[site]))
        clip = ((measured <= lower) | (measured >= .98)).mean(axis=(0, 2, 3))
        for k in range(len(mean)):
            rows.append([site, int(cfa[site]), int(xx.ravel()[k]), int(yy.ravel()[k]),
                         mean[k], texture[k], variance[k], haar_sigma[k]**2,
                         va[k], vb[k], clip[k]])
        print('Measured CFA site', site, 'blocks', len(mean), flush=True)
    with tifffile.TiffFile(folder / frames[0]['name']) as tf:
        profiles = [list(t.value) for t in tf.pages[0].tags.values() if t.code == 51041]
    return np.asarray(rows, dtype='f8'), dict(frame_count=len(frames), selection_frames=np.flatnonzero(selection).tolist(),
        measurement_frames=np.flatnonzero(~selection).tolist(), profiles=profiles, raw_block=64, raw_margin=32,
        normalization='(raw - site black) / (white - site black), unclipped; sensor domain before layer scaling',
        exposure_layers=[f['layer'] for f in frames],
        columns=['site','color','block_x','block_y','mean','guide_texture','temporal_variance','haar_variance','early_variance','late_variance','clipped_fraction'])


def select(rows, fraction):
    valid = (rows[:, 4] > .012) & (rows[:, 4] < .75) & (rows[:, 10] < .0001)
    selected = np.zeros(len(rows), bool)
    # Separate CFA sites; logarithmic brightness bins span dark and bright data.
    bins = np.floor(np.log2(np.maximum(rows[:, 4], .001)) * 4).astype(int)
    for site in range(4):
        for b in np.unique(bins[valid]):
            indices = np.flatnonzero(valid & (rows[:, 0] == site) & (bins == b))
            if len(indices) < 8:
                continue
            chosen = indices[np.argsort(rows[indices, 5])[:max(3, int(len(indices)*fraction))]]
            selected[chosen] = True
    return selected


def fit(rows, column=6):
    x = np.column_stack([rows[:, 4], np.ones(len(rows))])
    y = rows[:, column]
    scale = np.maximum(y, 1e-10)
    fit = nnls(x/scale[:, None], y/scale)[0]
    for _ in range(5):
        predicted = np.maximum(x @ fit, 1e-10)
        ratio = y/predicted
        # Reject scene-motion or defective-pixel tails at the block level.
        keep = (ratio > .65) & (ratio < 1.5)
        assert keep.sum() >= 20
        fit = nnls(x[keep]/predicted[keep, None], y[keep]/predicted[keep])[0]
    return fit, keep


def estimate(rows, fraction=.25):
    selected = select(rows, fraction)
    checker = ((rows[:, 2]+rows[:, 3]) % 2 == 0)
    fits = []; report = []
    for color in range(3):
        train = rows[selected & checker & (rows[:, 1] == color)]
        test = rows[selected & ~checker & (rows[:, 1] == color)]
        coefficients, keep = fit(train)
        predicted = test[:, 4]*coefficients[0]+coefficients[1]
        rng = np.random.default_rng(941+color)
        bootstrap = [fit(train[rng.integers(0, len(train), len(train))])[0] for _ in range(100)]
        fits.extend(coefficients.tolist())
        report.append(dict(color=color, coefficients=coefficients.tolist(), training_blocks=len(train), retained_blocks=int(keep.sum()),
            held_out_blocks=len(test), brightness_range=np.percentile(train[:, 4],[0,100]).tolist(),
            confidence95=np.percentile(bootstrap,[2.5,97.5],axis=0).tolist(),
            held_out_variance_ratio_percentiles=np.percentile(test[:,6]/predicted,[10,50,90]).tolist(),
            haar_to_model_median=float(np.median(test[:,7]/predicted)),
            early_to_late_variance_median=float(np.median(test[:,8]/test[:,9])),
            haar_coefficients=fit(train,7)[0].tolist()))
    return dict(noise_profile=fits, selection_fraction=fraction, colors=report)


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('folder',type=Path);p.add_argument('output',type=Path);a=p.parse_args()
    a.output.mkdir(parents=True,exist_ok=True)
    cache=a.output/'blocks.npy'
    if cache.exists():
        rows=np.load(cache);metadata=json.loads((a.output/'metadata.json').read_text())
    else:
        rows,metadata=measure(a.folder);np.save(cache,rows);(a.output/'metadata.json').write_text(json.dumps(metadata,indent=2)+'\n')
    result=estimate(rows)
    result.update(method=__doc__,folder=str(a.folder.resolve()),metadata=metadata,
                  sensitivity=[estimate(rows,q) for q in (.15,.4)])
    (a.output/'estimated-noise.json').write_text(json.dumps(result,indent=2)+'\n')
    print(json.dumps({k:v for k,v in result.items() if k not in ('metadata','sensitivity')},indent=2))


if __name__=='__main__':main()
