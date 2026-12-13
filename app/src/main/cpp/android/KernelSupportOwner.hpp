#pragma once
#include "../framework/DenoiseSupport.hpp"
#include <memory>

namespace photon {
// The merged Bayer allocation owns support across the two JNI calls, even without a kernel map.
// Allocator.free removes the entry before recycling the buffer address.
__attribute__((visibility("default"))) void attachKernelSupport(const void*, std::shared_ptr<const DenoiseSupport>);
__attribute__((visibility("default"))) std::shared_ptr<const DenoiseSupport> kernelSupportFor(const void*);
}
