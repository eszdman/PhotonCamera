"""Burst-specific temporal noise experiment; never changes app calibration.

Fit on sky blocks at raw x=64..768, disjoint from the evaluation sky ROI.
Per-frame block means are removed before temporal variance to reject flicker
and very low-frequency cloud motion. Flat-block screening uses the temporal
mean, not the individual frame variance being fitted.
"""
import json
from pathlib import Path
import numpy as np
import tifffile
from scipy.ndimage import gaussian_filter
from scipy.optimize import nnls

ROOT=Path(__file__).resolve().parent
folder=ROOT/'data/IMG_20261112_112734'
manifest=json.loads((folder/'manifest.json').read_text())
raw=np.stack([(tifffile.imread(folder/e['name']).astype('f4')-64)/959 for e in manifest['frames']])
cfa=np.array([[2,1],[1,0]])
records=[[],[],[]]
for y in range(64,2944,64):
    for x in range(64,768,64):
        for sy in range(2):
            for sx in range(2):
                a=raw[:,y+sy:y+64:2,x+sx:x+64:2].astype('f8')
                mean=a.mean(axis=0)
                guide=gaussian_filter(mean,2)
                gradient=np.hypot(*np.gradient(guide))
                if np.max(gradient)>.001 or mean.min()<.01 or mean.max()>.9: continue
                residual=a-a.mean(axis=(1,2),keepdims=True)
                # Block-mean subtraction removes one of the 1024 sample DOF.
                var=np.var(residual,axis=0,ddof=1).mean()*1024/1023
                records[cfa[sy,sx]].append((float(mean.mean()),float(var)))
noise=[]; report=[]
for c,rows in enumerate(records):
    xy=np.array(rows)
    design=np.column_stack([xy[:,0],np.ones(len(xy))])
    floor=(1/959)**2/12
    s,o=nnls(design,xy[:,1]-floor)[0]; o+=floor
    for _ in range(3):
        relative=xy[:,1]/(s*xy[:,0]+o)
        valid=(relative>.75)&(relative<1.3)
        s,o=nnls(design[valid],xy[valid,1]-floor)[0]; o+=floor
    noise.extend([s,o])
    report.append(dict(channel=c,blocks=len(rows),retained=int(valid.sum()),
        brightness_range=[float(xy[:,0].min()),float(xy[:,0].max())],
        median_variance_ratio=float(np.median(xy[:,1]/(s*xy[:,0]+o)))))
result=dict(noise_profile=noise,fit=report,method=__doc__,training_raw_x=[64,768],
            limitation='One low-ISO burst; empirical calibration is not a camera-wide model')
(ROOT/'outputs/noise-calibration.json').write_text(json.dumps(result,indent=2))
print(json.dumps(result,indent=2))
