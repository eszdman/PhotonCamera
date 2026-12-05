"""Noise-profile selection must be explicit and survive TIFF/ExifTool parsing."""
import json
from pathlib import Path
import tempfile
import unittest

import numpy as np
import tifffile

from prepare import prepare


class PrepareTest(unittest.TestCase):
    def burst(self, folder, profiles):
        pixels = np.arange(192, dtype=np.uint16).reshape(12, 16)
        for index in range(2):
            tifffile.imwrite(folder / f'input_F{index:02}.dng', pixels,
                             photometric=32803, metadata=None,
                             extratags=[(51041, 12, len(p), p, False) for p in profiles])

    def test_duplicate_tags_require_selection(self):
        first = [0.0025, 0.000047] * 3
        second = [0.000019, 0.00000005] * 3
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.burst(folder, [first, second])
            with self.assertRaisesRegex(ValueError, '2 NoiseProfile tags'):
                prepare(folder)
            self.assertFalse((folder / 'manifest.json').exists())
            for index, expected in enumerate([first, second]):
                prepare(folder, index)
                manifest = json.loads((folder / 'manifest.json').read_text())
                self.assertEqual(len(manifest['frames']), 2)
                for frame in manifest['frames']:
                    self.assertEqual(list(map(float, frame['exif']['NoiseProfile'].split())), expected)
                    self.assertEqual(frame['noise_profile_selection']['occurrence_zero_based'], index)
                    self.assertEqual(frame['noise_profile_selection']['profiles'], [first, second])
            for invalid in (-1, 2):
                with self.assertRaisesRegex(ValueError, 'does not exist'):
                    prepare(folder, invalid)

    def test_unique_profile_keeps_its_values(self):
        profile = [0.0003, 0.000004] * 3
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.burst(folder, [profile])
            prepare(folder)
            manifest = json.loads((folder / 'manifest.json').read_text())
            for frame in manifest['frames']:
                self.assertEqual(list(map(float, frame['exif']['NoiseProfile'].split())), profile)
                self.assertEqual(frame['noise_profile_selection']['occurrence_zero_based'], 0)

    def test_missing_profile_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            self.burst(folder, [])
            with self.assertRaisesRegex(ValueError, 'missing NoiseProfile'):
                prepare(folder)


if __name__ == '__main__':
    unittest.main()
