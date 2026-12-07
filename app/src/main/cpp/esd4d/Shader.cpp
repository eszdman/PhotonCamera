//
// Created by eszdman on 19.11.2026.
//

#include "Shader.hpp"
#include <cmrc/cmrc.hpp>
#include <cstring>
#include <kompute/Kompute.hpp>
#include <algorithm>
#include <initializer_list>
CMRC_DECLARE(esd4d);
namespace photon::esd4d {
std::vector<std::uint32_t> shader(const std::string& name) {
    const auto file = cmrc::esd4d::get_filesystem().open(name + ".spv");
    std::vector<std::uint32_t> words(file.size() / sizeof(std::uint32_t));
    std::memcpy(words.data(), file.begin(), file.size());
    return words;
}

bool usesRowShaders(kp::Manager& gpu) {
    const auto p = gpu.getDeviceProperties();
#ifdef __ANDROID__
    return p.vendorID == 0x5143 && p.deviceID == 0x43050a01; // Adreno 740
#else
    return p.vendorID == 0x1002 && p.deviceID == 0x7550 && p.deviceType == vk::PhysicalDeviceType::eDiscreteGpu;
#endif
}

gpu::ImageWorkgroup ShaderLibrary::workgroup(kp::Manager& gpu, std::string_view shaderName, unsigned height) {
    static constexpr std::initializer_list<std::string_view> rowShaders = {
#include "esd4d_row_shaders.inc"
    };
    if (std::find(rowShaders.begin(), rowShaders.end(), shaderName) != rowShaders.end() &&
        usesRowShaders(gpu) && height <= gpu.getDeviceProperties().limits.maxComputeWorkGroupCount[1])
        return {ESD4D_ROW_WIDTH, 1};
    return {};
}

std::vector<std::uint32_t> ShaderLibrary::load(const std::string& name, gpu::ImageWorkgroup shape) {
    return shader(shape.y == 1 ? name + "_row" : name);
}
} // namespace photon::esd4d
