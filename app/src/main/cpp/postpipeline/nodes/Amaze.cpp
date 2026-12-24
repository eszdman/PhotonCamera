//
// Created by eszdman on 21.11.2026.
//

#include "postpipeline/PostGraph.hpp"
#include "amaze_gradcd.hpp"
#include "amaze_bound.hpp"
#include "amaze_hvwt.hpp"
#include "amaze_nyq2.hpp"
#include "amaze_area.hpp"
#include "amaze_green.hpp"
#include "amaze_nyqref.hpp"
#include "amaze_rbpm.hpp"
#include "amaze_pmrbint.hpp"
#include "amaze_gcorr.hpp"
#include "amaze_chroma.hpp"
#include "amaze_final.hpp"
#include "amaze_tca3fast.hpp"
#include "amaze_tca_axes.hpp"
#include "amaze_tca_guide.hpp"
#include <algorithm>

namespace photon::post {
namespace {
class Amaze final : public PostNode {
    void run(PostState&) override;
};
} // namespace

void Amaze::run(PostState& state) {
    using namespace shaders;
    const Size window = amazeWindow(state.image, state.settings);
    const Size interior{window.x - 2 * amazeSkirt, window.y - 2 * amazeSkirt};
    const Size pairs{window.x / 2, window.y};
    TilePasses passes(state.gpu);
    if (state.settings.demosaicing == Demosaicing::tca3fast) {
        auto axes = state.rgba(window);
        auto guide = state.rgba(pairs);
        passes.useProgram<tca_axes>(window)
            .bindInputs(tca_axes::u_cfa(state.cfa))
            .writeTo(tca_axes::img_axes(axes));
        passes.useProgram<tca_guide>(pairs)
            .bindInputs(tca_guide::u_cfa(state.cfa), tca_guide::u_axes(axes))
            .writeTo(tca_guide::img_out(guide));
        passes.useProgram<tca3fast>(interior)
            .bindInputs(tca3fast::u_pair(guide))
            .writeTo(tca3fast::img_out(state.rgb));
    } else {
        // Each assignment reuses a plane after its final reader in the ordered tile passes below.
        auto weights = state.fullFloat(pairs), nyquistTest = state.fullFloat(pairs);
        auto nyquist = state.fullFloat(pairs);
        auto greenWeights = nyquistTest;
        auto grad = state.rgba(window), cdA = state.rgba(window), cd2 = state.rgba(window);
        auto cdB = state.rgba(pairs), refinedGreen = cdB;
        auto greenD = cdA, diagonal = cd2;
        // nyqref is the last reader of greenD. Reuse its left quarter for
        // two (weight, R+B) samples per texel, one per R/B site.
        auto rb = greenD;
        auto correctedGreen = diagonal, chromaD = grad;

        passes.useProgram<gradcd>(pairs)
            .bindInputs(gradcd::u_cfa(state.cfa))
            .writeTo(gradcd::img_grad(grad), gradcd::img_a(cdA), gradcd::img_b(cdB));
        passes.useProgram<bound>(window)
            .bindInputs(bound::u_cda(cdA), bound::u_grad(grad))
            .writeTo(bound::img_out(cd2));
        passes.useProgram<hvwt>(pairs)
            .bindInputs(hvwt::u_cd2(cd2), hvwt::u_cdb(cdB), hvwt::u_grad(grad))
            .writeTo(hvwt::img_hvwt(weights), hvwt::img_nyq(nyquistTest));
        passes.useProgram<nyq2>(pairs).bindInputs(nyq2::u_nyqtest(nyquistTest)).writeTo(nyq2::img_out(nyquist));
        passes.useProgram<area>(pairs)
            .bindInputs(area::u_grad(grad), area::u_nyq2(nyquist))
            .writeTo(area::img_out(weights));
        passes.useProgram<green>(pairs)
            .bindInputs(green::u_grad(grad), green::u_hvwt(weights), green::u_cd2(cd2), green::u_nyq2(nyquist))
            .writeTo(green::img_gd(greenD), green::img_hv(greenWeights));
        passes.useProgram<nyqref>(pairs)
            .bindInputs(nyqref::u_grad(grad), nyqref::u_gd(greenD), nyqref::u_cd2(cd2), nyqref::u_nyq2(nyquist))
            .writeTo(nyqref::img_out(refinedGreen));
        passes.useProgram<rbpm>(pairs).bindInputs(rbpm::u_grad(grad)).writeTo(rbpm::img_out(diagonal));
        passes.useProgram<pmrbint>(packedExtent(window))
            .bindInputs(pmrbint::u_grad(grad), pmrbint::u_rbpm(diagonal))
            .writeTo(pmrbint::img_out(rb));
        passes.useProgram<gcorr>(pairs)
            .bindInputs(gcorr::u_pmrbint(rb), gcorr::u_gd2(refinedGreen), gcorr::u_hvwt(greenWeights),
                        gcorr::u_grad(grad))
            .writeTo(gcorr::img_out(correctedGreen));
        passes.useProgram<chroma>(pairs).bindInputs(chroma::u_gd3(correctedGreen)).writeTo(chroma::img_out(chromaD));
        passes.useProgram<final>(interior)
            .bindInputs(final::u_chroma(chromaD), final::u_hvwt(greenWeights))
            .writeTo(final::img_out(state.rgb));
    }

    for (int y = 0; y < state.image.y; y += interior.y) {
        for (int x = 0; x < state.image.x; x += interior.x) {
            Size crop{std::min(interior.x, state.image.x - x), std::min(interior.y, state.image.y - y)};
            passes.record(state.sequence, {window, state.image, {x, y}, crop, {amazeSkirt, amazeSkirt}});
        }
    }
}

PHOTON_NODE(Amaze, ());
} // namespace photon::post
