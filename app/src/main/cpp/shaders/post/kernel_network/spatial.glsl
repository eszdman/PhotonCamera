uniform sampler2D Features;
layout(rgba16f, binding=0) writeonly uniform image2D Atlas;

void applySpatial(ivec2 pixel, ivec2 grid);
void main() {
    ivec2 pixel = ivec2(gl_GlobalInvocationID.xy);
    ivec2 grid = textureSize(Features,0) / INPUT_COLUMNS;
    if (all(lessThan(pixel, grid))) applySpatial(pixel, grid);
}
