"""Keep Vulkan texel views and their generated host descriptor bindings in sync."""

FORMATS = {
    'r16f': ('r16f', 'eR16Sfloat'),
    'packedR16f': ('r16f', 'eR16Sfloat'),
    'rg16f': ('rg16f', 'eR16G16Sfloat'),
    'rgba16f': ('rgba16f', 'eR16G16B16A16Sfloat'),
}


def half_texel(slot, fmt, writable, fallback):
    """Emit an indexed FP16 accessor for the same bytes in either descriptor layout."""
    gl_format, vk_format = FORMATS[fmt]
    if writable:
        descriptor = 'eStorageTexelBuffer'
        native = [f'layout(binding={slot}, {gl_format}) writeonly uniform imageBuffer halfView{slot};',
                  f'void halfWrite{slot}(int i, vec4 v) {{ imageStore(halfView{slot}, i, v); }}']
    else:
        descriptor = 'eUniformTexelBuffer'
        native = [f'layout(binding={slot}) uniform samplerBuffer halfView{slot};',
                  f'vec4 halfRead{slot}(int i) {{ return texelFetch(halfView{slot}, i); }}']
    host = f'{{{slot}, vk::Format::{vk_format}, vk::DescriptorType::{descriptor}}}'
    if writable:
        image = [f'layout(binding={slot}, {gl_format}) writeonly uniform image2D halfImage{slot};',
                 f'void imageWrite{slot}(ivec2 p, vec4 v) {{ imageStore(halfImage{slot}, p, v); }}',
                 f'#define writeHalf{slot}(p, index, value) imageWrite{slot}(p, value)']
        linear = f'#define writeHalf{slot}(p, index, value) halfWrite{slot}(index, value)'
    else:
        image = [f'layout(binding={slot}) uniform sampler2D halfImage{slot};',
                 f'vec4 imageRead{slot}(ivec2 p) {{ return texelFetch(halfImage{slot}, p, 0); }}',
                 f'#define readHalf{slot}(p, index) imageRead{slot}(p)']
        linear = f'#define readHalf{slot}(p, index) halfRead{slot}(index)'
    if fmt == 'r16f':
        # The buffer control keeps its original scalar float storage and half-rounded stores.
        descriptor = 'eStorageImage' if writable else 'eCombinedImageSampler'
        host = f'{{{slot}, vk::Format::{vk_format}, vk::DescriptorType::{descriptor}}}'
        return ['#ifdef PHOTON_HALF_IMAGES', *image, '#else', linear, *fallback, '#endif'], host
    return ['#ifdef PHOTON_HALF_IMAGES', *image, '#else', linear, '#ifdef PHOTON_NATIVE_HALF',
            *native, '#else', *fallback, '#endif', '#endif'], host


def binding_list(bindings):
    return ('    static const HalfTexels& halfTexels() {\n'
            '        static const HalfTexels bindings{' + ', '.join(bindings) + '};\n'
            '        return bindings;\n    }')
