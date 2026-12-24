#
# Created by eszdman on 21.11.2026.
#

"""Compile a PostPipeline fragment asset as a compute pass with typed host bindings."""
import argparse
import re
import subprocess
from pathlib import Path
from image_bindings import packed_fetch, binding_list, image_resource
from shader_includes import expand, write_if_changed

TYPES = {
    "mat3": ("std::array<std::array<float, 4>, 3>", 16), "ivec4": ("std::array<int32_t,4>",16),
    "float": ("float", 4), "int": ("int32_t", 4), "bool": ("int32_t", 4),
    "vec2": ("std::array<float, 2>", 8), "ivec2": ("Size", 8),
    "vec3": ("std::array<float, 3>", 16), "vec4": ("std::array<float, 4>", 16),
}


def reachable_functions(body):
    """Discard unused GLSL helpers before deriving the color shader interface."""
    functions = []
    pattern = re.compile(r'^\s*(?:\w+\s+)+(\w+)\s*\([^;{}]*?\)\s*\{', re.M)
    pos = 0
    while match := pattern.search(body, pos):
        depth = 1
        end = match.end()
        while depth:
            depth += (body[end] == '{') - (body[end] == '}')
            end += 1
        functions.append((match[1], match.start(), end))
        pos = end
    live = {'main'}
    while True:
        calls = {other for name, start, end in functions if name in live
                 for other in re.findall(r'\b(\w+)\s*\(', body[start:end])}
        if calls <= live:
            break
        live |= calls
    for name, start, end in reversed(functions):
        if name not in live:
            body = body[:start] + '\n' + body[end:]
    return body


def generate(args):
    dependencies = set()
    body = expand(args.source, args.root, dependencies)
    for setting in args.define:
        key, value = setting.split("=", 1)
        body, matches = re.subn(rf'^\s*#define {key}\b[^\n]*', f'\n#define {key} {value}', body, flags=re.M)
        if matches != 1:
            raise ValueError(f"{args.source}: expected one definition of {key}")
    result = subprocess.run([args.compiler, '-E', '-fshader-stage=' + ('comp' if args.compute else 'frag'), '-'], check=True,
                            input='#version 450\n' + body, stdout=subprocess.PIPE, text=True)
    body = re.sub(r'^\s*#(?:version|line|extension)[^\n]*', '', result.stdout, flags=re.M)
    if args.large:
        body = reachable_functions(body)
    uniform = re.compile(r'\buniform\s+(\w+)\s+(\w+)\s*;')
    image = re.compile(r'layout\s*\(\s*rgba16f\s*,\s*binding\s*=\s*\d+\s*\)\s*writeonly\s+uniform\s+image2D\s+(\w+)\s*;')
    images = image.findall(body)
    body = image.sub('', body)
    fields = uniform.findall(body)
    body = uniform.sub('', body)
    block = re.compile(r'layout\s*\(\s*std430\s*,\s*binding\s*=\s*\d+\s*\)\s*buffer\s+(\w+)\s*\{([^}]+)\}\s*;')
    blocks = dict(block.findall(body))
    body = block.sub('', body)
    output = None
    if not args.compute:
        out = re.search(r'\bout\s+(float|vec[234])\s+(\w+)\s*;', body)
        if not out:
            raise ValueError(f"{args.source}: missing fragment output")
        kind, output = out.groups()
        body = body[:out.start()] + f'{kind} {output};' + body[out.end():]
    used = [(kind, name) for kind, name in fields if re.search(rf'\b{name}\b', body)]
    inputs = [name for kind, name in used if kind == 'sampler2D']
    params = [(kind, name) for kind, name in used if kind != 'sampler2D']
    resources = [*inputs, *blocks, *images] if args.compute else [*inputs, output]
    if not set(args.gather_sampler) <= set(inputs):
        raise ValueError(f"{args.source}: gather sampler must name an active sampler2D input")
    if not set(args.linear_sampler) <= set(inputs) - set(args.gather_sampler):
        raise ValueError(f"{args.source}: linear filtering requires an active image sampler")
    # Linear R32F is optional in Vulkan. The bound sampler decides which path to use.
    filtered_float = [key for key in args.linear_sampler if key in args.r32f]
    params.extend(('int', f'{key}Linear') for key in filtered_float)
    n = len(resources)
    shader = args.name
    cpp = ['#pragma once', '#include "postpipeline/PostPass.hpp"', 'namespace photon::post::shaders {',
           f'struct {shader} {{', f'    static constexpr char asset[] = "{shader}";',
           f'    static constexpr unsigned count = {n};', '    struct Parameters {',
           f'        alignas(8) std::array<Size, {n}> sizes{{}};']
    variants = [item.split('=',1) for item in args.define]
    switches = [f'        static constexpr int {key} = {value};' for key, value in variants if re.fullmatch(r'-?\d+',value)]
    if switches:
        cpp[5:5] = ['    struct Variant {', *switches, '    };']
    x, y = args.compute or (8, 8)
    cpp.insert(5, f'    static constexpr unsigned localX = {x}, localY = {y};')
    cpp.insert(5, f'    static constexpr bool parameterBuffer = {str(args.large).lower()};')
    layout = f'layout(std430,binding={n}) readonly buffer' if args.large else 'layout(push_constant) uniform'
    gl = ['#version 450', f'layout(local_size_x={x}, local_size_y={y}) in;',
          f'{layout} Parameters {{ ivec2 sizes[{n}];']
    for typ, key in params:
        cpp_type, align = TYPES[typ]
        cpp.append(f'        alignas({align}) {cpp_type} {key}{{}};')
        gl.append(f'    {typ} {key};')
    cpp.append('    };')
    for _, key in params:
        cpp.append(f'    static constexpr auto {key} = &Parameters::{key};')
    if not args.large:
        cpp.append('    static_assert(sizeof(Parameters) <= 128);')
    gl += ['};','const int yOffset = 0;']
    bindings = []
    if args.unorm10 or args.unorm10_output:
        gl.append('''
vec4 unpackRGBA1010102(uint v) {
    return vec4(float(v & 1023u), float((v >> 10) & 1023u),
                float((v >> 20) & 1023u), float((v >> 30) & 3u))
            / vec4(1023.0, 1023.0, 1023.0, 3.0);
}
uint packRGBA1010102(vec4 v) {
    uvec4 q = uvec4(round(clamp(v, 0.0, 1.0) * vec4(1023.0, 1023.0, 1023.0, 3.0)));
    return q.r | (q.g << 10) | (q.b << 20) | (q.a << 30);
}
''')
    fetch = []
    linear = []
    word_images = dict(item.split(':') for item in args.word_image)
    if not word_images.keys() <= blocks.keys() or any(mode not in ('read', 'write') for mode in word_images.values()):
        raise ValueError(f'{args.source}: --word-image requires an active storage block and :read or :write')
    for i, key in enumerate(resources):
        if key in blocks:
            writable = word_images.get(key) != 'read'
            fmt = 'r32ui' if key in word_images else 'words'
            if fmt == 'r32ui':
                if not re.fullmatch(r'\s*uint\s+\w+\s*\[\s*\]\s*;\s*', blocks[key]):
                    raise ValueError(f'{args.source}: {key} must contain one uint array')
                declaration, binding = image_resource(i, fmt, writable, f'postWords{i}')
                gl.append(declaration)
                bindings.append(binding)
                if writable:
                    gl.append(f'void postWordStore_{key}(ivec2 p, uint v) {{ imageStore(postWords{i}, p, uvec4(v,0u,0u,0u)); }}')
                else:
                    gl.append(f'uint postWordLoad_{key}(ivec2 p) {{ return texelFetch(postWords{i}, p, 0).r; }}')
            else:
                gl.append(f'layout(std430,binding={i}) buffer {key} {{ {blocks[key]} }};')
            cpp.append(f'    static constexpr ImageBinding<{shader}, {i}, Format::{fmt}, {str(writable).lower()}> {key}{{}};')
            continue
        if key in args.gather_sampler:
            cpp.append(f'    static constexpr GatherSamplerBinding<{shader}, {i}> {key}{{}};')
            declaration, binding = image_resource(i, 'r32f', False, key)
            gl.append(declaration)
            bindings.append(binding)
            continue
        unorm = (args.unorm_output and key == output) or key in args.unorm
        unorm10 = key in args.unorm10 or (args.unorm10_output and key == output)
        fmt = ('rgba32f' if key in args.float_image else 'rgba10' if unorm10 else 'rgba8' if unorm else 'r32f' if key in args.r32f else
               'packed4' if key in args.packed4 else 'packed2' if key in args.packed2 else
               'r16f' if key in args.scalar else 'rgba16f')
        writable = key == output or key in images
        cpp.append(f'    static constexpr ImageBinding<{shader}, {i}, Format::{fmt}, {str(writable).lower()}> {key}{{}};')
        name = f'postImage{i}'
        declaration, binding = image_resource(i, fmt, writable, name)
        gl.append(declaration)
        bindings.append(binding)
        if key in args.linear_sampler:
            if fmt == 'r32f':
                linear.append(f'if (id == {i}) {{ if ({key}Linear != 0) return textureLod({name}, uv, 0.0); '
                              f'return postSample({name}, uv); }}')
            elif fmt in ('r16f', 'rgba16f'):
                linear.append(f'if (id == {i}) return textureLod({name}, uv, 0.0);')
            else:
                raise ValueError(f"{key}: unsupported format for linear filtering")
        if writable:
            value = ('uvec4(packUnorm4x8(v), 0u, 0u, 0u)' if fmt == 'rgba8' else
                     'uvec4(packRGBA1010102(v), 0u, 0u, 0u)' if fmt == 'rgba10' else 'v')
            writer = f'store_{key}' if key in images else 'postWriteOutput'
            gl.append(f'void {writer}(ivec2 p, vec4 v) {{ imageStore({name}, p, {value}); }}')
            if key != output:
                gl.append(f'const int {key} = {i};')
        else:
            gl.append(f'const int {key} = {i};')
            value = f'texelFetch({name}, p, 0)'
            if fmt == 'packed4':
                value = packed_fetch(name)
                # Aligned vector loads can bypass the single-sample accessor.
                gl.append(f'vec4 block_{key}(ivec2 q) {{ return texelFetch({name}, q, 0); }}')
            elif fmt == 'packed2':
                # postFetch clamps p in logical coordinates before selecting the RG/BA pair.
                gl.append(f'vec4 pair_{key}(ivec2 p) {{ vec4 v = texelFetch({name}, ivec2(p.x >> 1, p.y), 0); '
                          'return vec4((p.x & 1) == 0 ? v.rg : v.ba, 0, 1); }')
                value = f'pair_{key}(p)'
            elif fmt == 'rgba8':
                value = f'unpackUnorm4x8({value}.r)'
            elif fmt == 'rgba10':
                value = f'unpackRGBA1010102({value}.r)'
            fetch.append(f'case {i}: return {value};')
    cpp.append(binding_list(bindings))
    zero_border = [f'if (id == {resources.index(name)} && (any(lessThan(p,ivec2(0))) || any(greaterThanEqual(p,s)))) return vec4(0);'
                   for name in args.zero_border]
    if args.gather_sampler or filtered_float:
        sampling = (args.root / 'gather_linear.glsl').resolve()
        dependencies.add(sampling)
        gl.append(sampling.read_text())
    # Direct fetches may request a zero border. Filtered taps always clamp to the edge.
    gl += ['ivec2 postSize(int id, int lod) { return sizes[id]; }',
           'vec4 postFetch(int id, ivec2 p, int lod) { ivec2 s = sizes[id];',
           *zero_border, 'p = clamp(p, ivec2(0), s-1);',
           'switch(id) {', *fetch, '} return vec4(0); }',
           'vec4 postSample(int id, vec2 uv) {', *linear,
           'vec2 p = uv * vec2(sizes[id]) - 0.5;',
           'ivec2 a = ivec2(floor(p)), m = sizes[id]-1; vec2 f=fract(p);',
           'return mix(mix(postFetch(id,clamp(a,ivec2(0),m),0),postFetch(id,clamp(a+ivec2(1,0),ivec2(0),m),0),f.x),',
           'mix(postFetch(id,clamp(a+ivec2(0,1),ivec2(0),m),0),postFetch(id,clamp(a+1,ivec2(0),m),0),f.x),f.y); }']
    substitutions = {'sampler2D':'int', 'sampler':'samplerIndex', 'texelFetch':'postFetch',
                     'textureSize':'postSize', 'texture':'postSample', 'main':'runFragment',
                     'gl_FragCoord':'(vec4(vec2(gl_GlobalInvocationID.xy)+0.5,0,1))'}
    for key in images:
        body = re.sub(rf'\bimageStore\s*\(\s*{key}\s*,', f'store_{key}(', body)
    if args.compute:
        substitutions.pop('main')
    body = re.sub(r'\b('+'|'.join(substitutions)+r')\b', lambda m: substitutions[m[0]], body)
    if args.compute:
        gl.append(body)
    else:
        as_rgba = {'float':f'vec4({output},0,0,1)', 'vec2':f'vec4({output},0,1)',
                   'vec3':f'vec4({output},1)', 'vec4':output}[kind]

        gl += [body, f'void main() {{ ivec2 p = ivec2(gl_GlobalInvocationID.xy), s = sizes[{n-1}];',
               'if(any(greaterThanEqual(p,s))) return;', f'runFragment(); postWriteOutput(p, {as_rgba}); }}']
    write_if_changed(args.comp, '\n'.join(gl)+'\n')
    write_if_changed(args.header, '\n'.join(cpp+['};', '} // namespace photon::post::shaders'])+'\n')
    print(";".join(str(path) for path in sorted(dependencies)))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ('source','root','comp','header'):
        parser.add_argument(key, type=Path)
    parser.add_argument('name')
    parser.add_argument('compiler')
    for key in ('define','scalar','packed4','packed2','unorm','gather-sampler','linear-sampler'):
        parser.add_argument('--'+key, action='append', default=[])
    parser.add_argument('--float-image', action='append', default=[])
    parser.add_argument('--r32f', action='append', default=[])
    parser.add_argument('--word-image', action='append', default=[])
    parser.add_argument('--zero-border', action='append', default=[])
    parser.add_argument('--unorm-output', action='store_true')
    parser.add_argument('--unorm10', action='append', default=[])
    parser.add_argument('--unorm10-output', action='store_true')
    parser.add_argument('--large', action='store_true')
    parser.add_argument('--compute', nargs=2, type=int)
    generate(parser.parse_args())
