"""Compare duplicate DNG noise profiles with detrended temporal patch variance.

This is a local diagnostic, not a camera-wide calibration. Use a stationary
flat patch away from edges; residual scene motion can still inflate variance.
"""
import argparse
import json
from pathlib import Path
import numpy as np
import tifffile


def inspect(folder, box, output):
    manifest=json.loads((folder/'manifest.json').read_text());frames=manifest['frames']
    profiles=[];patches=[];x,y,w,h=box
    assert x%2==y%2==w%2==h%2==0
    for frame in frames:
        with tifffile.TiffFile(folder/frame['name']) as tf:
            profiles.append([list(t.value) for t in tf.pages[0].tags.values() if t.code==51041])
            p=tf.asarray()[y:y+h,x:x+w].astype('f8')
        assert p.shape==(h,w)
        exif=frame['exif'];black=np.fromstring(exif['BlackLevel'],sep=' ')
        for sy in range(2):
            for sx in range(2):
                b=black[(sy*2+sx)%len(black)]
                p[sy::2,sx::2]=(p[sy::2,sx::2]-b)/(exif['WhiteLevel']-b)/frame['layer']
        patches.append(p)
    assert all(p==profiles[0] for p in profiles),'Noise profiles vary across frames'
    raw=np.stack(patches);cfa=np.fromstring(frames[0]['exif']['CFAPattern2'],sep=' ',dtype=int)
    yy,xx=np.mgrid[:h//2,:w//2]
    design=np.stack([np.ones_like(xx),xx-xx.mean(),yy-yy.mean()],-1).reshape(-1,3)
    pinv=np.linalg.pinv(design);results=[]
    for sy in range(2):
        for sx in range(2):
            a=raw[:,sy::2,sx::2].reshape(len(frames),-1);mean=float(a.mean())
            residual=a-(a@pinv.T)@design.T
            variance=float(residual.var(axis=0,ddof=1).mean()*a.shape[1]/(a.shape[1]-3))
            ch=int(cfa[sy*2+sx]);expected=[p[ch*2]*mean+p[ch*2+1] for p in profiles[0]]
            results.append(dict(site=[sy,sx],channel=ch,mean=mean,temporal_variance=variance,
                predicted_variances=expected,variance_ratios=[variance/v for v in expected]))
    result=dict(method=__doc__,frame_count=len(frames),raw_box=box,profiles=profiles[0],sites=results)
    output.write_text(json.dumps(result,indent=2));print(json.dumps(result,indent=2))


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('folder',type=Path);p.add_argument('--box',type=int,nargs=4,required=True)
    p.add_argument('--output',type=Path,required=True);a=p.parse_args();inspect(a.folder,a.box,a.output)
