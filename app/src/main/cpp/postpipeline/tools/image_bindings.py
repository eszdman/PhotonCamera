"""Generate Vulkan image declarations and their matching host descriptor metadata."""

FORMATS = {
    'r16f': ('r16f', 'eR16Sfloat'),
    'packed4': ('rgba16f', 'eR16G16B16A16Sfloat'),
    'packed2': ('rgba16f', 'eR16G16B16A16Sfloat'),
    'rgba16f': ('rgba16f', 'eR16G16B16A16Sfloat'),
    'r32f': ('r32f', 'eR32Sfloat'),
    'rgba32f': ('rgba32f', 'eR32G32B32A32Sfloat'),
    'r32ui': ('r32ui', 'eR32Uint'),
    # Preserve the exact packUnorm4x8 representation for byte-oriented readback.
    'rgba8': ('r32ui', 'eR32Uint'),
    # Packed RGBA1010102 words in an R32_UINT image, same as rgba8 above.
    'rgba10': ('r32ui', 'eR32Uint'),
}


def packed_fetch(name):
    """Fetch one logical scalar after the caller applies its border policy."""
    return f'vec4(texelFetch({name}, ivec2(p.x >> 2, p.y), 0)[p.x & 3], 0, 0, 1)'


def image_resource(slot, fmt, writable, name):
    if fmt == 'r16f' and writable:
        raise ValueError(f'{name}: R16F is sampled-only; use packed4 for FP16 storage')
    gl_format, vk_format = FORMATS[fmt]
    prefix = 'u' if gl_format == 'r32ui' else ''
    if writable:
        gl = f'layout(binding={slot}, {gl_format}) writeonly uniform {prefix}image2D {name};'
        descriptor = 'eStorageImage'
    else:
        gl = f'layout(binding={slot}) uniform {prefix}sampler2D {name};'
        descriptor = 'eCombinedImageSampler'
    return gl, f'{{{slot}, vk::Format::{vk_format}, vk::DescriptorType::{descriptor}}}'


def binding_list(bindings):
    return (f'    static constexpr std::array<kp::Algorithm::ImageBinding, {len(bindings)}> imageLayout'
            '{{' + ', '.join(bindings) + '}};\n'
            '    static const ImageBindings& imageBindings() {\n'
            '        static const ImageBindings bindings(imageLayout.begin(), imageLayout.end());\n'
            '        return bindings;\n    }')
