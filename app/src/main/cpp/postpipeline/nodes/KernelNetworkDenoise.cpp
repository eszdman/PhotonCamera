#include "PostNodes.hpp"
#include "SparseDenoise.hpp"
#include "net_down.hpp"
#include "net_weights.hpp"
#include "net_variance.hpp"
#include "net_nearby.hpp"
#include "net_describe.hpp"
#include "net_spatial0.hpp"
#include "net_spatial1.hpp"
#include "net_spatial2.hpp"
#include "net_mixture.hpp"
#include "net_color.hpp"
#include "net_average.hpp"
#include "net_combine.hpp"
#include <algorithm>
#include <array>
#include <cmath>


namespace photon::post {
namespace {
using namespace shaders;

Size halfSize(Size s) { return {(s.x+1)/2, (s.y+1)/2}; }

void down(PostState& s, Rgba input, Rgba output) {
    s.passes.useProgram<net_down>().bindInputs(net_down::Source(input)).writeTo(output);
}

template<size_t N>
std::array<Rgba, N> pyramid(PostState& s, Rgba input) {
    std::array<Rgba, N> levels;
    levels[0] = input;
    for (size_t i=1; i<N; ++i) {
        levels[i] = s.rgba(halfSize(levels[i-1].size));
        down(s, levels[i-1], levels[i]);
    }
    return levels;
}

template<class Layer>
void convolve(PostState& s, Size grid, Rgba input, Rgba output) {
    s.passes.useProgram<Layer>(grid).bindInputs(Layer::Features(input))
        .writeTo(Layer::Atlas(output));
}
} // namespace

void KernelNetworkDenoise::run(PostState& s) {
    using namespace shaders;
    const std::array<float,2> mergedNoise{s.settings.noiseS, s.settings.noiseO};
    if (mergedNoise[0] == 0 && mergedNoise[1] == 0) return;
    const Rgba kernels = s.resolveKernelMap();
    if (!kernels.memory) {
        if (s.settings.esd3d.enabledFor(s.settings)) s.settings.esd3d.run(s);
        return;
    }
    const bool fresh = kernels.memory == s.inferredTexture.memory;
    const Size origin = fresh ? s.freshKernelOrigin : s.kernelOrigin;
    const auto* support = s.denoiseSupport;
    if (support && (support->frames < 2 || support->width < 1 || support->height < 1 ||
                    support->effective.size() != size_t(support->width)*support->height)) support = nullptr;
    const auto noise = support ? support->singleFrameNoise : mergedNoise;
    const auto host = kp::Memory::MemoryTypes::eHost;
    const Plane<Format::words> counts = support
        ? Plane<Format::words>{s.gpu.tensorT(support->effective, host), {support->width, support->height}}
        : Plane<Format::words>{s.gpu.tensorT(std::vector<float>{1.f}, host), {1,1}};
    std::array<float,3> gains;
    std::transform(s.settings.whitePoint.begin(), s.settings.whitePoint.end(), gains.begin(),
                   [](float v) { return std::isfinite(v) && v > 0.f ? 1.f/v : 1.f; });

    const auto source = pyramid<4>(s, s.rgb);
    const Size grid = source[2].size;
    const auto weights = s.rgba(grid);
    auto kernel = s.passes.useProgram<net_weights>();
    kernel.setVar(net_weights::Origin,{float(origin.x),float(origin.y)});
    kernel.setVar(net_weights::Extent,{4.f*kernels.size.x,float(fresh ? s.image.y : s.kernelExtentY)});
    kernel.bindInputs(net_weights::Kernels(kernels)).writeTo(weights);
    std::array<Rgba,4> neighbors;
    neighbors[0] = s.rgba(s.image);
    const auto variance = s.rgba(s.image);
    auto var = s.passes.useProgram<net_variance>(s.image);
    var.setVar(net_variance::Noise,noise);
    var.setVar(net_variance::Gains,gains);
    var.setVar(net_variance::Phase,s.kernelOrigin);
    var.setVar(net_variance::SupportSize,counts.size);
    var.bindInputs(net_variance::Source(source[0]),net_variance::Mean(source[3]),net_variance::Counts(counts), net_variance::Weights(weights))
        .writeTo(net_variance::Output(variance), net_variance::Neighbor(neighbors[0]));
    const auto variances = pyramid<4>(s, variance);
    for (int i=1; i<4; ++i) {
        neighbors[i] = s.rgba(source[i].size);
        auto pass = s.passes.useProgram<net_nearby>();
        pass.setVar(net_nearby::Level,i);
        pass.bindInputs(net_nearby::Source(source[i]),net_nearby::Var(variances[i]),net_nearby::Weights(weights))
            .writeTo(neighbors[i]);
    }

    const auto features = s.rgba({3*grid.x,3*grid.y});
    const auto stats = s.rgba(grid);
    auto describe = s.passes.useProgram<net_describe>({grid.x,4*grid.y});
    describe.setVar(net_describe::Noise,noise);
    describe.setVar(net_describe::Gains,gains);
    describe.setVar(net_describe::Phase,s.kernelOrigin);
    describe.setVar(net_describe::SupportSize,counts.size);
    describe.setVar(net_describe::Capture,{1.f+.125f*std::log2(std::max(noise[0],1e-12f)),
                                           1.f+.0625f*std::log2(std::max(noise[1],1e-12f))});
    describe.bindInputs(net_describe::Source(source[0]),net_describe::Var(variance),
                        net_describe::A(neighbors[0]),net_describe::B(neighbors[1]),
                        net_describe::C(neighbors[2]),net_describe::D(neighbors[3]),net_describe::Weights(weights),
                        net_describe::Quarter(source[2]),net_describe::Counts(counts))
        .writeTo(net_describe::Atlas(features),net_describe::Statistics(stats));
    const auto hidden = s.rgba({2*grid.x,2*grid.y}), next = s.rgba(hidden.size);
    convolve<net_spatial0>(s,grid,features,hidden);
    convolve<net_spatial1>(s,grid,hidden,next);
    convolve<net_spatial2>(s,grid,next,hidden);
    const auto network = s.nextRgb();
    s.passes.useProgram<net_mixture>(s.image)
        .bindInputs(net_mixture::Source(source[0]),net_mixture::Var(variance),net_mixture::A(neighbors[0]),
                    net_mixture::B(neighbors[1]),net_mixture::C(neighbors[2]),net_mixture::D(neighbors[3]),
                    net_mixture::Logits(hidden)).writeTo(net_mixture::Output(network));
    s.rgb = network;
    if (support) sparseNlm(s,*support,gains,counts,2);

    const auto statistics = pyramid<3>(s,stats);
    // Reuse the input pyramid after the noise measurement.
    for (size_t i=1;i<source.size();++i) down(s,i==1 ? network : source[i-1],source[i]);
    const auto sixteenth = s.rgba(halfSize(source[3].size));
    down(s,source[3],sixteenth);
    const auto color = neighbors[2];
    s.passes.useProgram<net_color>()
        .bindInputs(net_color::Network(network),net_color::Quarter(source[2]),net_color::Sixteenth(sixteenth),
                    net_color::HalfStats(statistics[1])).writeTo(color);
    auto average = [&](Rgba input,Rgba output,int spacing,float bandwidth) {
        auto pass = s.passes.useProgram<net_average>();
        pass.setVar(net_average::Spacing,spacing);
        pass.setVar(net_average::Bandwidth,bandwidth);
        pass.bindInputs(net_average::Image(input),net_average::Features(stats)).writeTo(output);
    };
    average(network,neighbors[0],1,1.4f);
    average(neighbors[0],variance,3,1.1f);
    auto combine = s.passes.useProgram<net_combine>(s.image);
    combine.setVar(net_combine::Phase,s.kernelOrigin);
    combine.setVar(net_combine::SupportSize,counts.size);
    combine.bindInputs(net_combine::Network(network),net_combine::Wide(variance),net_combine::Color(color),
                       net_combine::Features(stats),net_combine::Energy(statistics[2]),net_combine::Quarter(source[2]),
                       net_combine::Eighth(source[3]),net_combine::Counts(counts)).writeTo(net_combine::Output(neighbors[0]));
    s.rgb = neighbors[0];
}
} // namespace photon::post
