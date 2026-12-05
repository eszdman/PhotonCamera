// Keep plain Halide alignment available in builds without ncnn.
#include "refine_net.h"

bool refine_net_load(AAssetManager*) noexcept { return false; }
RefineNet* refine_net_create(int, int, int, const void*, bool) noexcept { return nullptr; }
void refine_net_destroy(RefineNet*) noexcept {}
bool refine_net_run(const RefineNet*, const void*, int, const float*, std::size_t,
                    float*, std::size_t) noexcept { return false; }
