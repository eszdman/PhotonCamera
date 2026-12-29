#include "MicroPipeline.hpp"
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <stdexcept>

using namespace photon::microPipeline;
using photon::tuning::Preferences;
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "LUT failed line %d: %s\n", __LINE__, #x); std::abort(); } } while (0)

namespace {
// An asymmetric nonlinear texture with partial alpha, distinct across tile seams.
unsigned texel(int x, int y, int c) {
    return (x * (17 + 5*c) + y * (23 + 9*c) + x*y + 77*c) & 255;
}
PostLut texture(int side) {
    std::shared_ptr<uint8_t> data(new uint8_t[side*side*4], std::default_delete<uint8_t[]>());
    for (int y = 0; y < side; ++y) for (int x = 0; x < side; ++x)
        for (int c = 0; c < 4; ++c) data.get()[4*(y*side+x)+c] = texel(x,y,c);
    return PostLut(std::move(data), side, side);
}

// Reference: Initial's two linearly filtered, texel-centered texture samples.
int reference(int tiles, const uint8_t* rgb, int c) {
    int edge = tiles * tiles;
    auto coord = [&](int i) { return rgb[i] * (edge-1) / 255.; };
    auto mix = [](double a, double b, double t) { return a + (b-a)*t; };
    auto sample = [&](int z) {
        double x = (z % tiles)*edge + coord(0), y = (z / tiles)*edge + coord(1);
        auto row = [&](int j) {
            auto val = [&](int i) { return (texel(i,j,c)*texel(i,j,3)+127)/255; };
            return mix(val(int(x)), val(int(std::ceil(x))), x - std::floor(x));
        };
        return mix(row(int(y)), row(int(std::ceil(y))), y - std::floor(y));
    };
    double z = coord(2);
    return int(std::lround(mix(sample(int(z)), sample(int(std::ceil(z))), z - std::floor(z))));
}

void checkSamples() {
    CHECK(!PostLut::validSize(511,511) && !PostLut::validSize(512,513));
    CHECK(!PostLut::validSize(0,0) && !PostLut::validSize(4913,4913));
    for (int tiles : {8,10,12,14,16}) {
        int side = tiles * tiles * tiles;
        CHECK(PostLut::validSize(side,side));
        auto lut = texture(side);
        for (int z = 0; z < 256; ++z) for (int i = 0; i < 32; ++i) {
            uint8_t input[] = {uint8_t(i < 4 ? (i&1)*255 : i*47+z),
                               uint8_t(i < 4 ? (i>>1)*255 : i*29-z), uint8_t(z), 255};
            uint8_t pixel[4];
            std::memcpy(pixel,input,4);
            lut.apply(pixel,1);
            for (int c = 0; c < 3; ++c) CHECK(pixel[c] == reference(tiles,input,c));
            CHECK(pixel[3] == 255);
        }
    }
}

void checkStream() {
    constexpr int n = 320 * 240;
    alignas(64) static uint16_t grid[n*4];
    alignas(64) static uint8_t base[n*4], out[n*4], expected[n*4];
    for (int i = 0; i < n; ++i) {
        for (int c = 0; c < 3; ++c) grid[4*i+c] = 0x2400 + (i*7+c*337)%0x1800;
        grid[4*i+3] = 0x3c00;
    }
    Frame frame{{1,0,0,0,1,0,0,0,1},{1,1,1},1,0,0};
    MicroPipeline stream;
    auto render = [&](uint8_t* pixels) { CHECK(stream.develop(grid, frame, pixels) == 0); };
    int loads = 0;
    auto load = [&] { ++loads; return texture(512); };
    Preferences prefs{{"pref_tunable_locallaplacian2_enabled", "false"}};
    stream.loadTunables(prefs,load);
    render(base);
    auto history = stream.response();
    prefs["pref_tunable_initial_postlut"] = "test.png";
    stream.loadTunables(prefs,load);
    render(out);
    render(out);
    CHECK(loads == 1 && history == stream.response());
    // Development must be bit-identical to no LUT, with or without LLF.
    CHECK(!std::memcmp(base,out,sizeof(out)));
    uint8_t cube[4 * PostLut::colors + 1]{};
    cube[sizeof(cube)-1] = 77;
    auto sample = [](int i) -> uint8_t { return i < 2 ? 4*i : 16 + ((i-2)*239+7)/14; };
    for (int i=0; i<PostLut::colors; ++i) {
        cube[4*i] = sample(i%17);
        cube[4*i+1] = sample((i/17)%17);
        cube[4*i+2] = sample(i/289);
        cube[4*i+3] = 255;
    }
    CHECK(stream.applyPostLut(cube));
    for (int i=0; i<PostLut::colors; ++i) {
        uint8_t rgb[] = {sample(i%17), sample((i/17)%17), sample(i/289), 255};
        for (int c=0; c<3; ++c) CHECK(cube[4*i+c] == reference(8,rgb,c));
        CHECK(cube[4*i+3] == 255);
    }
    CHECK(cube[sizeof(cube)-1] == 77);
    stream.loadTunables({});
    render(expected);
    CHECK(!stream.applyPostLut(cube));
    auto local = prefs;
    local.erase("pref_tunable_locallaplacian2_enabled");
    stream.loadTunables(local,load);
    render(out);
    CHECK(!std::memcmp(expected,out,sizeof(out)) && loads == 2);
    CHECK(stream.applyPostLut(cube));
    CHECK(!std::memcmp(expected,out,sizeof(out)));

    // Decoder failure must drop the previous look, not disable development.
    stream.loadTunables(prefs,[] { return PostLut{}; });
    CHECK(!stream.applyPostLut(cube));
    render(out);
    CHECK(!std::memcmp(base,out,sizeof(out)));
    for (auto mode : {"new", "off"}) {
        prefs["pref_tunable_postpipeline_tonepipeline"] = mode;
        stream.loadTunables(prefs,load);
        CHECK(!stream.applyPostLut(cube));
        render(out);
        stream.loadTunables(prefs);
        render(expected);
        CHECK(loads == 2 && !std::memcmp(expected,out,sizeof(out)));
    }
    stream.loadTunables(local,load);
    prefs["pref_tunable_initial_postlut"] = "";
    prefs["pref_tunable_postpipeline_tonepipeline"] = "curve";
    stream.loadTunables(prefs,load);
    render(out);
    CHECK(!stream.applyPostLut(cube));
    CHECK(loads == 3 && !std::memcmp(base,out,sizeof(out)));
}
} // namespace

int main() {
    checkSamples();
    checkStream();
    std::puts("PASS tiled LUT, alpha, tone modes, reload, metering and local contrast order");
}
