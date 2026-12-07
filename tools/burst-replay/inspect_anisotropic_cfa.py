"""Compare anisotropic CFA footprints on neutral signals and a real text crop."""
import json
import sys
from pathlib import Path

import moderngl
import numpy as np
from PIL import Image, ImageDraw

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT.parents[1] / 'app/src/test/python'))
from cfa_convolution_test import blur_code
from inspect_merge_robustness import Combine
from render_burst import Comparison, orient
from amaze_preview import demosaic

OUT = ROOT / 'outputs/anisotropic-cfa'
BEFORE = (OUT / 'before/mergeCombineWeight1.glsl').read_text()
SITES = [(0, 0), (0, 1), (1, 0), (1, 1)]


def variants():
    original = blur_code(BEFORE)
    separate = original.replace(
        'float wg = exp(-(c * u * u + 2.0 * b * u * v + a * v * v));',
        'float wg = 0.0;').replace(
        'float wb = exp(-(c * u * u + 2.0 * b * u * v + a * v * v));',
        'float wb = 0.0;')
    assert separate != original
    centered = original.replace('vec2(xy) / vec2(2.0', '(vec2(xy+roiOrigin)+0.5) / vec2(2.0')
    wider = original.replace('exp(-1.0 * q)', 'exp(-0.5 * q)').replace(
        'exp(-(c * u * u + 2.0 * b * u * v + a * v * v))',
        'exp(-0.5*(c * u * u + 2.0 * b * u * v + a * v * v))')
    physical = separate
    start = physical.index('    vec4 kernelParams =')
    end = physical.index('    vec4 base =', start)
    physical = physical[:start]+'''    vec2 uv = (vec2(xy+roiOrigin)+0.25) / vec2(2*textureSize(kernelsMap,0));
    vec2 d = 0.25 / vec2(textureSize(kernelsMap,0));
    vec3 k0=texture(kernelsMap,uv).xyz;
    vec3 k1=texture(kernelsMap,uv+vec2(d.x,0)).xyz;
    vec3 k2=texture(kernelsMap,uv+vec2(0,d.y)).xyz;
    vec3 k3=texture(kernelsMap,uv+d).xyz;
    vec4 s1=max(vec4(k0.x,k1.x,k2.x,k3.x),vec4(EPS));
    vec4 s2=max(vec4(k0.y,k1.y,k2.y,k3.y),vec4(EPS));
    vec4 rho=clamp(vec4(k0.z,k1.z,k2.z,k3.z),vec4(-1.+EPS),vec4(1.-EPS));
    vec4 det=max(1.-rho*rho,vec4(EPS));
    vec4 a=1./(s1*s1*det), b=-rho/(s1*s2*det), c=1./(s2*s2*det);
'''+physical[end:]
    physical=physical.replace('float qi =', 'vec4 qi =').replace('float q =', 'vec4 q =').replace('float w = exp', 'vec4 w = exp')
    start=physical.index('            // Green quincunx convolution:')
    end=physical.index('\n        }\n    }',start)
    physical=physical[:start]+'''            localDiff2 += neighborDiff*w;
            localDiff += rAbs*w;
            localDiffSigned += r*w;
            localEnergy += r*r*w;
#if RESIDUAL_ROBUSTNESS
            Z += w*valid;
            Z2 += w*w*valid;
#else
            Z += w;
            Z2 += w*w;
#endif'''+physical[end:]
    return {'Current quincunx': original, 'Same footprint per phase': separate,
            'Physical site kernels': physical, 'Training width': wider,
            'Map centered': centered}


def pack(raw):
    return np.stack([raw[y::2, x::2] for y, x in SITES], -1).astype('f4')


def unpack(packed):
    h, w, _ = packed.shape
    raw = np.empty((h*2, w*2), 'f4')
    for c, (y, x) in enumerate(SITES):
        raw[y::2, x::2] = packed[..., c]
    return raw


def sheet(path, pictures, scale=3):
    h, w = next(iter(pictures.values())).shape[:2]
    result = Image.new('RGB', (w*scale*len(pictures), h*scale+32), '#222222')
    draw = ImageDraw.Draw(result)
    for i, (label, pic) in enumerate(pictures.items()):
        draw.text((i*w*scale+6, 8), label, fill='white')
        result.paste(Image.fromarray(pic).resize((w*scale, h*scale),
                     Image.Resampling.NEAREST), (i*w*scale, 32))
    result.save(path)


def main():
    ctx = moderngl.create_standalone_context(require=430, backend='egl')
    codes = variants()
    actual_kernel = (.65032959, 1.95996094, -.01879883)
    kernel = np.ones((96, 96, 4), 'f4')
    kernel[..., :3] = actual_kernel
    renderers = {name: Combine(ctx, kernel, code=code) for name, code in codes.items()}
    yy, xx = np.mgrid[:192, :192]
    metrics = []
    # Fit each output phase at its physical sample coordinates. An achromatic
    # sinusoid must have the same complex gain for every CFA color: differing
    # gains create false chroma even though no channel values were swapped.
    for angle in [0, 30, 60, 90]:
        for frequency in [.0625, .125, .1875, .21875]:
            phase = 2*np.pi*frequency*(xx*np.cos(np.deg2rad(angle)) + yy*np.sin(np.deg2rad(angle)))
            source = pack(.3+.15*np.cos(phase))
            for name, renderer in renderers.items():
                output = renderer.run(source, source, (0, 0), .5, 0, .0001)
                gains = []
                for c, (sy, sx) in enumerate(SITES):
                    p = phase[sy::2, sx::2][8:-8, 8:-8].ravel()
                    design = np.stack([np.ones_like(p), np.cos(p), np.sin(p)], -1)
                    fit = np.linalg.lstsq(design, output[8:-8, 8:-8, c].ravel(), rcond=None)[0]
                    gains.append(fit[1:]/.15)
                gains = np.array(gains)
                metrics.append({'variant': name, 'angle': angle, 'frequency_raw': frequency,
                                'phase_gain': gains.tolist(),
                                'gain_spread': float(np.max(np.linalg.norm(gains-gains[0], axis=-1)))})
    # Neutral bars, slanted edge, and fine directional texture, well away from
    # image borders. AMaZE is shared with the real-burst previews.
    raw = .2+.3*(xx > 80+.13*yy)
    raw[112:] = .32+.16*np.sin(2*np.pi*(.21*yy[112:]+.02*xx[112:]))
    src = pack(raw)
    synthetic_raw = {}
    for name, renderer in renderers.items():
        m = unpack(renderer.run(src, src, (0, 0), .5, 0, .0001))
        synthetic_raw[name] = m

    old = ROOT/'outputs/convolution-phase'
    kernels = np.fromfile(old/'conv-min-merge/kernels.f32', '<f4').reshape(768, 1024, 4)
    allraw = np.fromfile(old/'conv-min.u16', '<u2').reshape(3072, 4096).astype('f4')/65535
    # Interior raw crop, with even origins to retain BGGR. After orientation6
    # the user's coordinate (359,564) lies at (183,180) inside this crop.
    x, y, w, h = 384, 2528, 384, 368
    src = pack(allraw[y:y+h, x:x+w])
    comparison = Comparison(ROOT/'data/IMG_20261113_130552', old, 1)
    crop_raw = {}
    for name, code in codes.items():
        renderer = Combine(ctx, kernels, code=code)
        m = unpack(renderer.run(src, src, (x//2, y//2), .5, 0, .0001))
        crop_raw[name] = m
        np.save(OUT/(name.lower().replace(' ', '-')+'-crop.npy'), m)
    # AMaZE runs in the native replay process. Complete all combine dispatches before
    # starting it, since releasing that context does not restore this one.
    ctx.release()
    synthetic = {}
    for name, m in synthetic_raw.items():
        rgb = demosaic(m, np.ones(3))[32:-32, 32:-32]
        synthetic[name] = np.rint(np.clip(rgb, 0, 1)**(1/2.2)*255).astype('u1')
    sheet(OUT/'neutral-pattern.png', synthetic, 3)
    pictures = {}
    for name, m in crop_raw.items():
        rgb = orient(demosaic(m, comparison.neutral, comparison.cfa), 6)
        pictures[name] = comparison.display(rgb[100:260, 103:263])
    sheet(OUT/'text-variants.png', pictures)
    (OUT/'frequency-response.json').write_text(json.dumps(metrics, indent=2)+'\n')
    for name in codes:
        values = [m['gain_spread'] for m in metrics if m['variant']==name]
        print(name, 'mean/max color gain mismatch:', np.mean(values), max(values), flush=True)


if __name__ == '__main__':
    main()
