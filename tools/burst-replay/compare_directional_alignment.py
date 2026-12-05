"""Compare the pinned CPU Jamy-L aligner on exact exported analytic raw pairs.

Run halide-align/tests/accuracy.cpp with ALIGN_ACCURACY_DUMP and restrict
ALIGN_ACCURACY_DUMP_SCENES to translation-only scenes. Evaluation samples the
same interior raw coordinates as that test, bilinearly sampling Jamy-L's grid.
The CPU port retains the reference algorithms; CUDA bitwise identity is not claimed.
"""
import argparse
import copy
import json
from pathlib import Path

import numba
import numpy as np
import torch
from scipy.ndimage import map_coordinates

import cpu_backend

ROOT = Path(__file__).resolve().parent


def run(args):
    cpu_backend.install(ROOT / 'reference/jamy-l', ROOT / 'outputs/cpu-source')
    from handheld_super_resolution.config import Config
    from handheld_super_resolution.params import update_snr_config, sanitize_config
    from handheld_super_resolution.utils_image import compute_grey_images
    import handheld_super_resolution.alignment as al
    torch.set_num_threads(8)
    numba.set_num_threads(8)
    results = []
    for case in sorted(args.pairs.iterdir()):
        if int(case.name.split('-')[0]) >= args.first_seed + args.seeds:
            continue
        if int(case.name.split('-')[0]) < args.first_seed:
            continue
        scene = case.name.split('-', 1)[1]
        if scene not in ('oriented', 'dim_oriented', 'dim_repetitive'):
            raise ValueError('This runner requires translation-only directional cases')
        w, h, dx, dy, shot, read = np.loadtxt(case / 'translation.txt')
        w, h = int(w), int(h)
        frames = [np.fromfile(case / name, dtype='<f2').astype('f4').reshape(h, w)
                  for name in ('base.f16', 'alt.f16')]
        # The analytic scene's channels [R,G,G,B] already form RGGB.
        cfg = Config()
        update_snr_config(cfg, 14.610)
        cfg.verbose = 0
        sanitize_config(cfg, (h, w))
        assert cfg.alignment.tile_sizes == [32, 32, 32, 16]
        grey = [compute_grey_images(cpu_backend.to_device(v), cfg.alignment.grey_method)
                for v in frames]
        yy, xx = np.mgrid[2:(h // 4 - 16) // 8 - 1, 2:(w // 4 - 16) // 8 - 1]
        # Photon test centers = 32*t+30.5. Jamy-L tile centers = 32*t+15.5.
        coords = [yy + 15 / 32, xx + 15 / 32]
        for mode in args.modes:
            c = copy.deepcopy(cfg)
            if mode == 'no_ica':
                c.alignment.ica.n_iter = 0
            if mode == 'nearest':
                c.alignment.flow_upscale_mode = 'nearest'
            if mode == 'narrow_middle':
                c.alignment.search_radii[1:3] = [1, 1]
            init = al.init_alignment(grey[0], c)
            stages = {}
            original = al.align_lvl

            def capture(*a, **kw):
                original(*a, **kw)
                level = kw['l']
                scale = np.prod(c.alignment.factors[:level + 1])
                f = a[7].detach().numpy() * scale
                # Translation truth is constant, so no center-offset correction
                # is necessary for this stage diagnostic (includes border tiles).
                stages[str(level)] = float(np.linalg.norm(f - [dx, dy], axis=-1).mean())

            al.align_lvl = capture
            try:
                flow = al.align(*init, grey[1], c).copy_to_host()
            finally:
                al.align_lvl = original
            sampled = np.stack([map_coordinates(flow[..., k], coords, order=1,
                                                mode='nearest') for k in range(2)], -1)
            error = np.linalg.norm(sampled - [dx, dy], axis=-1)
            result = dict(case=case.name, mode=mode, mean_raw_px=float(error.mean()),
                          p95_raw_px=float(np.percentile(error, 95)),
                          bad2_fraction=float((error > 2).mean()),
                          stage_mean_including_borders=stages)
            results.append(result)
            print(json.dumps(result), flush=True)
            args.output.write_text(json.dumps(results, indent=2))


if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('--pairs', type=Path, required=True)
    p.add_argument('--output', type=Path, required=True)
    p.add_argument('--first-seed', type=int, default=2701)
    p.add_argument('--seeds', type=int, default=3)
    p.add_argument('--modes', nargs='+', default=['full', 'no_ica', 'nearest', 'narrow_middle'],
                   choices=['full', 'no_ica', 'nearest', 'narrow_middle'])
    run(p.parse_args())
