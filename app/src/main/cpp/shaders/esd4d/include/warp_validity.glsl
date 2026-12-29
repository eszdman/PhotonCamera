// Aligned observations are normalized to [0,1]. Reserve a negative quad in
// the existing FP16 image for a missing warp, never a synthetic black sample.
const vec4 missingWarp = vec4(-1.);
bool unavailable(vec4 observation) { return observation.x < 0.; }
