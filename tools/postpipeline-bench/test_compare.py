import tempfile
import unittest
from pathlib import Path
from compare import samples


class TimingParserTest(unittest.TestCase):
    def parse(self, text):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'logcat.txt'
            path.write_text(text)
            return samples(path)

    def test_excludes_warmup_and_non_post_wall_stages(self):
        rows = self.parse('''I PostTextureBenchmark: sample=-1 elapsedMs=900 sha256=warm
I PostTextureBenchmark: sample=0 elapsedMs=100 size=32x24 sha256=abc
I PostTextureBenchmark: sample=0 wall= metadataAndAssets=50.0 createContext=20.0 validate=1.0 Node=25.0 finalSubmitAndReadback=3.0 rendererTeardown=1.0
I PostTextureBenchmark: sample=0 gpu= input=1.0 Node=7.0 outputReadback=2.0
''')
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]['wallMs'], 30)
        self.assertEqual(rows[0]['gpuMs'], 10)
        self.assertEqual(rows[0]['sha256'], 'abc')

    def test_captures_allocator_costs_for_measured_sample(self):
        rows = self.parse('''I TexturePool: mode=on allocated=8 reused=2 pages=3
I TexturePool: allocationTiming nativeMs=4.25 ordinaryMs=0.0 reservedBytes=8192
I PostTextureBenchmark: sample=0 elapsedMs=30 size=32x24 sha256=abc
I PostTextureBenchmark: sample=0 wall= metadataAndAssets=10.0 createContext=5.0 Node=15.0
I PostTextureBenchmark: sample=0 gpu= Node=10.0
''')
        self.assertEqual(rows[0]['allocationTiming']['nativeMs'], 4.25)
        self.assertEqual(rows[0]['allocationCounters']['reused'], '2')

    def test_rejects_incomplete_or_empty_measurements(self):
        for text in ('', 'I PostTextureBenchmark: sample=0 elapsedMs=100 sha256=abc'):
            with self.assertRaises(ValueError):
                self.parse(text)


if __name__ == '__main__':
    unittest.main()
