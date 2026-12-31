// Share the signed root transform with the axes and guide. No AMaZE scratch.
uniform sampler2D u_model; // @post-rgba32f
uniform sampler2D u_confidence; // @post-r32f @post-grid
uniform sampler2D u_region; // @post-rgba32f
#include <amaze/tca4pyr_root.glsl>
#include <amaze/tca3fast.glsl>
