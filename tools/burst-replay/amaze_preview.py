"""Render a calibrated Bayer preview through the native Vulkan AMaZE checkpoint."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

import numpy as np


def replay_binary():
    runner = shutil.which(os.environ.get('PHOTON_POST_REPLAY', 'post_replay'))
    if not runner:
        raise FileNotFoundError('Build post_replay and add it to PATH or set PHOTON_POST_REPLAY')
    return Path(runner)


def demosaic(raw, neutral, cfa=(2,1,1,0)):
    height,width=raw.shape
    # Re-anchor any Bayer layout to RGGB by reversible spatial flips. There is no
    # resampling, pixel offset, or color-plane interpolation in this step.
    if tuple(cfa) not in [(0,1,1,2),(1,0,2,1),(1,2,0,1),(2,1,1,0)]:
        raise ValueError('Unsupported Bayer pattern '+str(cfa))
    if width%2 or height%2:
        raise ValueError('Bayer re-anchoring requires even image dimensions')
    red=tuple(cfa).index(0)
    ys=slice(None,None,-1) if red//2 else slice(None)
    xs=slice(None,None,-1) if red%2 else slice(None)
    raw=np.array(raw[ys,xs],dtype='f4',order='C',copy=True)
    pattern=(0,1,1,2)
    for sy in range(2):
        for sx in range(2): raw[sy::2,sx::2]/=neutral[pattern[2*sy+sx]]
    np.clip(raw, 0, 1, out=raw)
    with tempfile.TemporaryDirectory() as directory:
        source = Path(directory) / 'calibrated.f32'
        result = Path(directory) / 'rgb.rgba16f'
        raw.astype('<f4', copy=False).tofile(source)
        subprocess.run([str(replay_binary()), 'amaze', str(width), str(height), '1024',
                        str(source), str(result)], check=True)
        rgb = np.fromfile(result, dtype='<f2').reshape(height, width, 4)[:, :, :3]
    return rgb[ys,xs].astype('f4') * np.asarray(neutral, dtype='f4')


if __name__=='__main__':
    neutral=np.array([.4453125,1,.7119140625])
    yy,xx=np.mgrid[:256,:256]
    rgb=np.stack([.12+.05*xx/256,.22+.03*yy/256,.3+.04*(xx+yy)/512],-1).astype('f4')
    for pattern in [(0,1,1,2),(1,0,2,1),(1,2,0,1),(2,1,1,0)]:
        raw=np.empty((256,256),'f4')
        for y in range(2):
            for x in range(2):raw[y::2,x::2]=rgb[y::2,x::2,pattern[2*y+x]]
        original=raw.copy()
        out=demosaic(raw,neutral,pattern)
        np.testing.assert_array_equal(raw,original)
        np.testing.assert_allclose(out[48:-48,48:-48],rgb[48:-48,48:-48],atol=.002,rtol=0)
    print('PASS AMaZE independently sampled color gradients in all four Bayer layouts')
