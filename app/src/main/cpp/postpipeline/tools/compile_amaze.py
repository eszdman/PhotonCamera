#
# Created by eszdman on 21.11.2026.
#

"""Adapt the shared AMaZE compute bodies to Vulkan images and typed host bindings."""
import argparse
import re
from pathlib import Path

from image_bindings import binding_list, image_resource
from shader_includes import expand, write_if_changed
UNIFORMS = {"u_size": "ivec2", "u_insize": "ivec2", "u_off": "ivec2", "u_outsize": "ivec2",
            "u_outoff": "ivec2", "u_inner": "ivec2", "u_fc": "ivec4", "u_clip": "float"}
SAMPLER = re.compile(r'^uniform sampler2D (\w+);', re.M)
IMAGE = re.compile(r'^layout\(binding\s*=\s*\d+,\s*(r32f|rgba16f)\) writeonly uniform highp image2D (\w+);', re.M)
UNIFORM = re.compile(r'^uniform (\w+) (\w+);', re.M)


def compile_pass(source, root, interface, glsl, header):
    dependencies = {interface.resolve()}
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
                    f'layout(local_size_x = {local_x}, local_size_y = {local_y}) in;', interface.read_text()]
    cpp = ['#pragma once', '#include "postpipeline/PostPass.hpp"', 'namespace photon::post::shaders {',
           f'struct {name} {{', f'    static constexpr char asset[] = "amaze_{name}";',
           f'    static constexpr unsigned localX = {local_x}, localY = {local_y};',
           '    using Parameters = Tile;', '    static constexpr bool parameterBuffer = false;',
           f'    static constexpr unsigned count = {len(resources)};']
    bindings = []
    for i, (key, fmt, output) in enumerate(resources):
        declaration, binding = image_resource(i, fmt, output, key)
        declarations.append(declaration)
        bindings.append(binding)
        if fmt == 'r32f':
            # Bayer-site weights and Nyquist flags occupy only even columns.
            # Map their logical anchor coordinates into a half-width image.
            anchor = 'ivec2(p.x >> 1, p.y)'
            if output:
                declarations.append(
                    f'void write_{key}(ivec2 p, vec4 v) {{ if ((p.x & 1) == 0) imageStore({key}, {anchor}, v); }}')
                body = re.sub(rf'\bimageStore\s*\(\s*{key}\s*,', f'write_{key}(', body)
            else:
                declarations.append(f'vec4 read_{key}(ivec2 p, int level) {{ '
                                    f'return vec4((p.x & 1) == 0 ? texelFetch({key}, {anchor}, level).r : 0.0, 0, 0, 1); }}')
                body = re.sub(rf'\btexelFetch\s*\(\s*{key}\s*,', f'read_{key}(', body)
        cpp.append(f'    static constexpr ImageBinding<{name}, {i}, Format::{fmt}, {str(output).lower()}> {key}{{}};')
    cpp.append(binding_list(bindings))
    cpp += ['};', '} // namespace photon::post::shaders']
    write_if_changed(glsl, '\n'.join([*declarations, body]))
    write_if_changed(header, '\n'.join(cpp) + '\n')
    print(";".join(str(path) for path in sorted(dependencies)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for argument in ['source', 'root', 'interface', 'glsl', 'header']:
        parser.add_argument(argument, type=Path)
    compile_pass(**vars(parser.parse_args()))
