//
// Created by eszdman on 21.11.2026.
//

#pragma once
#include "PostPipeline.hpp"
#include "framework/kompute/ShaderProgram.hpp"
#include "framework/kompute/ImageWorkgroup.hpp"
#include <kompute/Kompute.hpp>
#include <map>
#include <mutex>
#include <algorithm>
#include <array>
#include <type_traits>
#include <tuple>
#include <utility>
#include <stdexcept>

namespace photon::post {
enum class Format { r32f, r16f, rgba16f, rgba32f, rgba8, rgba10, words, rg16f, packedR16f };

template <Format F> struct Plane {
    std::shared_ptr<kp::Memory> memory;
    Size size{};
};

using Rgba = Plane<Format::rgba16f>;

struct SampledR16f {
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
    BoundImage<ImageBinding> operator()(const Plane<F>& image) const { return {image.memory, image.size}; }
};

template <class Shader, unsigned Slot> struct LinearSamplerBinding {
    static constexpr bool writable = false;
    using Owner = Shader;
    static constexpr unsigned slot = Slot;
    BoundImage<LinearSamplerBinding> operator()(const SampledR16f& lut) const { return {lut.image, lut.size}; }
};

struct Tile {
    Size windowSize, imageSize, tileOrigin, tileSize, interior;
};
static_assert(sizeof(Tile) == 40);

using Resources = std::vector<std::shared_ptr<kp::Memory>>;
using HalfTexels = std::vector<kp::Algorithm::TexelBinding>;
enum class HalfStorage { image, texelBuffer, packedBuffer };
HalfStorage postStorage(const kp::Manager& gpu, std::initializer_list<Size> extents = {});
HalfTexels postDescriptors(HalfStorage storage, const HalfTexels& texels);
std::vector<uint32_t> shaderWords(HalfStorage storage, const char* name);
template <class Push> std::shared_ptr<kp::Algorithm> postAlgorithm(
    kp::Manager& gpu, const Resources& buffers, const std::vector<uint32_t>& words,
    const kp::Workgroup& groups, const std::vector<Push>& push, const HalfTexels& texels,
    HalfStorage storage) {
    auto bindings = postDescriptors(storage, texels);
    if (bindings.empty()) return gpu.algorithm(buffers, words, groups, std::vector<float>{}, push);
    auto pass = gpu.algorithm();
    pass->setTexelBindings(bindings);
    pass->rebuild(buffers, words, groups, std::vector<float>{}, push);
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

// Process-wide pass cache shared across shots on the same device. Entries
// are keyed by shader, workgroup shape and buffer identities; pooled planes
// recur across shots, so pipelines/descriptor sets are created once instead
// of per segment. Retention is bounded by unique-buffer bytes with
// clear-all eviction.
struct PassCacheKey {
    const char* shader;
    std::array<uint32_t, 3> groups;
    std::vector<kp::Memory*> buffers;
    bool tileVariant = false;
    HalfStorage storage = HalfStorage::packedBuffer;
    bool operator<(const PassCacheKey& o) const {
        if (shader != o.shader) return shader < o.shader;
        if (groups != o.groups) return groups < o.groups;
        if (tileVariant != o.tileVariant) return tileVariant < o.tileVariant;
        if (storage != o.storage) return storage < o.storage;
        return buffers < o.buffers;
    }
};
struct CachedPass {
    Resources buffers;
    std::shared_ptr<kp::Algorithm> algorithm;
};
struct PassCacheState {
    std::mutex mutex;
    std::map<PassCacheKey, std::shared_ptr<CachedPass>> entries;
    std::map<kp::Memory*, size_t> retainedBytesByBuffer;
    size_t retainedBytes = 0;
};
std::shared_ptr<PassCacheState> passCacheFor(kp::Manager& gpu);
std::shared_ptr<CachedPass> passCacheFind(const std::shared_ptr<PassCacheState>& cache,
                                          const PassCacheKey& key);
std::shared_ptr<CachedPass> passCacheInsert(const std::shared_ptr<PassCacheState>& cache,
                                            PassCacheKey key, std::shared_ptr<CachedPass> pass);
PassCacheKey passCacheKey(const char* shader, const std::array<uint32_t, 3>& groups,
                          const Resources& buffers, bool tileVariant, HalfStorage storage);

class FramePasses {
  public:
    FramePasses(kp::Manager& gpu, kp::Sequence& sequence)
        : storage(postStorage(gpu)), gpu_(gpu), sequence_(&sequence), cache_(passCacheFor(gpu)) {}
    HalfStorage storage;

    // Chunked submission swaps the recording sequence between segments; the
    // pass cache stays valid because entries are keyed by their buffers.
    void setSequence(kp::Sequence& sequence) { sequence_ = &sequence; }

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
            pass = postAlgorithm(gpu_, buffers, shaderWords(storage, Shader::asset), groups,
                                 std::vector<float>{}, Shader::halfTexels(), storage);
            computeBarrier(*sequence_, buffers);
            sequence_->record<kp::OpAlgoDispatch>(pass);
        } else {
            // Iterations, equal-sized bands and later shots on this device
            // reuse the same pipeline and descriptors.
            const auto key = passCacheKey(Shader::asset, groups, buffers, false, storage);
            if (auto cached = passCacheFind(cache_, key)) {
                pass = cached->algorithm;
            } else {
                pass = postAlgorithm(gpu_, buffers, shaderWords(storage, Shader::asset), groups,
                                     std::vector{params}, Shader::halfTexels(), storage);
                passCacheInsert(cache_, key, std::make_shared<CachedPass>(CachedPass{buffers, pass}));
            }
            computeBarrier(*sequence_, buffers);
            sequence_->record<kp::OpAlgoDispatch>(pass, std::vector<typename Shader::Parameters>{params});
        }
    }
    // The cache is process-wide now; segment boundaries no longer clear it.
    void clear() {}

  private:
    std::shared_ptr<PassCacheState> cache_;
    kp::Manager& gpu_;
    kp::Sequence* sequence_;
};

class TilePasses {
  public:
    TilePasses(kp::Manager& gpu, HalfStorage storage)
        : gpu_(gpu), storage_(storage), cache_(passCacheFor(gpu)) {}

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
        prepare(Shader::asset, groups, std::move(buffers), Shader::halfTexels());
    }
    void record(kp::Sequence& sequence, const Tile& tile) const;

  private:
    void prepare(const char* shader, const kp::Workgroup& groups, Resources buffers, const HalfTexels& texels);
    kp::Manager& gpu_;
    HalfStorage storage_;
    std::shared_ptr<PassCacheState> cache_;
    std::vector<std::shared_ptr<CachedPass>> passes_;
};
} // namespace photon::post
