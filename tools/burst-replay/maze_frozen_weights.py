"""Real-crop sampling ablation with identical recorded shared-min weights."""
import json
import numpy as np
from synthetic_maze_cpu import ROOT, OUT, load_source, residual, sample, store_half, unpack


def run():
    name='dark-weight-separate';folder=ROOT/'data/IMG_20261113_130552'
    manifest=json.loads((folder/'manifest.json').read_text())
    diag=OUT/(name+'-merge');records=json.loads((diag/'records.json').read_text())
    ox,oy,w,h=records[0]['regions'][0]
    first=np.fromfile(diag/'f01-r0-base.f32','<f4').reshape(h,w,4)
    images={k:first.copy() for k in ['bilinear','quincunx-cubic']}
    accepted=np.load(OUT/(name+'-weights.npz'))['acceptance'];support=np.ones((h,w),'f4')
    am=json.loads((OUT/(name+'-alignment/metadata.json')).read_text())
    aw,ah=am['atlas_size'];gw,gh=am['frame_grid'];tiles=am['tiles_x']
    atlas=np.fromfile(OUT/(name+'-alignment/original.f32'),'<f4').reshape(ah,aw,4)
    y,x=np.mgrid[:h,:w].astype('f4');ns,no=records[0]['noise_s']*2**.5,records[0]['noise_o']*2**.5
    for frame,entry in enumerate(manifest['frames'][1:],1):
        source=load_source(folder/entry['name'])
        ax=(frame-1)%tiles*gw;ay=(frame-1)//tiles*gh
        field=atlas[ay:ay+gh,ax:ax+gw]
        d=np.floor(field[...,:2]*[2048,1536]+.5)+field[...,2:]
        motion=sample(d.astype('f4'),(2*(x+ox)+1)/am['tile_raw']-1,(2*(y+oy)+1)/am['tile_raw']-1)
        motion+=np.array([ox,oy],dtype='f4')
        weights=np.pad(accepted[frame-1],8,mode='edge');support+=weights
        for kind in images:
            candidate,_=residual(images[kind],source,motion,ns,no,sampling=kind)
            images[kind]=store_half(images[kind]+weights[...,None]/support[...,None]*(candidate-images[kind]))
        print('frozen weights',frame,flush=True)
    actual=np.fromfile(diag/'f21-r0-merged.f32','<f4').reshape(h,w,4)
    error=images['bilinear'][16:-16,16:-16]-actual[16:-16,16:-16]
    validation=dict(baseline_crop_rmse=float(np.mean(error**2)**.5),
                    note='Frozen weights from separate-green native run. ROI edges approximate; original source DNGs precede temporal hot-pixel correction.')
    for kind,image in images.items():
        np.save(OUT/('frozen-'+kind+'.npy'),unpack(image))
        # Put only the reliable crop interior into the native CFA for AMaZE rendering.
        full=np.fromfile(OUT/(name+'.u16'),'<u2').reshape(3072,4096).copy()
        full[2*(oy+16):2*(oy+h-16),2*(ox+16):2*(ox+w-16)]=np.rint(unpack(image[16:-16,16:-16])*65535).astype('<u2')
        full.tofile(OUT/('frozen-'+kind+'.u16'))
    (OUT/'frozen-validation.json').write_text(json.dumps(validation,indent=2)+'\n')
    print(validation,flush=True)


if __name__=='__main__':run()
