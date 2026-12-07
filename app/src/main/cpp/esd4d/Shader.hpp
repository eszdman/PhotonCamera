//
// Created by eszdman on 19.11.2026.
//

#pragma once
#include "framework/kompute/TensorPass.hpp"
#include <cstdint>
#include <string>
#include <vector>

namespace photon::esd4d {
struct ShaderLibrary {
    static gpu::ImageWorkgroup workgroup(kp::Manager&, std::string_view name, unsigned height);
    static std::vector<std::uint32_t> load(const std::string& name, gpu::ImageWorkgroup);
};
using TensorPass = gpu::TensorPass<ShaderLibrary>;
bool usesRowShaders(kp::Manager&);
std::vector<std::uint32_t> shader(const std::string& name);
}
