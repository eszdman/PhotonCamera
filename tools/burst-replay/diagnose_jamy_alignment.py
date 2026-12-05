"""Alignment-only stage ablations of the pinned CPU Jamy-L reference.

Inputs/config match run_reference.py. These runs change one alignment setting,
not reconstruction; differences from the full flow are not ground-truth error.
"""
import argparse, copy, json, time
from pathlib import Path
import numpy as np
import numba, torch, tifffile
import cpu_backend

ROOT = Path(__file__).resolve().parent

def run(args):
    cpu_backend.install(ROOT/'reference/jamy-l', ROOT/'outputs/cpu-source')
    from handheld_super_resolution.config import Config
    from handheld_super_resolution.params import update_snr_config, sanitize_config
    from handheld_super_resolution.utils_image import cfa_to_rggb, compute_grey_images
    import handheld_super_resolution.alignment as al
    torch.set_num_threads(8); numba.set_num_threads(8)
    meta=json.loads((args.reference/'run.json').read_text())
    manifest=json.loads((args.folder/'manifest.json').read_text())
    cfa=np.fromstring(manifest['frames'][0]['exif']['CFAPattern2'],sep=' ',dtype=int).reshape(2,2)
    def raw(i):
        entry=manifest['frames'][i]; exif=entry['exif']
        v=tifffile.imread(args.folder/entry['name']).astype('f4')
        black=np.fromstring(exif['BlackLevel'],sep=' ')
        for y in range(2):
            for x in range(2):
                b=black[(2*y+x)%len(black)]
                v[y::2,x::2]=(v[y::2,x::2]-b)/(float(exif['WhiteLevel'])-b)
        return cpu_backend.to_device(np.ascontiguousarray(cfa_to_rggb(v/entry['layer'],cfa)))
    basecfg=Config(); update_snr_config(basecfg,meta['snr']); basecfg.verbose=0
    sanitize_config(basecfg,raw(0).shape)
    assert basecfg.alignment.grey_method==meta['config']['alignment']['grey_method']
    args.output.mkdir(parents=True,exist_ok=True)
    grey={i:compute_grey_images(raw(i),basecfg.alignment.grey_method) for i in [0]+args.frames}
    original=al.align_lvl
    results={}
    for mode in ['full','no_ica','nearest','narrow_middle']:
        cfg=copy.deepcopy(basecfg)
        if mode=='no_ica': cfg.alignment.ica.n_iter=0
        if mode=='nearest': cfg.alignment.flow_upscale_mode='nearest'
        if mode=='narrow_middle': cfg.alignment.search_radii[1:3]=[1,1]
        init=al.init_alignment(grey[0],cfg)
        results[mode]={}
        for frame in args.frames:
            stage={}
            def capture(*a,**kw):
                l=kw['l']; original(*a,**kw)
                stage[f'level{l}']=a[7].detach().numpy().copy()
            al.align_lvl=capture
            t=time.perf_counter()
            flow=al.align(*init,grey[frame],cfg).copy_to_host()
            elapsed=time.perf_counter()-t
            np.save(args.output/f'{mode}-f{frame:02}.npy',flow)
            np.savez(args.output/f'{mode}-stages-f{frame:02}.npz',**stage)
            saved=np.load(args.reference/f'flow-f{frame:02}.npy')
            diff=np.linalg.norm(flow-saved,axis=-1)
            results[mode][frame]={'runtime_s_including_jit':elapsed,'max_delta_raw_px':float(diff.max()),'median_delta_raw_px':float(np.median(diff))}
            print(mode,frame,results[mode][frame],flush=True)
    al.align_lvl=original
    (args.output/'results.json').write_text(json.dumps({'reference':str(args.reference),'alignment':meta['config']['alignment'],'results':results},indent=2))

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--folder',type=Path,required=True);p.add_argument('--reference',type=Path,required=True);p.add_argument('--output',type=Path,required=True);p.add_argument('--frames',type=int,nargs='+',default=[1,4,7,21]);run(p.parse_args())
