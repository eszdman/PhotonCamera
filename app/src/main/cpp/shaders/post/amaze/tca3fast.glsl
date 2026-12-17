// Same alias and plateau logic, with fixed Bayer-phase tap lists.
#define TCA_COLOR
#define TCA_ALIAS
#define TCA_PHASE
#include <utils/import_amaze.glsl>
// @post-rg16f u_pair
uniform sampler2D u_pair; // linear guide, measured CFA
#include <amaze/tca_reconstruct.glsl>
