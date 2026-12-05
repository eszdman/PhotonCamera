"""Pinned Jamy-L alignment + robustness + anisotropic merge, CPU execution."""
import argparse
import hashlib
import json
import subprocess
import time
from dataclasses import asdict
from pathlib import Path
import numpy as np
import tifffile
import torch
import numba
import cpu_backend

ROOT=Path(__file__).resolve().parent
COMMIT='27c4655ae4752898e0ae6e9737697c4d89c95226'


def run(args):
    source=ROOT/'reference/jamy-l'
    actual=subprocess.check_output(['git','-C',str(source),'rev-parse','HEAD'],text=True).strip()
    if actual!=COMMIT: raise ValueError('Unexpected reference revision '+actual)
    cpu_backend.install(source,ROOT/'outputs/cpu-source')
    from handheld_super_resolution.config import Config
    from handheld_super_resolution.params import update_snr_config, sanitize_config
    from handheld_super_resolution.utils_image import cfa_to_rggb, rggb_to_cfa, estimate_image_snr
    from handheld_super_resolution.utils_dng import expand_noise_profile_to_rgbg
    from handheld_super_resolution.monte_carlo import generate_noise_lut
    from handheld_super_resolution.noise_lut import save_noise_lut, load_noise_lut
    import handheld_super_resolution.super_resolution as sr
    torch.set_num_threads(args.threads); numba.set_num_threads(args.threads)
    folder=args.folder
    manifest=json.loads((folder/'manifest.json').read_text())
    entries=manifest['frames']
    exif=entries[0]['exif']
    noise=np.fromstring(exif['NoiseProfile'],sep=' ')
    if args.noise_profile:
        noise=np.asarray(json.loads(args.noise_profile.read_text())['noise_profile'])
    alpha,beta=expand_noise_profile_to_rgbg(noise[::2],noise[1::2])
    cfa=np.fromstring(exif['CFAPattern2'],sep=' ',dtype=int).reshape(2,2)
    config=Config(); config.verbose=2; config.scale=1; config.postprocessing.enabled=False
    config.noise_model.alpha=alpha; config.noise_model.beta=beta
    config.robustness.save_mask=True
    # Noise LUTs are sensor/profile specific; never reuse another burst's LUT.
    noise_key=hashlib.sha256(np.asarray([alpha,beta],dtype='<f8').tobytes()).hexdigest()[:16]
    lutpath=ROOT/'outputs'/('noise-lut-'+noise_key+'.npz')
    if not lutpath.exists():
        lut=generate_noise_lut(alpha,beta,threads=args.threads)
        save_noise_lut(lutpath,lut,trials=10_000_000,seed=0,source_dng=str(folder/entries[0]['name']))
    lut=load_noise_lut(lutpath,expected_alpha=alpha,expected_beta=beta)
    config.noise_model.sigma_sq_curve=lut.sigma_noise_sq.tolist()
    config.noise_model.d_sq_curve=lut.d_noise_sq.tolist()
    raws=[]
    for e in entries:
        raw=tifffile.imread(folder/e['name']).astype(np.float32)
        black=np.fromstring(e['exif']['BlackLevel'],sep=' ')
        for y in range(2):
            for x in range(2):
                b=black[(2*y+x)%len(black)]
                raw[y::2,x::2]=(raw[y::2,x::2]-b)/(float(e['exif']['WhiteLevel'])-b)
        if not np.isclose(e['exif']['ExposureTime'],exif['ExposureTime']) or e['exif']['ISO']!=exif['ISO']:
            raise ValueError('This CPU reference comparison requires matching exposure and ISO')
        # Match ESD4D's saved photometric layer normalization. Upstream assumes
        # a single noise model; record any small gain differences in the report.
        raw/=e['layer']
        if args.crop:
            x,y,w,h=args.crop
            assert x%2==y%2==w%2==h%2==0
            raw=raw[y:y+h,x:x+w]
        raws.append(np.ascontiguousarray(cfa_to_rggb(raw,cfa)))
    snr=estimate_image_snr(raws[0],alpha,beta)
    update_snr_config(config,snr); sanitize_config(config,raws[0].shape)
    print('Reference SNR:',snr,'\n'+config.dump(),flush=True)
    output=args.output or ROOT/'outputs'/args.name
    output.mkdir(parents=True,exist_ok=True)
    flow_index=[0]
    original_align=sr.align
    def save_align(*a,**kw):
        flow=original_align(*a,**kw)
        flow_index[0]+=1
        np.save(output/f'flow-f{flow_index[0]:02}.npy',flow.copy_to_host())
        return flow
    sr.align=save_align
    start=time.perf_counter()
    result,debug=sr.main(raws[0],np.stack(raws[1:]),config)
    elapsed=time.perf_counter()-start
    result=np.moveaxis(rggb_to_cfa(np.moveaxis(result,-1,0),cfa),0,-1).copy()
    invalid=~np.isfinite(result).all(axis=-1)
    np.save(output/'invalid-pixels.npy',invalid)
    print('Reference nonfinite pixels:',int(invalid.sum()),flush=True)
    # Same non-debug fallback as upstream process(); retain a validity mask so
    # these pixels cannot silently bias quantitative comparisons.
    result[invalid]=0
    np.save(output/'linear-camera-rgb.npy',result)
    if 'accumulated robustness' in debug:
        np.save(output/'accepted-frames.npy',rggb_to_cfa(debug['accumulated robustness'],cfa).copy()+1)
    (output/'run.json').write_text(json.dumps(dict(commit=actual,backend='Numba CPU port + Torch CPU',
        runtime_seconds_including_jit=elapsed,snr=snr,config=asdict(config),reference=manifest['reference'],
        crop=args.crop,nonfinite_pixels=int(invalid.sum()),frames=[e['name'] for e in entries],
        layer_divisors=[e['layer'] for e in entries],noise_lut=str(lutpath),
        input_manifest_sha256=hashlib.sha256((folder/'manifest.json').read_bytes()).hexdigest()),indent=2,default=lambda v:v.item()))
    print('FINISHED',output,elapsed,flush=True)


if __name__=='__main__':
    parser=argparse.ArgumentParser()
    parser.add_argument('--folder',type=Path,default=ROOT/'data/IMG_20261112_112734')
    parser.add_argument('--name',default='jamy-native')
    parser.add_argument('--threads',type=int,default=8)
    parser.add_argument('--crop',type=int,nargs=4)
    parser.add_argument('--noise-profile',type=Path)
    parser.add_argument('--output',type=Path)
    run(parser.parse_args())
