"""Plot CFA acceptance from exact phone readbacks, validating the Python combine.

These are reconstructed weights, not a new phone shader. Compare predicted
merged CFA against the captured output before interpreting the maps. The direct
reference fraction excludes the additional base dependence of residual fusion.
"""
import argparse
import json
from pathlib import Path

import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt
import numba
import numpy as np

from synthetic_maze_cpu import OUT, combine, sample, store_half


def inspect(name):
    folder=OUT/(name+'-merge')
    records=json.loads((folder/'records.json').read_text())
    kw,kh=json.loads((folder/'kernel-size.json').read_text())
    k=np.fromfile(folder/'kernels.f32','<f4').reshape(kh,kw,4)
    ox,oy,w,h=records[0]['regions'][0]
    y,x=np.mgrid[:h,:w].astype('f4')
    kernels=sample(k,(x+ox)*.5-.5,(y+oy)*.5-.5)
    support=np.ones((h,w),'f4');retained=np.ones_like(support)
    accepts=[];phase=[];validation=[];candidate_differences=[]
    for r in records:
        prefix=f'f{r["frame"]:02d}-r0'
        def read(kind):return np.fromfile(folder/(prefix+'-'+kind+'.f32'),'<f4').reshape(h,w,4)
        base=read('base');candidate=read('candidate');actual=read('merged')
        predicted,support,weights,phases=combine(base,candidate,kernels,support,r['noise_s'],r['noise_o'])
        predicted=store_half(predicted)
        error=predicted[8:-8,8:-8]-actual[8:-8,8:-8]
        validation.append(dict(frame=r['frame'],rmse=float(np.mean(error**2)**.5),max_abs=float(np.abs(error).max())))
        retained*=1-weights/support
        accepts.append(weights);phase.append(phases);candidate_differences.append(candidate-base)
    accepts=np.stack(accepts);phase=np.stack(phase);differences=np.stack(candidate_differences)
    # Exclude the diagnostic crop boundary from both maps and statistics.
    sl=np.s_[8:-8,8:-8]
    arrays=dict(acceptance=accepts[:,8:-8,8:-8],phase_before_min=phase[:,8:-8,8:-8],
                retained=retained[sl],support=support[sl],candidate_difference=differences[:,8:-8,8:-8])
    np.savez_compressed(OUT/(name+'-weights.npz'),**arrays)
    report=dict(name=name,roi_packed=[ox+8,oy+8,w-16,h-16],validation=validation,
                mean_acceptance=float(arrays['acceptance'].mean()),
                reference_fraction_quantiles=np.quantile(arrays['retained'],[.1,.5,.9,.99]).tolist(),
                accepted_mass_quantiles=np.quantile(arrays['support'],[.1,.5,.9,.99]).tolist(),
                max_applied_green_weight_difference=0.,
                max_pre_min_green_weight_difference=float(np.abs(arrays['phase_before_min'][...,1]-arrays['phase_before_min'][...,2]).max()),
                limitation='Reference fraction is direct mix only; residual candidates also depend on the base. Weights reconstructed from exact phone input readbacks; validation compares with phone merged output.')
    (OUT/(name+'-weights.json')).write_text(json.dumps(report,indent=2)+'\n')
    print(name,'acceptance',report['mean_acceptance'],'RMSE',max(r['rmse'] for r in validation),flush=True)
    return arrays


def plot(names,output,dark=False):
    arrays=[inspect(name) for name in names]
    fig,axes=plt.subplots(len(names),3,figsize=(12,3.6*len(names)),squeeze=False,layout='constrained')
    for row,(name,a) in enumerate(zip(names,arrays)):
        maps=[a['acceptance'].mean(0),a['retained'],a['support']]
        for col,(data,title,vmax) in enumerate(zip(maps,['Mean accepted weight','Direct reference share','Accepted mass'],[1,.4,22])):
            if dark:data=np.rot90(data,-1)
            im=axes[row,col].imshow(data,vmin=0,vmax=vmax,cmap='magma',interpolation='nearest')
            axes[row,col].set_title(name+'\n'+title);axes[row,col].set_axis_off()
            fig.colorbar(im,ax=axes[row,col],shrink=.8)
    fig.savefig(OUT/(output+'.png'),dpi=130);plt.close(fig)
    # One identical scale exposes independent scores before robustWeight's min.
    a=arrays[0];frame=9;maps=[a['phase_before_min'][frame,...,i] for i in range(4)]+[a['acceptance'][frame]]
    fig,axes=plt.subplots(1,5,figsize=(15,3.6),layout='constrained')
    for ax,data,label in zip(axes,maps,['B score','G1 score','G2 score','R score','Applied shared minimum']):
        if dark:data=np.rot90(data,-1)
        im=ax.imshow(data,vmin=0,vmax=1,cmap='magma',interpolation='nearest');ax.set_title(label);ax.set_axis_off()
    fig.colorbar(im,ax=axes,shrink=.7,label='1 = accept; 0 = reject')
    fig.suptitle(names[0]+' — incoming frame 10, before and after shared-min weight')
    fig.savefig(OUT/(output+'-phases.png'),dpi=130);plt.close(fig)


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('names',nargs='+');p.add_argument('--output',required=True);p.add_argument('--dark',action='store_true')
    a=p.parse_args();numba.set_num_threads(8);plot(a.names,a.output,a.dark)
