"""Exercise the actual replay DNG loader with fractional and integer black tags."""
from pathlib import Path
import subprocess
import tempfile
import unittest
import numpy as np
import tifffile

ROOT = Path(__file__).resolve().parents[2]

class TinyDngBlackTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.folder = Path(cls.tmp.name)
        cpp = cls.folder / 'reader.cpp'
        cpp.write_text(r'''
#include <cstdint>
#define TINY_DNG_LOADER_IMPLEMENTATION
#define STB_IMAGE_IMPLEMENTATION
#include "tiny_dng_loader.h"
#include <iostream>
#include <iomanip>
int main(int argc, char** argv) {
    if (argc != 2) return 2;
    std::vector<tinydng::DNGImage> images;
    std::vector<tinydng::FieldInfo> fields;
    std::string warn, err;
    if (!tinydng::LoadDNG(argv[1], fields, &images, &warn, &err)) {
        std::cerr << err; return 1;
    }
    if (images.size() != 1) return 3;
    std::cout << std::setprecision(17);
    for (double value : images[0].black_level) std::cout << value << " ";
}
''')
        cls.binary = cls.folder / 'reader'
        subprocess.run(['g++', '-std=c++11', '-O1', '-I', str(ROOT/'app/src/androidTest/cpp/tinydng'), str(cpp), '-o', str(cls.binary)], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def test_black_level_types_counts_and_byte_orders(self):
        pixels = (64 + np.arange(256, dtype=np.uint16)).reshape(16, 16)
        for endian in ('<', '>'):
            for dtype, values, expected in [
                (3, (64,), [64]*4),
                (3, (64, 65, 66, 67), [64, 65, 66, 67]),
                (4, (64,), [64]*4),
                (4, (64, 65, 66, 67), [64, 65, 66, 67]),
                (5, (6393, 100), [63.93]*4),
                (5, (6393, 100, 6393, 100, 6387, 100, 6387, 100), [63.93, 63.93, 63.87, 63.87]),
            ]:
                with self.subTest(endian=endian, dtype=dtype, values=values):
                    count = len(values)//2 if dtype == 5 else len(values)
                    path = self.folder/'fixture.dng'
                    tifffile.imwrite(path, pixels, photometric=32803, metadata=None, byteorder=endian,
                        extratags=[(33421, 3, 2, (2,2), False), (33422, 1, 4, bytes([0,1,1,2]), False),
                                   (50713, 3, 2, (2,2) if count == 4 else (1,1), False),
                                   (50714, dtype, count, values, False), (50717, 4, 1, 1023, False)])
                    actual = list(map(float, subprocess.check_output([str(self.binary), str(path)], text=True).split()))
                    np.testing.assert_allclose(actual, expected, atol=1e-10, rtol=0)

if __name__ == '__main__':
    unittest.main()
