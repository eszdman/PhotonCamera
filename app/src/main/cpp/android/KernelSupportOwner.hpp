#pragma once
#include "../framework/DenoiseSupport.hpp"
#include <memory>

namespace photon {
// The direct kernel buffer owns the auxiliary capture data across the two JNI calls.
// A ShortBuffer view supplied to post has the same native base address.
__attribute__((visibility("default"))) void attachKernelSupport(const void*, std::shared_ptr<const DenoiseSupport>);
__attribute__((visibility("default"))) std::shared_ptr<const DenoiseSupport> kernelSupportFor(const void*);
}
