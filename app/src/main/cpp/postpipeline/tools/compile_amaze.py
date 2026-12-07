#
# Created by eszdman on 21.11.2026.
#

"""Adapt the existing AMaZE compute bodies to Vulkan storage buffers.
Emit the C++ binding names and formats from the same declarations as the SPIR-V.
"""
import argparse
import re
from pathlib import Path

from half_texels import binding_list, half_texel
from shader_includes import expand, write_if_changed
UNIFORMS = {"u_size": "ivec2", "u_insize": "ivec2", "u_off": "ivec2", "u_outsize": "ivec2",
            "u_outoff": "ivec2", "u_inner": "ivec2", "u_fc": "ivec4", "u_clip": "float"}
SAMPLER = re.compile(r'^uniform sampler2D (\w+);', re.M)
IMAGE = re.compile(r'^layout\(binding\s*=\s*\d+,\s*(r32f|rgba16f)\) writeonly uniform highp image2D (\w+);', re.M)
UNIFORM = re.compile(r'^uniform (\w+) (\w+);', re.M)


def compile_pass(source, root, interface, glsl, header):
    dependencies = {interface.resolve(), interface.resolve().with_name('half_storage.glsl')}
    body = expand(source, root, dependencies)
    scalar_inputs = set(re.findall(r'^uniform sampler2D (\w+);[^\n]*@post-r32f', body, re.M))
    paired = set(re.findall(r'^// @post-rg16f (\w+)$', body, re.M))
    body = re.sub(r'//[^\n]*|/\*.*?\*/', '', body, flags=re.S)
    inputs = SAMPLER.findall(body)
    outputs = IMAGE.findall(body)
    body = SAMPLER.sub('', body)
    body = IMAGE.sub('', body)
    for kind, name in UNIFORM.findall(body):
        if UNIFORMS.get(name) != kind:
            raise ValueError(f"{source}: unsupported uniform {kind} {name}")
    body = UNIFORM.sub('', body)
    body = re.sub(r'^precision \w+ \w+;', '', body, flags=re.M)
    resources = [(name, 'r32f' if name in scalar_inputs else 'rgba16f', False)
                 for name in inputs if re.search(rf'\b{re.escape(name)}\b', body)]
    resources += [(name, fmt, True) for fmt, name in outputs]

    if paired - {key for key, _, _ in resources}:
        raise ValueError(f'{source}: unknown two-channel AMaZE binding')
    resources = [(key, 'rg16f' if key in paired else fmt, output) for key, fmt, output in resources]

    name = source.stem
    if name == 'gradcd':
        resources = [(key, 'r16f' if key == 'u_cfa' else fmt, out) for key, fmt, out in resources]
    local_x, local_y = 16, 8
    declarations = ['#version 450', '#define PHOTON_AMAZE_VULKAN',
                    f'layout(local_size_x = {local_x}, local_size_y = {local_y}) in;',
                    interface.with_name('half_storage.glsl').read_text(), interface.read_text()]
    cpp = ['#pragma once', '#include "postpipeline/PostPass.hpp"', 'namespace photon::post::shaders {',
           f'struct {name} {{', f'    static constexpr char asset[] = "amaze_{name}";',
           f'    static constexpr unsigned localX = {local_x}, localY = {local_y};',
           '    static constexpr unsigned sampledMask = 0;', '    using Parameters = Tile;', '    static constexpr bool parameterBuffer = false;',
           f'    static constexpr unsigned count = {len(resources)};']
    texels = []
    for i, (key, fmt, output) in enumerate(resources):
        scalar = fmt == 'r32f'
        element = {'r32f': 'float', 'r16f': 'float', 'rg16f': 'uint', 'rgba16f': 'uvec2'}[fmt]
        access = 'writeonly' if output else 'readonly'
        declaration = f'layout(std430, binding={i}) {access} buffer B{i} {{ {element} data[]; }} {key};'
        pitch = 'tile.imageSize.x' if (name == 'gradcd' and key == 'u_cfa') or (name == 'final' and output) else 'tile.windowSize.x'
        index = f'p.y * {pitch} + p.x'
        if scalar:
            # The remaining R32F intermediates are Bayer-site weights and
            # Nyquist flags. Only the even (anchor) column contains a value.
            slot = 'p.y * (tile.windowSize.x >> 1) + (p.x >> 1)'
            declarations.append(declaration)
            if output:
                declarations.append(f'void write_{key}(ivec2 p, vec4 v) {{ if ((p.x & 1) == 0) {key}.data[{slot}] = v.x; }}')
            else:
                declarations.append(f'vec4 read_{key}(ivec2 p) {{ return vec4((p.x & 1) == 0 ? {key}.data[{slot}] : 0.0, 0, 0, 1); }}')
        else:
            if output:
                packed = 'storeHalfPair(v.rg)' if fmt == 'rg16f' else 'uvec2(storeHalfPair(v.rg), storeHalfPair(v.ba))'
                accessor = f'void halfWrite{i}(int idx, vec4 v) {{ {key}.data[idx] = {packed}; }}'
                wrapper = f'void write_{key}(ivec2 p, vec4 v) {{ writeHalf{i}(p, {index}, v); }}'
            else:
                read = (f'return vec4({key}.data[idx], 0, 0, 1);' if fmt == 'r16f' else
                        f'return vec4(loadHalfPair({key}.data[idx]), 0, 1);' if fmt == 'rg16f' else
                        f'uvec2 v = {key}.data[idx]; return vec4(loadHalfPair(v.x), loadHalfPair(v.y));')
                accessor = f'vec4 halfRead{i}(int idx) {{ {read} }}'
                wrapper = f'vec4 read_{key}(ivec2 p) {{ return readHalf{i}(p, {index}); }}'
            interface_lines, binding = half_texel(i, fmt, output, [declaration, accessor])
            declarations.extend(interface_lines)
            declarations.append(wrapper)
            texels.append(binding)
        cpp.append(f'    static constexpr ImageBinding<{name}, {i}, Format::{fmt}, {str(output).lower()}> {key}{{}};')
    cpp.append(binding_list(texels))
    cpp += ['};', '} // namespace photon::post::shaders']
    write_if_changed(glsl, '\n'.join([*declarations, '#define texelFetch(resource, coords, level) read_ ## resource(coords)',
                                '#define imageStore(resource, coords, value) write_ ## resource(coords, value)', body]))
    write_if_changed(header, '\n'.join(cpp) + '\n')
    print(";".join(str(path) for path in sorted(dependencies)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for argument in ['source', 'root', 'interface', 'glsl', 'header']:
        parser.add_argument(argument, type=Path)
    compile_pass(**vars(parser.parse_args()))
