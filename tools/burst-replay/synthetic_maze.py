"""Physical CFA burst with known continuous scene, motion and shot/read noise.

The input is generated analytically, without resampling a reference raster.
Used by the real Android BurstReplayTest before Python merge ablations.
"""
import argparse
import hashlib
import json
from fractions import Fraction
from pathlib import Path

import numpy as np
import tifffile

ROOT = Path(__file__).resolve().parent
OUT = ROOT / 'outputs/synthetic-maze'
NEUTRAL = np.array([0.515625, 1., 0.6201171875])
CFA = (2, 1, 1, 0)
S, O = .0025434745475649834, .00004682289727497846
BLACK, WHITE = 64, 1023


def scene(x, y, mode='original', neutral=NEUTRAL):
    """Linear camera RGB; all channels observe the same physical coordinates."""
    if mode == 'gradients':
        # Continuous shaded surface, with nonzero slopes and curved isophotes.
        dome=np.exp(-((x-470)**2/(2*310**2)+(y-540)**2/(2*260**2)))
        g=.012+.041*dome+.012*x/1024+.004*np.sin(2*np.pi*(x+0.35*y)/490)
        tint=.32*np.tanh((x-480)/220)
        # Small detail patch supplies a high-SNR alignment anchor and a detail control.
        patch=np.exp(-((x-850)**2+(y-170)**2)/(2*95**2))
        g+=patch*(.018+.009*np.sin(2*np.pi*(.085*x+.024*y)))
        return np.stack([g*(1+tint),g,g*(1-.65*tint)],-1)*neutral
    # Smooth transitions avoid introducing discontinuities at test patch borders.
    tx = .5 + .5*np.tanh((x-512)/14)
    ty = .5 + .5*np.tanh((y-512)/14)
    flat = .055 + .002*np.sin(2*np.pi*x/400)*np.cos(2*np.pi*y/340)
    fine = .085 + .018*np.sin(2*np.pi*(.17*x+.03*y)) + .012*np.cos(2*np.pi*(.04*x+.12*y))
    weak = .055 + .003*np.sin(2*np.pi*(.027*x+.011*y)) + .002*np.cos(2*np.pi*(.013*x-.023*y))
    edge = .045 + .10*(.5+.5*np.tanh((x-740+.22*(y-740))/.8))
    detail = .004*np.sin(2*np.pi*(.08*x+.035*y))
    g = (1-ty)*((1-tx)*flat+tx*fine) + ty*((1-tx)*weak+tx*(edge+detail))
    chroma = tx*ty*.006*np.tanh((y-780)/2)
    return np.stack([g+chroma, g, g-chroma], -1)*neutral


def mosaic(rgb):
    raw = np.empty(rgb.shape[:2], 'f4')
    for y in range(2):
        for x in range(2):
            raw[y::2, x::2] = rgb[y::2, x::2, CFA[2*y+x]]
    return raw


def write_input(path, pixels, description, black=BLACK, white=WHITE, noise_model=True,
                neutral=NEUTRAL):
    # Minimal DNG metadata with the phone's camera calibration, no stale crop or gain map.
    source = ROOT/'data/IMG_20261113_130552/IMG_20261113_130552_f00.dng'
    with tifffile.TiffFile(source) as f:
        tags = {t.code:t for t in f.pages[0].tags.values()}
        extras = [(code,int(tags[code].dtype),tags[code].count,tags[code].value,False)
                  for code in [50721,50722,50778,50779] if code in tags]
    h,w = pixels.shape
    ratios=[Fraction(float(v)).limit_denominator(1048576) for v in neutral]
    neutral_tag=tuple(v for q in ratios for v in (q.numerator,q.denominator))
    extras += [(50728,5,3,neutral_tag,False),
               (274,3,1,1,False), (50706,1,4,b'\x01\x04\x00\x00',False),
               (50707,1,4,b'\x01\x03\x00\x00',False),
               (50708,2,0,'Photon Synthetic CFA',False),
               (33421,3,2,(2,2),False), (33422,1,4,bytes(CFA),False),
               (50713,3,2,(2,2),False), (50714,3,4,(black,)*4,False),
               (50717,4,1,white,False), (50829,4,4,(0,0,h,w),False)]
    if noise_model:
        extras.append((51041,12,6,(S,O)*3,False))
    tifffile.imwrite(path,pixels,photometric=32803,metadata=None,
                     description=description,software='Photon synthetic maze test',
                     compression=None,extratags=extras)


def generate(folder, seed=6817, frames=22, size=1024, mode='original', neutral=NEUTRAL,
             texture_sigma=0., texture_frequency=.24, texture_bandwidth=.115):
    folder.mkdir(parents=True,exist_ok=True)
    yy,xx = np.mgrid[:size,:size]
    fy=np.fft.fftfreq(size)[:,None];fx=np.fft.fftfreq(size)[None,:]
    spectrum=None
    if texture_sigma:
        # Continuous random Fourier texture. Translation changes Fourier phase,
        # independently of the interpolation methods in the pipeline under test.
        radius=np.hypot(fx,fy)
        band=np.exp(-((radius-texture_frequency)/texture_bandwidth)**4)
        spectrum=np.fft.fft2(np.random.default_rng(219).normal(size=(size,size)))*band
        spectrum*=texture_sigma/np.fft.ifft2(spectrum).real.std()
    def observed_scene(dx,dy):
        rgb=scene(xx-dx,yy-dy,mode,neutral)
        if spectrum is not None:
            detail=np.fft.ifft2(spectrum*np.exp(-2j*np.pi*(fx*dx+fy*dy))).real
            rgb=np.maximum(rgb+detail[...,None]*neutral,0.0001)
        return mosaic(rgb)
    truth = observed_scene(0,0)
    np.save(folder/'truth.npy',truth)
    write_input(folder/'truth.dng',np.rint(truth*65535).astype('<u2'),
                'Analytic noise-free CFA reference',0,65535,False,neutral)
    rng=np.random.default_rng(seed)
    shifts=np.concatenate([np.zeros((1,2)),rng.uniform(-3,3,(frames-1,2))])
    entries=[]
    source_manifest=json.loads((ROOT/'data/IMG_20261113_130552/manifest.json').read_text())
    for i,(dx,dy) in enumerate(shifts):
        expected=observed_scene(dx,dy)
        # Poisson electrons scaled into normalized sensor units + Gaussian read noise.
        noisy=rng.poisson(expected/S)*S+rng.normal(0,np.sqrt(O),expected.shape)
        raw=np.rint(np.clip(noisy*(WHITE-BLACK)+BLACK,0,WHITE)).astype('<u2')
        name=f'synthetic_f{i:02d}.dng'; path=folder/name
        write_input(path,raw,f'Analytic synthetic; seed={seed}; timestamp={i*100000000}; layerMpy=1.0',
                    neutral=neutral)
        exif=dict(source_manifest['frames'][0]['exif'])
        exif.update(BlackLevel=' '.join([str(BLACK)]*4),WhiteLevel=WHITE,
                    NoiseProfile=' '.join(map(str,(S,O)*3)),Orientation=1,
                    ActiveArea=f'0 0 {size} {size}',ImageWidth=size,ImageHeight=size,
                    AsShotNeutral=' '.join(map(str,neutral)))
        entries.append(dict(name=name,width=size,height=size,timestamp=i*100000000,layer=1.,
                            sha256=hashlib.sha256(path.read_bytes()).hexdigest(),
                            pixel_sha256=hashlib.sha256(raw.tobytes()).hexdigest(),exif=exif))
    (folder/'manifest.json').write_text(json.dumps(dict(schema=1,reference=entries[0]['name'],
        order='Known frame order; frame zero is the reference',frames=entries),indent=2)+'\n')
    (folder/'noise.json').write_text(json.dumps({'noise_profile':[S,O]*3})+'\n')
    (folder/'scene.json').write_text(json.dumps(dict(seed=seed,size=size,frames=frames,
        scene=mode,neutral=list(neutral),texture_sigma=texture_sigma,
        texture_frequency=texture_frequency,texture_bandwidth=texture_bandwidth,
        shifts_raw_xy=shifts.tolist(),noise_s=S,noise_o=O,
        rois_xywh={'flat':[96,96,256,256],'weak':[96,608,256,256],
                  'fine':[608,96,256,256],'edge':[640,608,256,256]}),indent=2)+'\n')
    print(folder,flush=True)


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--folder',type=Path,default=OUT/'input')
    p.add_argument('--seed',type=int,default=6817)
    p.add_argument('--scene',choices=['original','gradients'],default='original')
    p.add_argument('--neutral',type=float,nargs=3,default=NEUTRAL)
    p.add_argument('--texture-sigma',type=float,default=0.)
    p.add_argument('--texture-frequency',type=float,default=.24)
    p.add_argument('--texture-bandwidth',type=float,default=.115)
    args=p.parse_args();generate(args.folder,args.seed,mode=args.scene,neutral=np.array(args.neutral),
                               texture_sigma=args.texture_sigma,texture_frequency=args.texture_frequency,
                               texture_bandwidth=args.texture_bandwidth)
