"""Compare capture masks and packed Richardson-Lucy output on a seeded texture.

Run with Python, numpy, scipy, moderngl (EGL) and matplotlib. Pass --plot PATH
for the side-by-side PNG. No captured images or Android device required.
"""
import argparse
from pathlib import Path

import moderngl
import numpy as np
from scipy.ndimage import convolve, gaussian_filter, maximum_filter

POST = Path(__file__).resolve().parents[2] / 'main/cpp/shaders/post'
RATIO = 0.5
SIGMA = 0.75
NOISE = (0.000128, 0.000004)  # std = 0.006 at 0.25 linear luminance
Y, X = np.mgrid[-2:3, -2:3]
FOOTPRINT = X**2 + Y**2 <= 5


def scene():
    rng = np.random.default_rng(7913)
    y, x = np.mgrid[:96, :320]
    # Flat field, then progressively stronger curved fibres and fine grain.
    warp = 6 * np.sin(x / 24) + 2 * np.sin(x / 11 + y / 20)
    grain = gaussian_filter(rng.normal(size=x.shape), 0.75)
    texture = (np.sin((y + warp) * 1.32) + 0.45 * np.cos((x - warp) * 1.05)
               + 0.55 * grain / grain.std())
    clean = 0.25 + np.maximum((x - 64) / 256, 0) ** 1.5 * 0.055 * texture
    blurred = gaussian_filter(clean, SIGMA, radius=2)
    return blurred + rng.normal(size=x.shape) * np.sqrt(NOISE[0] * blurred + NOISE[1])


def render(image):
    """Run the production compute shaders in one band; save final strength in alpha."""
    ctx = moderngl.create_standalone_context(require=430, backend='egl')
    h, w = image.shape
    size = (w, h)
    grid = ((w + 3) // 4, h)
    rgb = ctx.texture(size, 4, np.repeat(image[..., None], 4, axis=2).astype('f2').tobytes(), dtype='f2')

    def program(name, update=0, packed=1):
        solver = name == 'rl_packed'
        src = (POST / ('' if solver else 'capturedeconv') / (name + '.glsl')).read_text()
        include = 'utils/import_capturedeconv_gaussian.glsl'
        src = src.replace(f'#include <{include}>', (POST / include).read_text())
        src = src.replace('#define PACKED 0', f'#define PACKED {packed}')
        src = src.replace('#define UPDATE 0', f'#define UPDATE {update}')
        if name == 'finish':
            src = src.replace('original.a)', 'strength)')
        dx, dy = (4, 32) if solver else (8, 8)
        shader = ctx.compute_shader(f'#version 430\nlayout(local_size_x={dx}, local_size_y={dy}) in;\n' + src)
        extent = grid if packed else size
        target = ctx.texture(size if name == 'finish' else extent, 4, dtype='f2')

        def dispatch(**params):
            shader['validSize'].value = size
            for unit, (key, value) in enumerate(params.items()):
                if isinstance(value, moderngl.Texture):
                    value.use(unit)
                    value = unit
                shader[key].value = value
            target.bind_to_image(0, read=False, write=True)
            shader.run((extent[0] + dx - 1) // dx, (h + dy - 1) // dy)
            ctx.memory_barrier()
            return target
        return dispatch

    g1, g2 = np.exp(-np.array([1., 4.]) / (2 * SIGMA ** 2))
    norm = 1 + 2 * (g1 + g2)
    kernel = dict(CENTER_WEIGHT=1 / norm, PAIR_WEIGHT=(g1 + g2) / norm,
                  PAIR_OFFSET=(g1 + 2 * g2) / (g1 + g2), CORNER_WEIGHT=(g2 / norm) ** 2)
    original = estimate = program('initialize')(InputBuffer=rgb, originY=0)
    divide, multiply = program('rl_packed'), program('rl_packed', update=1)
    for _ in range(10):
        ratio = divide(SourceBuffer=estimate, ReferenceBuffer=original, **kernel)
        estimate = multiply(SourceBuffer=ratio, ReferenceBuffer=estimate, **kernel)

    def read(tex):
        return np.frombuffer(tex.read(), 'f2').astype(float).reshape(h, -1, 4)

    mask = program('mask')
    scalar = program('mask', packed=0)
    args = dict(InputBuffer=rgb, originY=0, clipLevel=1., noiseModel=NOISE)
    previous = 1.
    for r in (0., 0.25, RATIO, 0.9, 1.):
        local = read(mask(contrastRatio=r, **args)).reshape(h, -1)[:, :w]
        np.testing.assert_allclose(local, read(scalar(contrastRatio=r, **args))[..., 0], atol=0.001)
        assert np.all((local >= 0) & (local <= previous))
        previous = local
    assert not local.any()

    # Independent two-moment reference for the shader's centered variance.
    kernel = FOOTPRINT / FOOTPRINT.sum()
    mean = convolve(image, kernel, mode='nearest')
    variance = (convolve(image**2, kernel, mode='nearest') - mean**2) * 21 / 20
    noise = (NOISE[0] * mean + NOISE[1]) * (1 + np.sqrt(2 / 20))
    expected = curves(np.maximum(variance - noise, 0) / (variance + noise))[1]
    peak = maximum_filter(image, footprint=FOOTPRINT, mode='nearest')
    expected[peak >= 0.95] = 0
    current = mask(contrastRatio=RATIO, **args)
    np.testing.assert_allclose(read(current).reshape(h, -1)[:, :w], expected, atol=0.001)
    clipped = mask(contrastRatio=RATIO, **dict(args, clipLevel=0.30))
    protected = peak >= 0.95 * 0.30
    assert protected.any() and not read(clipped).reshape(h, -1)[:, :w][protected].any()

    # Reconstruct both former four-gradient masks; use the same GPU smoothing,
    # estimate and final blend for all three variants.
    energy, noise = 0., 8 * NOISE[1]
    for axis in (0, 1):
        for step in (1, 2):
            indices = np.arange(image.shape[axis])
            a = image.take(indices + step, axis=axis, mode='clip')
            b = image.take(indices - step, axis=axis, mode='clip')
            energy += (a - b) ** 2
            noise += NOISE[0] * (a + b)
    confidence = np.maximum(energy - noise, 0) / (energy + noise)
    smooth, finish = program('smoothmask'), program('finish')
    outputs = []
    for baseline in (*curves(confidence), None):
        if baseline is None:
            local = mask(contrastRatio=RATIO, **args)
        else:
            baseline[peak >= 0.95] = 0
            packed = np.pad(baseline, ((0, 0), (0, grid[0] * 4 - w)), mode='edge')
            local = ctx.texture(grid, 4, packed.astype('f2').tobytes(), dtype='f2')
        output = finish(InputBuffer=rgb, EstimateBuffer=estimate, MaskBuffer=smooth(MaskBuffer=local),
                        LocalMaskBuffer=local, amount=1., useMask=1, clipLevel=1., originY=0,
                        outputY=0, maskOriginY=0, outputRows=h)
        outputs.append(read(output)[..., [0, 3]])
    ctx.release()
    return outputs


def curves(c):
    t = np.clip((c - RATIO) / (0.5 * (1 - RATIO)), 0, 1)
    midpoint = RATIO + 0.25 * (1 - RATIO)
    a, b = c * (1 - midpoint), (1 - c) * midpoint
    return t * t * (3 - 2 * t), a * a / (a * a + b * b)


def plot(path, old, soft, new):
    import matplotlib
    matplotlib.use('Agg')
    import matplotlib.pyplot as plt
    from matplotlib.colors import LinearSegmentedColormap

    ink, muted = '#172538', '#4a5f73'
    fig = plt.figure(figsize=(15, 9.6), facecolor='#f7f9fb')
    fig.text(.035, .94, 'Capture deconvolution   /   Noise in the blend mask', size=23, weight='bold', color=ink)
    fig.text(.035, .895, 'Same noise and texture   •   Gaussian blur σ = 0.75 px   •   10 Richardson–Lucy iterations   •   Contrast ratio = 0.50',
             size=13, color=muted)
    masks = LinearSegmentedColormap.from_list('mask', ['#111b30', '#117b89', '#47c8ab', '#fff4ba'])

    def panel(x, y, width, data, mask=False):
        ax = fig.add_axes([x, y, width, .192])
        ax.imshow(data, interpolation='nearest', cmap=masks if mask else 'gray',
                  vmin=0 if mask else .18, vmax=1 if mask else .32)
        ax.set_axis_off()

    for y, label, result in [(.638, 'Original', old), (.37, 'First soft curve', soft), (.102, 'Revised soft curve', new)]:
        output, weight = result[..., 0], result[..., 1]
        for x, title in ((.035, label + '   /   Output'), (.465, 'Final blend mask'), (.893, 'Flat ×16')):
            fig.text(x, y + .205, title, size=14, weight='bold', color=ink)
        panel(.035, y, .41, output)
        panel(.465, y, .41, weight, True)
        # Same noise-only region as the numerical test, amplified for visibility.
        panel(.893, y, .072, weight[8:-8, 8:56] * 16, True)
    fig.text(.035, .048, 'Noise only  →  faint texture  →  strong texture', fontsize=12, color=muted)
    fig.text(.465, .048, 'No sharpening', fontsize=12, color=muted)
    fig.text(.965, .048, 'Full sharpening', ha='right', fontsize=12, color=muted)
    scale = fig.add_axes([.585, .047, .25, .014])
    scale.imshow(np.linspace(0, 1, 256)[None, :], cmap=masks, aspect='auto')
    scale.set_axis_off()
    fig.savefig(path, dpi=110)
    plt.close(fig)


def run():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--plot', type=Path)
    args = parser.parse_args()
    image = scene().astype('f2').astype(float)
    old, soft, new = render(image)
    flat = np.s_[8:-8, 8:56]
    weak = np.s_[8:-8, 116:176]
    print(f'Flat field input std: {image[flat].std():.6f}')
    for label, result in [('Old', old), ('Soft', soft), ('Spatial', new)]:
        output, weight = result[..., 0], result[..., 1]
        print(f'{label}: flat std {output[flat].std():.6f}, flat mean blend {weight[flat].mean():.3%}, '
              f'flat p99 {np.percentile(weight[flat], 99):.3%}, weak mean blend {weight[weak].mean():.3%}, strong mean blend {weight[:, 256:].mean():.3%}')
    assert new[weak][..., 1].mean() > old[weak][..., 1].mean()
    assert new[flat][..., 1].mean() < 0.05 * soft[flat][..., 1].mean()
    assert np.percentile(new[flat][..., 1], 99) < 0.005
    assert new[flat][..., 0].std() < 1.005 * image[flat].std()
    if args.plot:
        plot(args.plot, old, soft, new)


if __name__ == '__main__':
    run()
