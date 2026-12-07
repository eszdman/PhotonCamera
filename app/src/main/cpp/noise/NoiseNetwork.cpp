#include "NoiseNetwork.hpp"
#include <net.h>
#include <algorithm>
#include <cmath>
#include <stdexcept>

#ifdef PHOTON_EMBED_NOISE_MODEL
#include "../framework/EmbeddedModelReader.hpp"
#include <string>
CMRC_DECLARE(esdmodel);
#endif

namespace noise {
namespace {
struct Network {
    ncnn::Net net;
    NetworkConfig config;

    explicit Network(AAssetManager* assets) {
        net.opt.num_threads = 1;
        net.opt.use_vulkan_compute = false;
        net.opt.use_packing_layout = false;
        net.opt.use_fp16_storage = net.opt.use_fp16_arithmetic = net.opt.use_fp16_packed = false;
        net.opt.use_bf16_storage = false;
#ifdef PHOTON_EMBED_NOISE_MODEL
        auto fs = cmrc::esdmodel::get_filesystem();
        auto param = fs.open("noise_estimator_image.ncnn.param");
        photon::EmbeddedModelReader weights(fs.open("noise_estimator_image.ncnn.bin"));
        if (net.load_param_mem(std::string(param.begin(), param.end()).c_str()) || net.load_model(weights))
#else
        if (!assets || net.load_param(assets, "models/noise_estimator_image.ncnn.param") ||
            net.load_model(assets, "models/noise_estimator_image.ncnn.bin"))
#endif
            throw std::runtime_error("Cannot load the image-only ncnn noise estimator");
        auto ex = net.create_extractor();
        ncnn::Mat data;
        if (ex.extract("config", data) || data.w != 3 || data.dims != 1)
            throw std::runtime_error("Invalid noise estimator calibration");
        config = {{std::exp(data[0]), std::exp(data[1])}, data[2]};
    }
};

const Network& network(AAssetManager* assets = nullptr) {
    static const Network instance(assets);
    return instance;
}

template<size_t Outputs, size_t Inputs>
std::array<float, Outputs> infer(const char* input, const std::array<float, Inputs>& values, const char* output) {
    auto ex = network().net.create_extractor();
    ncnn::Mat in(static_cast<int>(Inputs));
    if (in.empty()) throw std::bad_alloc();
    std::copy(values.begin(), values.end(), static_cast<float*>(in));
    ncnn::Mat out;
    if (ex.input(input, in) || ex.extract(output, out) || out.dims != 1 || out.w != Outputs)
        throw std::runtime_error("Image noise inference failed");
    std::array<float, Outputs> result;
    std::copy_n(static_cast<const float*>(out), Outputs, result.begin());
    return result;
}
}

const NetworkConfig& networkConfig(AAssetManager* assets) { return network(assets).config; }
std::array<float, 2> predictLogPair(const std::array<float, 57>& features) {
    return infer<2>("features", features, "log_pair");
}
float predictQualityLogit(const std::array<float, 7>& evidence) {
    return infer<1>("evidence", evidence, "quality_logit")[0];
}
}
