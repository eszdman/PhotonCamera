// Each 2x2 tile in the coefficient atlas represents one 4x4 image patch.
// The four channels hold horizontal DCT coefficients for one vertical mode.
const vec3 lum = vec3(.2126, .7152, .0722);
const vec4 basis[4] = vec4[4](vec4(.5), vec4(.65328148, .27059805, -.27059805, -.65328148), vec4(.5, -.5, -.5, .5),
                              vec4(.27059805, -.65328148, .65328148, -.27059805));
vec4 column(int i) { return vec4(basis[0][i], basis[1][i], basis[2][i], basis[3][i]); }
