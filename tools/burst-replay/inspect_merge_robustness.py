"""Reproduce robust weights from instrumented phone ROIs using production GLSL.

The input contains exact per-frame base/candidate/merged textures, KernelNet
parameters and noise/weight uniforms. Only interior ROI boundaries are used;
region 0 includes the real right sensor edge. Diagnostics never change capture.
"""
import argparse,json
from pathlib import Path
import moderngl
import numpy as np
import matplotlib
matplotlib.use('Agg')
import matplotlib.pyplot as plt

ROOT=Path(__file__).resolve().parents[1]
SHADER=ROOT.parent/'app/src/main/cpp/shaders/shared/shaders/merge/mergeCombineWeight1.glsl'

class Combine:
    def __init__(self,ctx,kernels,code=None,diagnostic=False,robust=False):
        self.ctx=ctx
        self.robust=robust;self.support=None;self.origin=None
        if code is None:
            path = SHADER.with_name('mergeCombineWeight1Residual.glsl') if robust else SHADER
            code = path.read_text()
        elif robust:  # Historical single-source shaders used by comparison tests.
            code = code.replace('#define RESIDUAL_ROBUSTNESS 0', '#define RESIDUAL_ROBUSTNESS 1')
        code=code.replace('#define LAYOUT //','#define LAYOUT layout(local_size_x=8,local_size_y=8) in;')
        code=code.replace('vec2(xy) / vec2(2.0', 'vec2(xy+roiOrigin) / vec2(2.0')
        if diagnostic:
            diagnostic_output='imageStore(outTexture, xy, vec4(comb.x, max(max(tAbs.x,tAbs.y),max(tAbs.z,tAbs.w)), max(max(tSigned.x,tSigned.y),max(tSigned.z,tSigned.w)), max(max(tEnergy.x,tEnergy.y),max(tEnergy.z,tEnergy.w))));'
            for output in ('imageStore(outTexture, xy, mix(base, diff, weight * comb));','imageStore(outTexture,xy,mix(base,diff,comb/updated));'):
                code=code.replace(output,diagnostic_output)
        # CFA validity is in sensor coordinates, not the diagnostic ROI.
        code=code.replace('vec2(2*p-cfaShift)','vec2(2*(p+roiOrigin)-cfaShift)')
        code=code.replace('xy-ivec2(5),cfaShift','xy+roiOrigin-ivec2(5),cfaShift').replace('xy+ivec2(5),rawHalf','xy+roiOrigin+ivec2(5),rawHalf')
        # The test ROI itself still needs loads bounded at its artificial edges.
        code=code.replace('bool fullWindow =','bool fullWindow = all(greaterThanEqual(xy,ivec2(5))) && all(lessThan(xy+ivec2(5),size)) &&')
        self.program=ctx.compute_shader('#version 430\nuniform ivec2 roiOrigin;\n'+code)
        kh,kw,_=kernels.shape
        self.kernel=ctx.texture((kw,kh),4,kernels.astype('f2').tobytes(),dtype='f2')
        self.kernel.filter=(moderngl.LINEAR,moderngl.LINEAR);self.kernel.repeat_x=False;self.kernel.repeat_y=False
    def run(self,base,candidate,origin,weight,ns,no):
        h,w,_=base.shape
        if self.robust:
            first=self.origin!=origin or weight==.5
            if self.support is None or self.support.size!=(w,h):
                if self.support is not None:self.support.release()
                self.support=self.ctx.texture((w,h),1,dtype='f4')
            self.origin=origin;self.support.bind_to_image(3,read=True,write=True)
            self.program['supportInitialized'].value=not first
            self.program['rawHalf'].value=(2048,1536);self.program['cfaShift'].value=(0,0)
        textures=[self.ctx.texture((w,h),4,a.astype('f2').tobytes(),dtype='f2') for a in (base,candidate)]
        textures.append(self.ctx.texture((w,h),4,dtype='f2'))
        for i,t in enumerate(textures):t.bind_to_image(i,read=i<2,write=i==2)
        self.kernel.use(0)
        for k,v in dict(roiOrigin=origin,kernelsMap=0,weight=weight,noiseS=ns,noiseO=no,exposure=1).items():
            if k in self.program:self.program[k].value=v
        self.program.run((w+7)//8,(h+7)//8);self.ctx.memory_barrier()
        result=np.frombuffer(textures[-1].read(),'f2').astype('f4').reshape(h,w,4)
        for t in textures:t.release()
        return result


def inspect(folder,output,robust=False):
    records=json.loads((folder/'records.json').read_text());kw,kh=json.loads((folder/'kernel-size.json').read_text())
    kernels=np.fromfile(folder/'kernels.f32','<f4').reshape(kh,kw,4)
    ctx=moderngl.create_standalone_context(require=430,backend='egl'); normal=Combine(ctx,kernels,robust=robust);diagnostic=Combine(ctx,kernels,diagnostic=True,robust=robust)
    results=[];maps=[]
    for region in range(3):
        ox,oy,w,h=records[0]['regions'][region];retained=np.ones((h,w),'f4');mass=np.ones_like(retained);variance=np.ones_like(retained)
        weights=[];test_stats=[];errors=[]
        valid=np.s_[8:-8,8:] if region==0 else np.s_[8:-8,8:-8]
        for r in records:
            prefix=f'f{r["frame"]:02d}-r{region}'
            base=np.fromfile(folder/(prefix+'-base.f32'),'<f4').reshape(h,w,4)
            candidate=np.fromfile(folder/(prefix+'-candidate.f32'),'<f4').reshape(h,w,4)
            actual=np.fromfile(folder/(prefix+'-merged.f32'),'<f4').reshape(h,w,4)
            args=(base,candidate,(ox,oy),r['weight'],r['noise_s'],r['noise_o'])
            predicted=normal.run(*args); stats=diagnostic.run(*args)
            errors.append(float(np.max(np.abs(predicted[valid]-actual[valid]))))
            accept=stats[...,0];mass+=accept;alpha=accept/mass if robust else accept*r['weight'];retained*=1-alpha;variance=(1-alpha)**2*variance+alpha**2
            weights.append(accept);test_stats.append(stats)
        stats=np.stack(test_stats);avg=np.mean(weights,axis=0);eff=1/variance
        def q(a):return dict(zip(['p01','p10','median','p90','p99'],map(float,np.quantile(a,[.01,.1,.5,.9,.99]))))
        region_result={'region':region,'origin':[ox,oy],'phone_reproduction_max_abs':max(errors),'acceptance':q(avg[valid]),'sum_accepted_weight':q(mass[valid]),'reference_fraction':q(retained[valid]),'effective_count_independent_equal_variance_approx':q(eff[valid]),'negative_all_stats_fraction':float(np.mean(np.max(stats[...,1:][(slice(None),)+valid],axis=-1)<0))}
        if region==0:
            region_result['user_point']={'local_packed_xy':[124,108],'acceptance_each_frame':[float(a[108,124]) for a in weights],'reference_fraction':float(retained[108,124]),'effective_count_approx':float(eff[108,124]),'stats':stats[:,108,124].tolist()}
        results.append(region_result);maps.append((avg,retained,eff))
        np.savez_compressed(output/f'region{region}-maps.npz',acceptance=avg,reference_fraction=retained,effective_count=eff,per_frame_stats=stats)
    fig,axes=plt.subplots(3,3,figsize=(12,9),layout='constrained')
    for region,(avg,retained,eff) in enumerate(maps):
        for col,(data,title,vmax) in enumerate(zip((avg,retained,eff),('Mean acceptance','Original-frame fraction','Effective frames (approx.)'),(1,1,25))):
            im=axes[region,col].imshow(np.rot90(data,-1),vmin=0,vmax=vmax,cmap='magma');axes[region,col].set_title(f'ROI {region}: {title}');fig.colorbar(im,ax=axes[region,col],shrink=.7)
    fig.savefig(output/'weight-maps.png',dpi=130)
    report={'method':__doc__,'accepted_weight_normalization':robust,'limits':'Effective counts and original-frame fractions approximate mix weights only; residual candidates also depend on the base and have correlated noise. Artificial ROI boundaries are excluded, but the real sensor boundary is included.','regions':results};(output/'diagnosis.json').write_text(json.dumps(report,indent=2)+'\n')
    print(json.dumps(results,indent=2))

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('folder',type=Path);p.add_argument('output',type=Path);p.add_argument('--robust',action='store_true');a=p.parse_args();a.output.mkdir(parents=True,exist_ok=True);inspect(a.folder,a.output,a.robust)
