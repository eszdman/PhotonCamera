#
# Created by eszdman on 22.11.2026.
#

"""Export one typed descriptor/parameter interface per family of compiled SPIR-V variants."""
import re
import subprocess
import sys
from pathlib import Path


STORAGE_FORMATS = {'Rgba16f': 'eR16G16B16A16Sfloat', 'Rgba32f': 'eR32G32B32A32Sfloat', 'R32f': 'eR32Sfloat'}


def reflect(disassembler, path):
    asm = subprocess.check_output([disassembler, str(path)], text=True)
    types = {key: args.split() for key, args in re.findall(r'^\s*(%\w+) = OpType(.*)$', asm, re.M)}
    names = dict(re.findall(r'OpName (%\w+) "(\w+)"', asm))
    slots = dict(re.findall(r'OpDecorate (%\w+) Binding (\d+)', asm))
    if re.search(r'OpDecorate %\w+ DescriptorSet [1-9]', asm):
        raise ValueError(f'{path}: unsupported descriptor set')
    scalars = {('Int', '32', '1'): 'std::int32_t', ('Int', '32', '0'): 'std::uint32_t',
               ('Float', '32'): 'float'}

    def scalar(key):
        return scalars[tuple(types[key])]

    def value_type(key):
        kind, *args = types[key]
        if kind == 'Vector':
            return f'std::array<{scalar(args[0])}, {args[1]}>', 4 * int(args[1])
        if kind == 'Matrix' and types[args[0]][-1] == args[1] == '3':
            return 'std::array<std::array<float, 4>, 3>', 48
        return scalar(key), 4

    ports, fields, uniform = [], [], None
    non_writable = set(re.findall(r'OpDecorate (%\w+) NonWritable\b', asm))
    for var, ptr, storage in re.findall(r'(%\w+) = OpVariable (%\w+) (UniformConstant|Uniform|StorageBuffer|PushConstant)\b', asm):
        block = types[ptr][-1]
        if storage == 'UniformConstant':
            image = types[block]
            if image[0] == 'SampledImage':
                sampled = types[image[1]]
                if (len(sampled) != 8 or sampled[0] != 'Image' or sampled[2:] != ['2D', '0', '0', '0', '1', 'Unknown'] or
                        types[sampled[1]] != ['Float', '32']):
                    raise ValueError(f'{path}: unsupported sampler {var}')
                # sampler2D has no fixed view format. Only pipeline warm-up needs a dummy float image.
                ports.append((int(slots[var]), names[var], 'eR16G16B16A16Sfloat', False, 'eCombinedImageSampler'))
                continue
            if (len(image) != 8 or image[0] != 'Image' or image[2:7] != ['2D', '0', '0', '0', '2'] or
                    image[7] not in STORAGE_FORMATS or types[image[1]] != ['Float', '32']):
                raise ValueError(f'{path}: unsupported image descriptor {var}')
            ports.append((int(slots[var]), names[var], STORAGE_FORMATS[image[7]], var not in non_writable, 'eStorageImage'))
            continue
        if storage == 'StorageBuffer' or (storage == 'Uniform' and f'OpDecorate {block} BufferBlock' in asm):
            words = set()
            for member in types[block][1:]:
                while types[member][0] in ('RuntimeArray', 'Vector'):
                    member = types[member][1]
                words.add(scalar(member))
            if len(words) != 1:
                raise ValueError(f'{path}: heterogeneous buffer {block}')
            ports.append((int(slots[var]), names[block], words.pop(), var not in non_writable, None))
            continue
        if storage == 'Uniform':
            uniform = int(slots[var])
        for i, member in enumerate(types[block][1:]):
            name = re.search(rf'OpMemberName {block} {i} "(\w+)"', asm)[1]
            offset = int(re.search(rf'OpMemberDecorate {block} {i} Offset (\d+)', asm)[1])
            typ, size = value_type(member)
            if types[member][0] == 'Matrix' and (f'{block} {i} MatrixStride 16' not in asm or
                                                  f'{block} {i} ColMajor' not in asm):
                raise ValueError(f'{path}: unsupported matrix layout')
            fields.append((name, typ, size, offset))
    ports.sort()
    if [p[0] for p in ports] != list(range(len(ports))) or uniform not in (None, len(ports)) or not fields:
        raise ValueError(f'{path}: unsupported parameter/descriptor layout')
    return ports, fields, uniform is not None


def main():
    dis, catalog, dest = sys.argv[1:]
    catalog = Path(catalog)
    families, variants = {}, []
    for name, family, row in re.findall(r'ESD_VARIANT\("(\w+)", (\w+), (true|false)\)', catalog.read_text()):
        layout = reflect(dis, catalog.parent / (name + '.spv'))
        if family in ('warp', 'combine') and not all(port[4] for port in layout[0]):
            raise ValueError(f'{name}: warp/combine must use images only')
        # Match checkMergeLimits even for variants not exercised on the build host.
        if sum(port[4] == 'eStorageImage' for port in layout[0]) > 4:
            raise ValueError(f'{name}: exceeds four storage images per merge pass')
        if families.setdefault(family, layout) != layout:
            raise ValueError(f'{name}: interface differs from other {family} variants')
        if row == "false":  # The runtime picks the matching workgroup for the physical device.
            variants.append((name, family))
    if not families:
        raise ValueError('No ESD4D variants found in the shader catalog')
    lines = ['#pragma once', '#include "esd4d/Shader.hpp"', 'namespace photon::esd4d::shaders {']
    for family, (ports, fields, uniform) in families.items():
        lines.extend([f'struct {family} {{', f'    static constexpr unsigned count = {len(ports)};',
                      f'    static constexpr bool uniform = {str(uniform).lower()};',
                      '    struct ' + ('alignas(16) ' if uniform else '') + 'Parameters {'])
        cursor = 0
        for name, typ, size, offset in fields:
            if offset > cursor:
                lines.append(f'        std::array<std::byte, {offset-cursor}> paddingBefore_{name}{{}};')
            lines.append(f'        {typ} {name}{{}};')
            cursor = offset + size
        lines.append('    };')
        for name, typ, size, offset in fields:
            lines.extend([f'    static_assert(offsetof(Parameters, {name}) == {offset});',
                          f'    static constexpr auto {name} = &Parameters::{name};'])
        lines.append('    static std::vector<kp::Algorithm::ImageBinding> imageBindings() { return {')
        for slot, _, fmt, _, image in ports:
            if image:
                lines.append(f'        {{{slot}, vk::Format::{fmt}, vk::DescriptorType::{image}}},')
        lines.append('    }; }')
        for slot, name, typ, writable, image in ports:
            access = str(writable).lower()
            port = f'StorageImagePort<{family}, {slot}, {access}>' if image else f'TensorPort<{family}, {slot}, {typ}, {access}>'
            lines.append(f'    static constexpr gpu::{port} {name}{{}};')
        lines.append('};')
    lines.append('} // namespace photon::esd4d::shaders\nnamespace photon::esd4d::assets {')
    for name, family in variants:
        lines.append(f'inline constexpr gpu::ShaderAsset<shaders::{family}> {name}{{"{name}"}};')
    lines.append('}\n')
    Path(dest).write_text('\n'.join(lines))


if __name__ == '__main__':
    main()
