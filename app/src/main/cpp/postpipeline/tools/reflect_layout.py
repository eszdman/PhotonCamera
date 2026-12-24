#
# Created by eszdman on 21.11.2026.
#

"""Generate host ABI assertions from the final SPIR-V module."""
import re
import subprocess
import sys
from pathlib import Path

STORAGE_FORMATS = {
    'Rgba16f': 'eR16G16B16A16Sfloat',
    'R32f': 'eR32Sfloat', 'Rgba32f': 'eR32G32B32A32Sfloat', 'R32ui': 'eR32Uint',
}


def reflect(module, assembly, header, shader, block):
    if 'OpCapability StorageImageExtendedFormats' in assembly:
        raise ValueError(f'{module}: post shaders must use core storage image formats')
    members = {int(index): name for index, name in re.findall(rf'OpMemberName %{block} (\d+) "(\w+)"', assembly)}
    offsets = {int(i): int(n) for i, n in re.findall(rf'OpMemberDecorate %{block} (\d+) Offset (\d+)', assembly)}
    if not members or members.keys() != offsets.keys():
        raise ValueError(f"{module}: incomplete {block} reflection")
    host = f'photon::post::shaders::{shader}'
    params = 'photon::post::Tile' if block == 'Tile' else f'{host}::Parameters'
    lines = [f'#include "{Path(header).name}"', '#include <cstddef>']
    for index, member in members.items():
        lines.append(f'static_assert(offsetof({params}, {member}) == {offsets[index]}, "{shader}.{member} ABI");')

    bindings = sorted((int(slot), var) for var, slot in re.findall(r'OpDecorate (%\w+) Binding (\d+)', assembly))
    sets = dict(re.findall(r'OpDecorate (%\w+) DescriptorSet (\d+)', assembly))
    if ([slot for slot, _ in bindings] != list(range(len(bindings))) or
            sets != {var: '0' for _, var in bindings}):
        raise ValueError(f"{module}: descriptor set or binding layout differs from the host")
    lines.append(f'static_assert({host}::count + {host}::parameterBuffer == {len(bindings)}, "{shader} descriptors");')

    definitions = {var: op.split() for var, op in re.findall(r'^\s*(%\w+) = (Op[^\n]+)', assembly, re.M)}
    blocks = dict(re.findall(r'OpDecorate (%\w+) (Block|BufferBlock)\b', assembly))
    images = []
    parameter_slot = None
    for slot, var in bindings:
        op, pointer, storage, *_ = definitions[var]
        ptr_op, ptr_storage, pointee = definitions[pointer]
        if op != 'OpVariable' or ptr_op != 'OpTypePointer' or storage != ptr_storage:
            raise ValueError(f'{module}: invalid descriptor at binding {slot}')
        if ((storage == 'StorageBuffer' and blocks.get(pointee) == 'Block') or
                (storage == 'Uniform' and blocks.get(pointee) == 'BufferBlock')):
            if pointee == f'%{block}':
                parameter_slot = slot
            continue
        if storage != 'UniformConstant':
            raise ValueError(f'{module}: unsupported descriptor at binding {slot}')
        kind = definitions[pointee][0]
        sampled = kind == 'OpTypeSampledImage'
        if sampled:
            pointee = definitions[pointee][1]
        image = definitions[pointee]
        if (len(image) != 8 or image[0] != 'OpTypeImage' or image[2:6] != ['2D', '0', '0', '0'] or
                image[6] != ('1' if sampled else '2')):
            raise ValueError(f'{module}: expected a 2D post image at binding {slot}')
        _, scalar, *_, fmt = image
        if sampled:
            integer = definitions[scalar] == ['OpTypeInt', '32', '0']
            if fmt != 'Unknown' or (not integer and definitions[scalar] != ['OpTypeFloat', '32']):
                raise ValueError(f'{module}: unsupported sampled image at binding {slot}')
            images.append((slot, 'eCombinedImageSampler', 'eR32Uint', '==' if integer else '!='))
        else:
            if fmt not in STORAGE_FORMATS:
                raise ValueError(f'{module}: unsupported storage image format {fmt} at binding {slot}')
            images.append((slot, 'eStorageImage', STORAGE_FORMATS[fmt], '=='))

    lines.append(f'static_assert({host}::imageLayout.size() == {len(images)}, "{shader} image descriptors");')
    for index, (slot, kind, fmt, comparison) in enumerate(images):
        image = f'{host}::imageLayout[{index}]'
        lines.append(f'static_assert({image}.slot == {slot} && {image}.type == vk::DescriptorType::{kind} && '
                     f'{image}.format {comparison} vk::Format::{fmt}, "{shader} binding {slot} ABI");')
    if parameter_slot is not None:
        lines.append(f'static_assert({host}::parameterBuffer && {host}::count == {parameter_slot}, "{shader} parameter buffer");')
    else:
        if not any(op == ['OpTypePointer', 'PushConstant', f'%{block}'] for op in definitions.values()):
            raise ValueError(f'{module}: missing {block} push constants')
        lines.append(f'static_assert(!{host}::parameterBuffer, "{shader} push constants");')
    Path(header + '.abi').write_text('\n'.join(lines) + '\n')


if __name__ == '__main__':
    disassembler, module, header, shader, block = sys.argv[1:]
    assembly = subprocess.check_output([disassembler, module], text=True)
    reflect(module, assembly, header, shader, block)
