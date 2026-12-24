// Same alias and plateau logic, with fixed Bayer-phase tap lists.
#define TCA_COLOR
#define TCA_ALIAS
#define TCA_PHASE
#include <utils/import_amaze.glsl>
uniform sampler2D u_pair; // RG = even-x (guide, CFA), BA = odd-x (guide, CFA)
#include <amaze/tca_reconstruct.glsl>
