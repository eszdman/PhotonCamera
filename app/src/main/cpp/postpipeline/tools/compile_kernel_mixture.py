"""Specialize the five denoiser convolutions for the exported vec4 weight layout."""
import argparse
import math
import struct
from pathlib import Path
from shader_includes import write_if_changed

# (name, input groups, output groups, kernel width). The export pads channels to four.
LAYERS = (
    ("spatial0", 9, 4, 3), ("spatial1", 4, 4, 3), ("spatial2", 4, 3, 1),
    ("local0", 3, 3, 1), ("local1", 3, 3, 1),
)


def read_layers(path):
    coefficients = list(struct.iter_unpack("<4f", path.read_bytes()))
    if not all(math.isfinite(x) for row in coefficients for x in row):
        raise ValueError("Non-finite kernel mixture coefficient")
    layers = {}
    offset = 0
    for name, inputs, outputs, width in LAYERS:
        count = width * width * inputs * outputs * 4
        layers[name] = (coefficients[offset:offset+outputs],
                        coefficients[offset+outputs:offset+outputs+count])
        offset += outputs + count
    if len(coefficients) != offset:
        raise ValueError(f"Expected {offset} vec4 coefficients, got {len(coefficients)}")
    return layers


def vector(values):
    # Nine significant decimal digits round-trip a binary32 coefficient.
    return "vec4(" + ",".join(format(x, ".9g") for x in values) + ")"


def matrix_product(weights, index, feature):
    columns = weights[4*index:4*index+4]
    return "mat4(" + ",".join(map(vector, columns)) + ")*" + feature


def spatial_shader(layer, layers, shader_dir):
    name, inputs, outputs, width = next(spec for spec in LAYERS if spec[0] == layer)
    bias, weights = layers[name]
    cols = 3 if inputs == 9 else 2
    yield f"#define INPUT_COLUMNS {cols}"
    yield f'#include "{shader_dir / "spatial.glsl"}"'
    yield "void applySpatial(ivec2 pixel, ivec2 grid) {"
    for out, value in enumerate(bias):
        yield f"    vec4 sum{out} = {vector(value)};"
    for y in range(width):
        for x in range(width):
            yield "    {"
            yield f"        ivec2 q = pixel + ivec2({x-width//2},{y-width//2});"
            yield "        if (all(greaterThanEqual(q,ivec2(0))) && all(lessThan(q,grid))) {"
            for inp in range(inputs):
                yield f"            vec4 f{inp} = texelFetch(Features,q+ivec2({inp%cols},{inp//cols})*grid,0);"
                for out in range(outputs):
                    index = ((y*width+x)*inputs+inp)*outputs+out
                    yield f"            sum{out} += {matrix_product(weights, index, f'f{inp}')};"
            yield "        }"
            yield "    }"
    for out in range(outputs):
        value = f"sum{out}"
        if width == 3:
            value = f"max({value},0.1*{value})"
        yield f"    imageStore(Atlas,pixel+ivec2({out%2},{out//2})*grid,{value});"
    yield "}"


def mixture_shader(layers, shader_dir):
    yield f'#include "{shader_dir / "mixture.glsl"}"'
    yield "void localLogits(vec4 features[3], out vec4 logits[3]) {"
    yield "    vec4 hidden[3];"
    for name, source, target in (("local0", "features", "hidden"), ("local1", "hidden", "logits")):
        bias, weights = layers[name]
        for out, value in enumerate(bias):
            terms = [vector(value)] + [matrix_product(weights, i*3+out, f"{source}[{i}]") for i in range(3)]
            yield f"    {target}[{out}] = " + " + ".join(terms) + ";"
            if name == "local0":
                yield f"    hidden[{out}] = max(hidden[{out}],0.1*hidden[{out}]);"
    yield "}"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("layer", choices=["spatial0", "spatial1", "spatial2", "mixture"])
    parser.add_argument("weights", type=Path)
    parser.add_argument("shader_dir", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    layers = read_layers(args.weights)
    shader_dir = args.shader_dir.resolve()
    lines = (mixture_shader(layers, shader_dir) if args.layer == "mixture"
             else spatial_shader(args.layer, layers, shader_dir))
    write_if_changed(args.output, "\n".join(lines) + "\n")
