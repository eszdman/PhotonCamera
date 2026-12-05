"""Render an arbitrary replay burst with Photon AMaZE and a shared display transform.

ROIs are selected on the single-frame overview and supplied as a JSON file in
oriented full-resolution coordinates. No sharpening, denoising or gain maps.
"""
import argparse
import hashlib
import json
from pathlib import Path
import numpy as np
import tifffile
from PIL import Image, ImageDraw
from scipy.ndimage import gaussian_filter, sobel
from amaze_preview import demosaic, SHADERS


def orient(a, orientation):
    return {1:lambda:a,2:lambda:a[:,::-1],3:lambda:a[::-1,::-1],
            4:lambda:a[::-1],5:lambda:np.swapaxes(a,0,1),6:lambda:np.rot90(a,-1),
            7:lambda:np.swapaxes(a,0,1)[::-1,::-1],8:lambda:np.rot90(a,1)}[orientation]()


class Comparison:
    def __init__(self, folder, output, ev=0):
        self.folder=Path(folder);self.output=Path(output);self.output.mkdir(parents=True,exist_ok=True)
        self.manifest=json.loads((self.folder/'manifest.json').read_text())
        self.ref=self.manifest['frames'][0];self.exif=self.ref['exif'];self.ev=ev
        self.neutral=np.fromstring(self.exif['AsShotNeutral'],sep=' ')
        self.cfa=tuple(np.fromstring(self.exif['CFAPattern2'],sep=' ',dtype=int))
        self.shape=(self.ref['height'],self.ref['width'])
        xyz2cam=np.fromstring(self.exif['ColorMatrix1'],sep=' ').reshape(3,3)
        srgb2xyz=np.array([[.4124564,.3575761,.1804375],[.2126729,.7151522,.072175],[.0193339,.119192,.9503041]])
        m=xyz2cam@srgb2xyz;m/=m.sum(axis=1)[:,None];self.matrix=np.linalg.inv(m).astype('f4')
        # Invalidate caches when either the data, camera metadata or shader chain changes.
        shader_bytes=b''.join(p.read_bytes() for p in sorted((SHADERS/'amaze').glob('*.glsl')))
        shader_bytes+=(SHADERS/'utils/import_amaze.glsl').read_bytes()
        shader_bytes+=Path(__file__).with_name('amaze_preview.py').read_bytes()
        self.render_key=hashlib.sha256(shader_bytes+json.dumps(self.exif,sort_keys=True).encode()+Path(__file__).read_bytes()).hexdigest()

    def camera_rgb(self,name):
        if name.startswith('jamy'):
            return np.load(self.output/name/'linear-camera-rgb.npy',mmap_mode='r')
        source=self.folder/self.ref['name'] if name=='single' else self.output/(name+'.u16')
        cache=self.output/(name+'-amaze-camera-rgb.npy');keyfile=cache.with_suffix('.json')
        key={'render':self.render_key,'source_sha256':hashlib.sha256(source.read_bytes()).hexdigest()}
        if cache.exists() and keyfile.exists() and json.loads(keyfile.read_text())==key:
            return np.load(cache,mmap_mode='r')
        if name=='single':
            raw=tifffile.imread(source).astype('f4')
            black=np.fromstring(self.exif['BlackLevel'],sep=' ')
            for y in range(2):
                for x in range(2):
                    b=black[(2*y+x)%len(black)]
                    raw[y::2,x::2]=(raw[y::2,x::2]-b)/(float(self.exif['WhiteLevel'])-b)
        else:raw=np.fromfile(source,'<u2').reshape(self.shape).astype('f4')/65535
        rgb=demosaic(raw,self.neutral,self.cfa)
        np.save(cache,rgb);keyfile.write_text(json.dumps(key,indent=2))
        return rgb

    def display(self,rgb):
        out=np.einsum('ij,hwj->hwi',self.matrix,rgb/self.neutral)*2**self.ev
        out=np.clip(out,0,1)
        return np.rint(np.where(out<=.0031308,out*12.92,1.055*out**(1/2.4)-.055)*255).astype('u1')

    def render(self,names,rois=None,prefix='compare'):
        images={};metrics={}
        for name in names:
            rgb=orient(self.camera_rgb(name),int(self.exif['Orientation']));images[name]=rgb
            Image.fromarray(self.display(rgb[::4,::4])).save(self.output/(name+'-overview.jpg'),quality=95)
            metrics[name]={}
            for region,(x,y,x1,y1) in (rois or {}).items():
                g=np.asarray(rgb[y:y1,x:x1,1]);assert g.shape==(y1-y,x1-x)
                metrics[name][region]={'green_highpass_std':float(np.std(g-gaussian_filter(g,1.5))),
                    'green_mean_gradient':float(np.mean(np.hypot(sobel(g,axis=0),sobel(g,axis=1))))}
        for region,(x,y,x1,y1) in (rois or {}).items():
            w,h=x1-x,y1-y;sheet=Image.new('RGB',(w*len(names),h+32),'#222222');draw=ImageDraw.Draw(sheet)
            for i,name in enumerate(names):
                label=name.replace('tester095726-','Photon ')
                draw.text((i*w+8,9),label,fill='white')
                sheet.paste(Image.fromarray(self.display(images[name][y:y1,x:x1])),(i*w,32))
            sheet.save(self.output/(prefix+'-'+region+'.png'))
        if rois:
            (self.output/(prefix+'-metrics.json')).write_text(json.dumps({
                'reference':self.ref['name'],'display_ev':self.ev,'rois':rois,'metrics':metrics,
                'method':'Photon production AMaZE on EGL; WB before demosaic; common camera matrix/sRGB transform; no sharpening, denoise or lens shading',
                'limits':'Descriptive metrics without clean ground truth. Gradient includes noise and aliasing. Textured regions are not noise measurements.'},indent=2))


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('folder',type=Path);p.add_argument('output',type=Path)
    p.add_argument('names',nargs='+');p.add_argument('--rois',type=Path);p.add_argument('--ev',type=float,default=0)
    p.add_argument('--prefix',default='compare')
    a=p.parse_args();Comparison(a.folder,a.output,a.ev).render(a.names,json.loads(a.rois.read_text()) if a.rois else None,a.prefix)
