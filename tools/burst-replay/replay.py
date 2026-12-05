"""Run the opt-in phone replay, check instrumentation success, and pull results."""
import argparse
import json
import subprocess
from pathlib import Path

ROOT=Path(__file__).resolve().parent
DEVICE='/storage/emulated/0/Android/data/com.particlesdevs.photoncamera/files/burst-replay'


def replay(name, variant='accurate', noise=None, strength=-.5, transport='1',
           device_input=DEVICE+'/input', output=ROOT/'outputs', residual_fusion=0, dump_merge=False, residual_robustness=True,
           adaptive_noise=None, joint_green=False, hot_pixels=False, dump_regions=None,
           dump_atlas=False, alignment_override=None, coarse_global=False, alignment_noise_scale=1.0, profile_gpu_sync=False):
    output=Path(output)
    output.mkdir(parents=True,exist_ok=True)
    adb=['adb','-t',str(transport)]
    if noise:
        subprocess.run(adb+['push',str(noise),device_input+'/'+Path(noise).name],check=True)
    args=['-e','class','com.particlesdevs.photoncamera.processing.opengl.BurstReplayTest',
          '-e','burstReplay','true','-e','burstPath',device_input,
          '-e','variant',variant,'-e','outputName',name,'-e','mergeStrength',str(strength),
          '-e','residualFusion',str(residual_fusion),
          '-e','residualRobustness',str(residual_robustness).lower()]
    args+=['-e','jointGreen',str(joint_green).lower(),'-e','hotPixels',str(hot_pixels).lower()]
    args+=['-e','coarseGlobal',str(coarse_global).lower()]
    args+=['-e','alignmentNoiseScale',str(alignment_noise_scale)]
    args+=['-e','profileGpuSync',str(profile_gpu_sync).lower()]
    if noise: args+=['-e','noiseProfile',Path(noise).name]
    if adaptive_noise is not None: args+=['-e','adaptiveNoise',str(adaptive_noise).lower()]
    if dump_merge: args+=['-e','dumpMerge','true']
    if dump_regions is not None: args+=['-e','dumpMergeRegions',json.dumps(dump_regions,separators=(',',':'))]
    if dump_atlas: args+=['-e','dumpAtlas','true']
    if alignment_override:
        subprocess.run(adb+['push',str(alignment_override),device_input+'/'+Path(alignment_override).name],check=True)
        args+=['-e','alignmentOverride',Path(alignment_override).name]
    try:
        run=subprocess.run(adb+['shell','am','instrument','-w','-r']+args+
            ['com.particlesdevs.photoncamera.test/androidx.test.runner.AndroidJUnitRunner'],
            text=True,capture_output=True,timeout=180)
    except subprocess.TimeoutExpired as error:
        def decoded(value): return value.decode(errors='replace') if isinstance(value,bytes) else (value or '')
        (output/f'{name}.log').write_text(decoded(error.stdout)+decoded(error.stderr)+'\nHOST TIMEOUT: device instrumentation may still be running.\n')
        raise
    (output/f'{name}.log').write_text(run.stdout+run.stderr)
    if run.returncode or 'OK (1 test)' not in run.stdout:
        raise RuntimeError(run.stdout+run.stderr)
    for ext in ('u16','json'):
        subprocess.run(adb+['pull',DEVICE+'/'+name+'.'+ext,str(output)],check=True)
    if dump_merge:
        subprocess.run(adb+['pull',DEVICE+'/'+name+'-merge',str(output)],check=True)
    if dump_atlas or alignment_override:
        subprocess.run(adb+['pull',DEVICE+'/'+name+'-alignment',str(output)],check=True)
    report=json.loads((output/f'{name}.json').read_text())
    print(name,report['processing_ms'],'ms',flush=True)


if __name__=='__main__':
    p=argparse.ArgumentParser()
    p.add_argument('name'); p.add_argument('--variant',default='accurate',choices=['accurate','legacy','motion','nearest','bilinear','lanczos2'])
    p.add_argument('--noise',type=Path); p.add_argument('--strength',type=float,default=-.5)
    p.add_argument('--transport',default='1')
    p.add_argument('--device-input',default=DEVICE+'/input')
    p.add_argument('--output',type=Path,default=ROOT/'outputs')
    p.add_argument('--residual-fusion',type=float,default=0)
    p.add_argument('--dump-merge',action='store_true',help='Read back fixed tester-burst ROIs each frame; invalidates timing')
    p.add_argument('--no-residual-robustness',action='store_true')
    p.add_argument('--joint-green',action='store_true')
    p.add_argument('--hot-pixels',action='store_true')
    p.add_argument('--coarse-global',action='store_true',help='Test Halide global coarse seed on the existing grid')
    p.add_argument('--alignment-noise-scale',type=float,default=1.0,help='Replay-only variance scale for Gaussian alignment; 0 disables the Gaussian weight, merge noise stays unchanged')
    p.add_argument('--dump-atlas',action='store_true',help='Read back the actual post-hot-pixel motion atlas; invalidates timing')
    p.add_argument('--dump-regions',type=json.loads,help='Packed raw ROI boxes as JSON, used with --dump-merge')
    p.add_argument('--alignment-override',type=Path,help='Diagnostic FP32 atlas replacing the computed field before merging')
    p.add_argument('--adaptive-noise',action=argparse.BooleanOptionalAction,default=None,
                   help='Override adaptive fitting for this replay; fixed --noise takes precedence')
    p.add_argument('--profile-gpu-sync',action='store_true',help='Serialize GPU stages for diagnostic timings; inflates shot time')
    a=p.parse_args()
    if not a.name.replace('-','').replace('_','').isalnum(): p.error('Invalid output name')
    replay(a.name,a.variant,a.noise,a.strength,a.transport,a.device_input,a.output,a.residual_fusion,a.dump_merge,not a.no_residual_robustness,a.adaptive_noise,a.joint_green,a.hot_pixels,a.dump_regions,a.dump_atlas,a.alignment_override,a.coarse_global,a.alignment_noise_scale,a.profile_gpu_sync)
