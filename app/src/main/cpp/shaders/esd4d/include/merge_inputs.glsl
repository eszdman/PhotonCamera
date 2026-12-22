//
// Created by eszdman on 19.11.2026.
//

#ifndef PHOTON_MERGE_INPUTS_GLSL
#define PHOTON_MERGE_INPUTS_GLSL

#include "accumulator.glsl"
layout(ESD_ACCUMULATOR_FORMAT, binding=0) uniform readonly image2D Base;
layout(rgba16f, binding=1) uniform readonly image2D Aligned;
layout(ESD_ACCUMULATOR_FORMAT, binding=2) uniform writeonly image2D Output;
layout(r32f, binding=3) uniform image2D Support;
layout(rgba16f, binding=4) uniform readonly image2D KernelMap;
layout(rgba16f, binding=5) uniform readonly image2D AlignedCoverage;
layout(rgba32f, binding=6) uniform image2D LaneSupport;
layout(r32f, binding=7) uniform image2D SquaredSupport;

#include "merge_parameters.glsl"

#endif
