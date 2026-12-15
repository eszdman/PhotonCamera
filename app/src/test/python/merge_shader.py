"""Bind the Vulkan merge kernels to the EGL and Android test fixtures.

Only declarations and resource access differ. Sampling and merge arithmetic
come from the production shaders, never from copies in the test assets.
"""
from pathlib import Path
import sys

SHADERS = Path(__file__).resolve().parents[2] / 'main/cpp/shaders/esd4d'

_COMMON = '''#define LAYOUT //
LAYOUT
precision highp float;
precision highp int;
precision highp sampler2D;
precision highp image2D;
'''

_ALIGN = '''
#define TILE_AL 16
#define tileSize TILE_AL
#define GYRO_WARP 0
#define HALIDE_SAMPLING 0
#define HALIDE_MOTION_FIELD 0
#define CFA_RESIDUAL_FUSION 0
#define FLOW 0
#define CFA_COVERAGE 0
uniform sampler2D alignmentTexture;
layout(rgba16f, binding = 2) uniform readonly image2D baseTexture;
layout(rgba16f, binding = 3) uniform writeonly image2D outTexture;
layout(rgba16f, binding = 4) uniform readonly image2D alterTexture;
uniform ivec2 rawHalf, cfaShift, alignmentSize;
uniform float exposure, cfaResidualStrength, cfaNoiseS, cfaNoiseO;
uniform mat3 gyroHomography;
#define Destination outTexture
vec4 Motion(ivec2 p) { return texelFetch(alignmentTexture,p,0); }
vec4 Source(ivec2 p) { return imageLoad(alterTexture,p); }
vec4 Accumulator(ivec2 p) { return imageLoad(baseTexture,p); }
#define texelFetch(resource,p,lod) resource(p)
'''

_COMBINE = '''
layout(rgba16f, binding = 0) uniform readonly image2D inTexture;
layout(rgba16f, binding = 1) uniform readonly image2D diffTexture;
layout(rgba16f, binding = 2) uniform writeonly image2D outTexture;
layout(r32f, binding = 3) uniform image2D support;
uniform bool supportInitialized;
uniform ivec2 rawHalf, cfaShift;
uniform float weight, exposure, noiseS, noiseO;
uniform sampler2D kernelsMap;
#define kernelSize textureSize(kernelsMap,0)
ivec2 outputSize() { return imageSize(outTexture); }
vec4 sampleKernel(vec2 uv) { return texture(kernelsMap,uv); }
vec4 readBase(ivec2 p) { return imageLoad(inTexture,p); }
vec4 readAligned(ivec2 p) { return imageLoad(diffTexture,p); }
void writeMerged(ivec2 p, vec4 v) { imageStore(outTexture,p,v); }
vec4 supportTexture(ivec2 p) { return imageLoad(support,p); }
void supportTexture(ivec2 p, vec4 v) { imageStore(support,p,v); }
'''


def align_shader(path=None):
    path = path or SHADERS / 'warp.comp'
    code = path.read_text()
    if '#define LAYOUT //' in code:  # Standalone historical or customized test shader.
        return code
    code = code[code.index('#define TILE 2'):]
    for name in ('motion.glsl', 'warp_sampling.glsl', 'gather_cfa.glsl'):
        code = code.replace(f'#include "{name}"', (path.parent / 'include' / name).read_text())
    return _COMMON + _ALIGN + code + '\n#undef texelFetch\n'


def combine_shader(robust=False, path=None):
    path = path or SHADERS / ('combine.comp' if robust else 'combine_scheduled.comp')
    code = path.read_text()
    if '#define LAYOUT //' in code:
        return code
    return _COMMON + _COMBINE + code.split('#include "combine_images.glsl"', 1)[1]


if __name__ == '__main__':
    output = Path(sys.argv[1])
    output.mkdir(parents=True, exist_ok=True)
    (output / 'mergeAlign.glsl').write_text(align_shader())
    (output / 'mergeCombineWeight1.glsl').write_text(combine_shader())
