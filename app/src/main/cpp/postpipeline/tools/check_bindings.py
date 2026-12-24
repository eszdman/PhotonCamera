#
# Created by eszdman on 21.11.2026.
#

"""Confirm that a shader interface change is caught at its C++ call site."""
import subprocess
import sys
import tempfile
from pathlib import Path

compiler, includes = sys.argv[1:]
flags = ['-I' + item for item in Path(includes).read_text().splitlines() if item]
prefix = '''
#include "EsdShaders.hpp"
#include "amaze_gradcd.hpp"
#include "amaze_bound.hpp"
#include "remap_packed.hpp"
#include "esd3d2_steered.hpp"
#include "esd3d2_steered_prod.hpp"
using namespace photon::post;
using namespace photon::post::shaders;
using Filter = esd3d2_steered;
using namespace photon::esd4d;
using WarpShader = photon::esd4d::shaders::warp;
void record(FramePasses& passes, Plane<Format::r16f> rawCfa, Plane<Format::r32f> cfa, Plane<Format::rgba16f> color, Plane<Format::packed2> gradient,
            kp::Manager& gpu, kp::Sequence& queue, TensorPass& slot,
            std::shared_ptr<kp::TensorT<uint32_t>> raw, std::shared_ptr<kp::Image> source,
            std::shared_ptr<kp::Image> base, std::shared_ptr<kp::Image> motion,
            std::shared_ptr<kp::Image> coverage, std::shared_ptr<kp::Image> destination) {
    auto warp = slot.useProgram(gpu, queue, assets::warp_floor, 8, 8);
    auto program = passes.useProgram<Filter>();
'''
cases = {
    'valid': 'bindImages(bound::u_cda(color), bound::u_grad(color), bound::img_out(color));',
    'valid_sampler': 'remap_packed::RemapLut(SampledR32f{});',
    'buffer_as_sampler': 'remap_packed::RemapLut(cfa);',
    'sampler_as_buffer': 'remap_packed::InputBuffer(SampledR32f{});',
    'missing': 'bindImages(bound::u_cda(color));',
    'duplicate': 'bindImages(bound::u_cda(color), bound::u_cda(color), bound::img_out(color));',
    'format': 'bindImages(bound::u_cda(rawCfa), bound::u_grad(color), bound::img_out(color));',
    'scalar_as_packed_cfa': 'gradcd::u_cfa(rawCfa);',
    'color_as_packed_gradient': 'Filter::GradBuffer(color);',
    'foreign': 'bindImages(gradcd::u_cfa(Plane<Format::packed4>{}), bound::img_out(color));',
    'valid_program': '''program.setVar(Filter::MOIRE, 1.5f);
                        program.bindInputs(Filter::InputBuffer(color), Filter::GradBuffer(gradient)).writeTo(color);''',
    'valid_tile_output': 'TilePasses(gpu).useProgram<bound>({8, 8}).bindInputs(bound::u_cda(color), bound::u_grad(color)).writeTo(bound::img_out(color));',
    'readonly_tile_output': 'TilePasses(gpu).useProgram<bound>({8, 8}).bindInputs(bound::img_out(color), bound::u_grad(color)).writeTo(bound::u_cda(color));',
    'tensor_as_pixel_plane': 'Plane<Format::r16f>{raw, {8, 8}};',
    'image_as_storage_buffer': 'Plane<Format::words>{rawCfa.memory, {8, 8}};',
    'foreign_var': 'program.setVar(esd3d2_steered_prod::MOIRE, 1.5f);',
    'wrong_var_type': 'program.setVar(Filter::kernelRadius, 3.5f);',
    'missing_input': 'program.bindInputs(Filter::InputBuffer(color)).writeTo(color);',
    'foreign_input': 'program.bindInputs(esd3d2_steered_prod::InputBuffer(color), Filter::GradBuffer(gradient)).writeTo(color);',
    'wrong_output': 'program.bindInputs(Filter::InputBuffer(color), Filter::GradBuffer(gradient)).writeTo(cfa);',
    'stale': 'bindImages(bound::old_input(color), bound::u_grad(color), bound::img_out(color));',
}
warp_call = ('warp.bindInputs(WarpShader::Source(source), WarpShader::Accumulator(base), '
             'WarpShader::Motion(motion), WarpShader::DestinationCoverage(coverage))'
             '.writeTo(WarpShader::Destination(destination));')
cases.update({
    'valid_warp': 'WarpShader::Parameters params{}; params.exposure = 1.f; warp.setVars(params);' + warp_call,
    'foreign_tensor_params': 'warp.setVars(photon::esd4d::shaders::combine::Parameters{});',
    'readonly_image_output': warp_call.replace('Source(source)', 'Destination(destination)')
                                      .replace('writeTo(WarpShader::Destination(destination)', 'writeTo(WarpShader::Source(source)'),
    'duplicate_image': warp_call.replace('Accumulator(base)', 'Source(base)'),
    'missing_coverage': warp_call.replace(', WarpShader::DestinationCoverage(coverage)', ''),
    'tensor_as_motion_image': warp_call.replace('Motion(motion)', 'Motion(raw)'),
    'foreign_tensor_var': 'warp.setVar(photon::esd4d::shaders::combine::exposure, 1.f);',
})
with tempfile.TemporaryDirectory() as temp:
    path = Path(temp) / 'post_contract.cpp'
    for name, code in cases.items():
        path.write_text(prefix + code + '\n}\n')
        result = subprocess.run([compiler, '-std=c++17', '-fsyntax-only', *flags, path],
                                capture_output=True, text=True)
        if (result.returncode == 0) != (name in ('valid', 'valid_sampler', 'valid_program', 'valid_tile_output', 'valid_warp')):
            raise SystemExit(f"Unexpected compile result for {name}: {result.stderr}")
