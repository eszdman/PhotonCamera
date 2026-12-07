"""Identical linear-camera-to-sRGB display transform; no sharpening/denoise."""
import json
from pathlib import Path
import numpy as np
import tifffile
from PIL import Image, ImageDraw
from amaze_preview import demosaic, replay_binary

ROOT=Path(__file__).resolve().parent
OUT=ROOT/'outputs'
INPUT=ROOT/'data/IMG_20261112_112734'
EXIF=json.loads((INPUT/'manifest.json').read_text())['frames'][0]['exif']


def camera_rgb(name):
    cache=OUT/(name+'-amaze-camera-rgb.npy')
    rawfile=OUT/(name+'.u16')
    if name.startswith('jamy'):
        return np.load(OUT/('jamy-native' if name=='jamy' else name)/'linear-camera-rgb.npy',mmap_mode='r')
    renderer_time = max(replay_binary().stat().st_mtime, Path(__file__).with_name('amaze_preview.py').stat().st_mtime)
    if cache.exists() and cache.stat().st_mtime > max(renderer_time, rawfile.stat().st_mtime if rawfile.exists() else 0):
        return np.load(cache,mmap_mode='r')
    if name=='single': raw=(tifffile.imread(INPUT/'IMG_20261112_112734_f00.dng').astype('f4')-64)/959
    elif name=='captured': raw=tifffile.imread(INPUT/'IMG_20261112_112734.dng').astype('f4')/65535
    else: raw=np.fromfile(OUT/(name+'.u16'),'<u2').reshape(3072,4096).astype('f4')/65535
    rgb=demosaic(raw,np.fromstring(EXIF['AsShotNeutral'],sep=' '))
    np.save(cache,rgb)
    return rgb


def display(rgb):
    xyz2cam=np.fromstring(EXIF['ColorMatrix1'],sep=' ').reshape(3,3)
    srgb2xyz=np.array([[.4124564,.3575761,.1804375],[.2126729,.7151522,.072175],[.0193339,.119192,.9503041]])
    m=xyz2cam@srgb2xyz; m/=m.sum(axis=1)[:,None]; m=np.linalg.inv(m).astype('f4')
    wb=1/np.fromstring(EXIF['AsShotNeutral'],sep=' ').astype('f4')
    out=np.einsum('ij,hwj->hwi',m,rgb*wb)
    out=np.clip(out,0,1)
    out=np.where(out<=.0031308,out*12.92,1.055*out**(1/2.4)-.055)
    return np.rint(out*255).astype('u1')


def render(names, prefix='compare'):
    oriented={}
    for name in names:
        rgb=camera_rgb(name)
        # DNG orientation 6, clockwise 90 degrees.
        im=np.rot90(rgb,-1)
        overview=Image.fromarray(display(im[::4,::4])); overview.save(OUT/(name+'-overview.jpg'),quality=95)
        oriented[name]=im
    # Fixed scene locations chosen on the original JPEG before evaluating variants.
    rois={'lettering':(1590,1910,2040,2150), 'roof':(590,2450,1040,2690),
          'branches':(1190,2190,1640,2430), 'sky':(1000,900,1450,1140),
          'windows':(1610,2990,2060,3230)}
    (OUT/'rois.json').write_text(json.dumps(rois,indent=2))
    for title,box in rois.items():
        width=box[2]-box[0]; height=box[3]-box[1]
        sheet=Image.new('RGB',(width*len(names),height+32),'#222222'); draw=ImageDraw.Draw(sheet)
        for i,name in enumerate(names):
            draw.text((i*width+8,9),name,fill='white')
            x,y,x1,y1=box
            sheet.paste(Image.fromarray(display(oriented[name][y:y1,x:x1])),(i*width,32))
        sheet.save(OUT/(prefix+'-'+title+'.png'))
    return rois


if __name__=='__main__':
    import argparse
    p=argparse.ArgumentParser()
    p.add_argument('names',nargs='*',default=['single','legacy','accurate','jamy'])
    p.add_argument('--prefix',default='compare')
    a=p.parse_args()
    render(a.names,a.prefix)
