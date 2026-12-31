//
// Created by eszdman on 21.11.2026.
//

#pragma once
#include "PostPipeline.hpp"
#include "framework/kompute/ShaderProgram.hpp"
#include "framework/kompute/ImageWorkgroup.hpp"
#include <kompute/Kompute.hpp>
#include <algorithm>
#include <array>
#include <type_traits>
#include <tuple>
#include <utility>
#include <stdexcept>
#include <string>

namespace photon::post {
enum class Format { r32f, r16f, rgba16f, rgba32f, rgba8, r32ui, words, rgba10, packed4, packed2 };

// Four scalar or two vec2 samples per RGBA texel. Only storage and writes use texel coordinates.
constexpr Size packedPairExtent(Size pixels) { return {(pixels.x + 1) / 2, pixels.y}; }
constexpr Size packedExtent(Size pixels) { return {(pixels.x + 3) / 4, pixels.y}; }

template <Format F> struct Plane {
    std::shared_ptr<std::conditional_t<F == Format::words, kp::Tensor, kp::Image>> memory;
    Size size{};
};

using Rgba = Plane<Format::rgba16f>;

struct SampledR32f {
    std::shared_ptr<kp::Image> image;
    Size size;
};

template <class Binding> struct BoundImage {
    using Port = Binding;
    std::shared_ptr<kp::Memory> memory;
    Size size;
};

template <class Shader, unsigned Slot, Format F, bool Writable> struct ImageBinding {
    static constexpr bool writable = Writable;
    using Owner = Shader;
    static constexpr unsigned slot = Slot;
    BoundImage<ImageBinding> operator()(const Plane<F>& image) const {
        if constexpr (F == Format::packed4 && Writable) return {image.memory, packedExtent(image.size)};
        if constexpr (F == Format::packed2 && Writable) return {image.memory, packedPairExtent(image.size)};
        return {image.memory, image.size};
    }
};

template <class Shader, unsigned Slot> struct GatherSamplerBinding {
    static constexpr bool writable = false;
    using Owner = Shader;
    static constexpr unsigned slot = Slot;
    BoundImage<GatherSamplerBinding> operator()(const SampledR32f& lut) const { return {lut.image, lut.size}; }
};

struct Tile {
    Size windowSize, imageSize, tileOrigin, tileSize, interior;
    float rootToe;
};
static_assert(sizeof(Tile) == 44);

using Resources = std::vector<std::shared_ptr<kp::Memory>>;
using ImageBindings = std::vector<kp::Algorithm::ImageBinding>;
std::string postImageReport(const kp::Manager& gpu);
void requirePostImages(const kp::Manager& gpu);
bool fitsPostImage(const vk::PhysicalDeviceLimits& limits, Size size);
std::vector<uint32_t> shaderWords(const char* name);
template <class Push> std::shared_ptr<kp::Algorithm> postAlgorithm(
    kp::Manager& gpu, const Resources& resources, const std::vector<uint32_t>& words,
    const kp::Workgroup& groups, const std::vector<Push>& push, const ImageBindings& images) {
    if (images.empty()) return gpu.algorithm(resources, words, groups, std::vector<float>{}, push);
    auto pass = gpu.algorithm();
    pass->setImageBindings(images);
    pass->rebuild(resources, words, groups, std::vector<float>{}, push);
    return pass;
}
void computeBarrier(kp::Sequence& sequence, const Resources& resources);

template <class First, class... Rest> Resources bindImages(First first, Rest... rest) {
    using Shader = typename First::Port::Owner;
    static_assert((std::is_same_v<Shader, typename Rest::Port::Owner> && ...),
                  "Bindings belong to different shaders");
    constexpr unsigned slots = (1U << First::Port::slot) | (0U | ... | (1U << Rest::Port::slot));
    static_assert(1 + sizeof...(Rest) == Shader::count && slots == (1U << Shader::count) - 1,
                  "Bind every shader input and output exactly once");
    Resources buffers(Shader::count);
    buffers[First::Port::slot] = first.memory;
    ((buffers[Rest::Port::slot] = rest.memory), ...);
    return buffers;
}

template <class Shader, class... Outputs> constexpr void checkOutputs() {
    static_assert(sizeof...(Outputs) > 0, "A post pass needs an output");
    static_assert(((std::is_same_v<Shader, typename std::decay_t<Outputs>::Port::Owner> &&
                    std::decay_t<Outputs>::Port::writable) && ...),
                  "writeTo requires writable ports from this shader");
}

class FramePasses {
  public:
    FramePasses(kp::Manager& gpu, kp::Sequence& sequence) : gpu_(gpu), sequence_(sequence) { requirePostImages(gpu); }

    struct Recorder {
        FramePasses& passes;
        template <class Shader, class Output, class... Inputs>
        void record(const typename Shader::Parameters& vars, const std::tuple<const Output&>& outputs,
                    const Inputs&... inputs) const {
            const auto& output = std::get<0>(outputs);
            passes.dispatch(vars, inputs..., Shader::Output(output));
        }
    };
    template <class Shader> using Program = gpu::ShaderProgram<Shader, Recorder>;
    template <class Shader> Program<Shader> useProgram() {
        return Program<Shader>({*this});
    }

    struct GridRecorder {
        FramePasses& passes;
        Size extent;
        template <class Shader, class... Outputs, class... Inputs>
        void record(const typename Shader::Parameters& vars, const std::tuple<Outputs...>& outputs,
                    const Inputs&... inputs) const {
            checkOutputs<Shader, Outputs...>();
            std::apply([&](const auto&... bound) { passes.compute(extent, vars, inputs..., bound...); }, outputs);
        }
    };
    template <class Shader> using GridProgram = gpu::ShaderProgram<Shader, GridRecorder>;
    template <class Shader> GridProgram<Shader> useProgram(Size extent) {
        return GridProgram<Shader>({*this, extent});
    }

    template <class First, class... Rest>
    void dispatch(typename First::Port::Owner::Parameters params, First first, Rest... rest) {
        Size extent{};
        auto setExtent = [&](const auto& binding) {
            using Port = typename std::decay_t<decltype(binding)>::Port;
            if constexpr (Port::slot + 1 == Port::Owner::count) extent = binding.size;
        };
        setExtent(first);
        (setExtent(rest), ...);
        compute(extent, params, first, rest...);
    }

    template <class First, class... Rest>
    void compute(Size extent, typename First::Port::Owner::Parameters params, First first, Rest... rest) {
        using Shader = typename First::Port::Owner;
        auto buffers = bindImages(first, rest...);
        params.sizes[First::Port::slot] = first.size;
        ((params.sizes[Rest::Port::slot] = rest.size), ...);
        auto groups = gpu::ImageWorkgroup{Shader::localX, Shader::localY}.groups(extent.x, extent.y);
        std::shared_ptr<kp::Algorithm> pass;
        if constexpr (Shader::parameterBuffer) {
            auto uniform = gpu_.tensor(&params, 1, sizeof(params), kp::Memory::DataTypes::eCustom,
                                       kp::Memory::MemoryTypes::eHost);
            buffers.push_back(uniform);
            pass = postAlgorithm(gpu_, buffers, shaderWords(Shader::asset), groups,
                                 std::vector<float>{}, Shader::imageBindings());
            computeBarrier(sequence_, buffers);
            sequence_.record<kp::OpAlgoDispatch>(pass);
        } else {
            // Iterations and equal-sized bands reuse the same pipeline and descriptors.
            auto match = std::find_if(cache_.begin(), cache_.end(), [&](const Prepared& e) {
                return e.shader == Shader::asset && e.groups == groups && e.buffers == buffers;
            });
            if (match != cache_.end()) {
                pass = match->algorithm;
            } else {
                pass = postAlgorithm(gpu_, buffers, shaderWords(Shader::asset), groups,
                                     std::vector{params}, Shader::imageBindings());
                cache_.push_back({Shader::asset, groups, buffers, pass});
            }
            computeBarrier(sequence_, buffers);
            sequence_.record<kp::OpAlgoDispatch>(pass, std::vector<typename Shader::Parameters>{params});
        }
    }
    void clear() { cache_.clear(); }

  private:
    struct Prepared {
        const char* shader;
        std::array<uint32_t, 3> groups;
        Resources buffers;
        std::shared_ptr<kp::Algorithm> algorithm;
    };
    std::vector<Prepared> cache_;
    kp::Manager& gpu_;
    kp::Sequence& sequence_;
};

class TilePasses {
  public:
    explicit TilePasses(kp::Manager& gpu) : gpu_(gpu) { requirePostImages(gpu); }

    struct GridRecorder {
        TilePasses& passes;
        Size extent;
        template <class Shader, class... Outputs, class... Inputs>
        void record(const typename Shader::Parameters&, const std::tuple<Outputs...>& outputs,
                    const Inputs&... inputs) const {
            checkOutputs<Shader, Outputs...>();
            std::apply([&](const auto&... bound) { passes.dispatch(extent, inputs..., bound...); }, outputs);
        }
    };
    template <class Shader> gpu::ShaderProgram<Shader, GridRecorder> useProgram(Size extent) {
        return gpu::ShaderProgram<Shader, GridRecorder>(GridRecorder{*this, extent});
    }

    template <class First, class... Rest> void dispatch(Size extent, First first, Rest... rest) {
        using Shader = typename First::Port::Owner;
        auto buffers = bindImages(first, rest...);
        auto groups = gpu::ImageWorkgroup{Shader::localX, Shader::localY}.groups(extent.x, extent.y);
        prepare(Shader::asset, groups, std::move(buffers), Shader::imageBindings());
    }
    void record(kp::Sequence& sequence, const Tile& tile) const;

  private:
    struct Pass {
        Resources buffers;
        std::shared_ptr<kp::Algorithm> algorithm;
    };
    void prepare(const char* shader, const kp::Workgroup& groups, Resources resources, const ImageBindings& images);
    kp::Manager& gpu_;
    std::vector<Pass> passes_;
};
} // namespace photon::post
