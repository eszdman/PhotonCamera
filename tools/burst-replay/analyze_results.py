"""Burst-specific descriptive metrics, not ground-truth accuracy scores."""
import json
from pathlib import Path
import numpy as np
from scipy.ndimage import gaussian_filter, sobel
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
from render_comparison import camera_rgb

ROOT=Path(__file__).resolve().parent
OUT=ROOT/'outputs'
names=['single','legacy','accurate','motion','calibrated-m10','calibrated-m05','calibrated','motion-calibrated','motion-direct-calibrated','jamy','jamy-calibrated']
rois=json.loads((OUT/'rois.json').read_text())
results={}
for name in names:
    image=np.rot90(camera_rgb(name),-1)
    metrics={}
    for region,(x,y,x1,y1) in rois.items():
        green=np.asarray(image[y:y1,x:x1,1])
        highpass=green-gaussian_filter(green,1.5)
        metrics[region]=dict(green_highpass_std=float(np.std(highpass)),
            green_mean_gradient=float(np.mean(np.hypot(sobel(green,axis=0),sobel(green,axis=1)))))
    path=OUT/(name+'.json')
    timing=json.loads(path.read_text())['processing_ms'] if path.exists() else None
    results[name]=dict(rois=metrics,phone_processing_ms_single_run=timing)
    print(name, 'sky sigma',metrics['sky']['green_highpass_std'],
          'lettering gradient',metrics['lettering']['green_mean_gradient'])
baseline=results['accurate']['rois']['sky']['green_highpass_std']
for name,row in results.items():
    row['sky_std_ratio_to_current']=row['rois']['sky']['green_highpass_std']/baseline
report=dict(method=__doc__,results=results,rois=rois,
    display='Photon production AMaZE checkpoint on Vulkan; WB before demosaic; identical camera matrix and sRGB transfer; no sharpening/denoising/lens shading in comparison render',
    limitations=['No clean ground truth: gradient is a contrast proxy and can include noise/aliasing.',
        'Jamy-L performs joint demosaic/merge, Photon outputs CFA followed by AMaZE; spatial noise correlation differs.',
        'One low-motion static scene does not establish general ghosting or moving-subject performance.',
        'CPU port validated against CUDA simulator, not physical NVIDIA hardware. Runtime is not cross-device comparable.',
        'Noise calibration comes from this burst only; it is not enabled in the app.'])
(OUT/'comparison-metrics.json').write_text(json.dumps(report,indent=2))
fig,ax=plt.subplots(figsize=(9,5.5),layout='constrained')
labels={'single':'Single frame + AMaZE','accurate':'Photon current',
        'calibrated-m10':'Photon measured noise, strength -1',
        'calibrated-m05':'Photon measured noise, strength -0.5',
        'calibrated':'Photon measured noise, strength 0',
        'jamy':'Jamy-L saved noise','jamy-calibrated':'Jamy-L measured noise'}
ref_gradient=results['single']['rois']['lettering']['green_mean_gradient']
for i,(name,label) in enumerate(labels.items()):
    row=results[name]['rois']; x=row['sky']['green_highpass_std']*1000
    y=row['lettering']['green_mean_gradient']/ref_gradient*100
    ax.scatter(x,y,s=65)
    ax.annotate(label,(x,y),xytext=(8,8 if i%2==0 else -16),textcoords='offset points',fontsize=9)
ax.set(xlabel='Sky green high-pass standard deviation × 1000 (lower = smoother)',
       ylabel='Lettering-region gradient / single frame (%)',
       title='Burst 734: measured noise–contrast tradeoff\nContrast is not a ground-truth detail score')
ax.set_xlim(.35,3.6);ax.set_ylim(83,103);ax.grid(alpha=.2)
fig.savefig(OUT/'noise-detail-tradeoff.png',dpi=150)
