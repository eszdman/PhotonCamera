"""Create a checked replay manifest; never includes the already-merged DNG."""
import argparse
import hashlib
import json
import re
import subprocess
from pathlib import Path
import tifffile


def prepare(folder, noise_profile_occurrence=None):
    files = sorted(p for p in folder.iterdir()
                   if p.is_file() and re.search(r'_f[0-9][0-9]\.dng$', p.name, re.I))
    if len(files) < 2:
        raise ValueError('Need at least two _fNN.dng inputs')
    frames = []
    for path in files:
        exif = json.loads(subprocess.check_output(['exiftool', '-json', '-n', str(path)]))[0]
        with tifffile.TiffFile(path) as tf:
            raw = tf.asarray()
            profiles = [list(tag.value) for tag in tf.pages[0].tags.getall(51041, [])]
        if not profiles:
            raise ValueError(f'{path.name}: missing NoiseProfile in IFD0')
        if len(profiles) > 1 and noise_profile_occurrence is None:
            raise ValueError(f'{path.name}: {len(profiles)} NoiseProfile tags; select explicitly '
                             'with --noise-profile-occurrence (0=first, 1=second). '
                             'ExifTool may otherwise silently select a different profile.')
        occurrence = 0 if noise_profile_occurrence is None else noise_profile_occurrence
        if not 0 <= occurrence < len(profiles):
            raise ValueError(f'{path.name}: NoiseProfile occurrence {occurrence} does not exist')
        # Preserve the selected raw TIFF tag, rather than ExifTool's implicit
        # duplicate handling. Record every occurrence for reproducibility.
        exif['NoiseProfile'] = ' '.join(format(value, '.17g') for value in profiles[occurrence])
        description = exif.get('ImageDescription', '')
        timestamp = re.search(r'timestamp=(\d+)', description)
        layer = re.search(r'layerMpy=([\d.]+)', description)
        frames.append(dict(name=path.name, width=raw.shape[1], height=raw.shape[0],
                           sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                           pixel_sha256=hashlib.sha256(raw.astype('<u2').tobytes()).hexdigest(),
                           timestamp=int(timestamp[1]) if timestamp else 0,
                           layer=float(layer[1]) if layer else 1.0, exif=exif,
                           noise_profile_selection=dict(ifd=0, tag=51041,
                               occurrence_zero_based=occurrence, profiles=profiles)))
    manifest = dict(schema=1, reference=files[0].name,
                    order='Saved merge order, not timestamp order', frames=frames)
    (folder/'manifest.json').write_text(json.dumps(manifest, indent=2))
    print(folder/'manifest.json')


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('folder', type=Path)
    parser.add_argument('--noise-profile-occurrence', type=int,
                        help='Explicit zero-based IFD0 NoiseProfile occurrence; required for duplicate tags')
    args = parser.parse_args()
    prepare(args.folder, args.noise_profile_occurrence)
