"""Re-render archived pixel-fallback on/off outputs; fallback is no longer in the app."""
import hashlib
import json
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw

from export_dng import write_dng
from render_burst import Comparison, orient

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'outputs/lanczos-pixel-fallback'
FOLDER = ROOT / 'data/IMG_20261113_130552'


def main():
    names = [('dark-lanczos-fallback-on', True), ('dark-lanczos-fallback-off', False)]
    for name, _ in names:
        if not (OUT / (name + '.u16')).exists():
            raise FileNotFoundError('This renderer requires the archived on/off replays; current app code has no pixel fallback.')
    comparison = Comparison(FOLDER, OUT, ev=1)
    reference = FOLDER / comparison.ref['name']
    rois = {'maze': (1227, 1612, 160, 160), 'text': (279, 484, 160, 160),
            'low-frequency-1': (1020, 3405, 240, 200), 'low-frequency-2': (1362, 3634, 240, 200)}
    rendered = {}
    records = []
    raws = []
    for name, fallback in names:
        raw = np.fromfile(OUT / (name + '.u16'), '<u2').reshape(comparison.shape)
        raws.append(raw)
        description = ('PhotonCamera; dark burst 22 frames; precise Halide pyramid; CFA Lanczos-2 quincunx; '
                       f'pixel fallback {"ON" if fallback else "OFF"}; residual fusion 0; '
                       'hot-pixel correction ON; fixed first-frame noise model; merge strength -0.5')
        write_dng(OUT / (name + '.dng'), raw, reference, description)
        rgb = orient(comparison.camera_rgb(name), int(comparison.exif['Orientation']))
        rendered[name] = rgb
        Image.fromarray(comparison.display(rgb)).save(OUT / (name + '-amaze.jpg'), quality=97, subsampling=0)
        records.append(dict(name=name, pixel_fallback=fallback,
                            sha256=hashlib.sha256((OUT / (name + '.dng')).read_bytes()).hexdigest(),
                            processing_ms=json.loads((OUT / (name + '.json')).read_text())['processing_ms']))
        print('Exported DNG and AMaZE preview:', name, flush=True)
    for title, (x, y, w, h) in rois.items():
        sheet = Image.new('RGB', (w * 6, h * 3 + 32), '#222222')
        draw = ImageDraw.Draw(sheet)
        for i, ((name, fallback), label) in enumerate(zip(names, ['Fallback ON', 'Fallback OFF (pure Lanczos-2)'])):
            crop = Image.fromarray(comparison.display(rendered[name][y:y+h, x:x+w]))
            sheet.paste(crop.resize((w*3, h*3), Image.Resampling.NEAREST), (i*w*3, 32))
            draw.text((i*w*3+8, 9), label, fill='white')
        sheet.save(OUT / (title + '.png'))
    difference = raws[1].astype('f4') - raws[0].astype('f4')
    report = dict(reference=str(reference), frame_count=22, sampling='lanczos2', residual_strength=0,
                  explanation='Residual fusion bypasses pixel fallback, so both controls disable residual fusion.',
                  gyro=False, accurate_halide=True, flow_refinement=False, interpolate_motion=False,
                  merge_strength=-0.5, hot_pixels=True, noise_profile='first-noise-profile.json',
                  display='Production AMaZE, common WB and +1EV, no added sharpening or denoising; crops enlarged 3x nearest.',
                  cfa_output='4096x3072 16-bit CFA DNG; original camera calibration, orientation and white balance retained',
                  crops_upright_xywh=rois, outputs=records,
                  raw_difference=dict(rmse_u16=float(np.sqrt(np.mean(difference*difference))),
                                      changed_fraction=float(np.mean(difference != 0)),
                                      maximum_abs_u16=float(np.max(np.abs(difference)))))
    (OUT / 'comparison.json').write_text(json.dumps(report, indent=2) + '\n')
    print(json.dumps(report['raw_difference'], indent=2))


if __name__ == '__main__':
    main()
