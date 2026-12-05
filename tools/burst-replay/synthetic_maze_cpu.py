"""Independent NumPy/Numba reproduction of the CFA residual and combine passes.

Uses the phone's recorded motion and KernelNet output to isolate merging from
alignment/inference. No GLSL execution or demosaic is used by the reconstruction.
"""
import argparse
import json
import math
from pathlib import Path

import numba
import numpy as np
import tifffile
from scipy.ndimage import map_coordinates, uniform_filter

ROOT=Path(__file__).resolve().parent
OUT=ROOT/'outputs/synthetic-maze'


def fp16(a):
    return np.asarray(a,dtype='f2').astype('f4')


def store_half(a):
    """Match measured GL image-store round-toward-zero for nonnegative CFA."""
    a=np.asarray(a,dtype='f4')
    half=a.astype('f2');bits=half.view('u2').copy()
    bits[half.astype('f4')>a]-=1
    return bits.view('f2').astype('f4')


def pack(a):
    return np.stack([a[y::2,x::2] for y in range(2) for x in range(2)],-1)


def unpack(a):
    h,w,_=a.shape;out=np.empty((h*2,w*2),'f4')
    for c in range(4):out[c//2::2,c%2::2]=a[...,c]
    return out


def load_source(path):
    with tifffile.TiffFile(path) as f:
        raw=f.asarray().astype('f4');t=f.pages[0].tags
        white=float(np.asarray(t[50717].value).ravel()[0]);black=np.asarray(t[50714].value).ravel()
    for c in range(4):raw[c//2::2,c%2::2]=(raw[c//2::2,c%2::2]-black[c%len(black)])/(white-black[c%len(black)])
    return fp16(np.clip(pack(raw),0,1))


def sample(a,x,y):
    return np.stack([map_coordinates(a[...,c],[y,x],order=1,mode='nearest',prefilter=False)
                     for c in range(a.shape[-1])],-1).astype('f4')


def motion_field(folder,frame,shape):
    m=json.loads((folder/'metadata.json').read_text());aw,ah=m['atlas_size'];gw,gh=m['frame_grid']
    atlas='used.f32' if m.get('override','none')!='none' else 'original.f32'
    a=np.fromfile(folder/atlas,'<f4').reshape(ah,aw,4)
    ox=(frame-1)%m['tiles_x']*gw;oy=(frame-1)//m['tiles_x']*gh
    a=a[oy:oy+gh,ox:ox+gw]
    h,w=shape;d=np.floor(a[...,:2]*[w,h]+.5)+a[...,2:]
    y,x=np.mgrid[:h,:w].astype('f4')
    return sample(d.astype('f4'),(2*x+1)/m['tile_raw']-1,(2*y+1)/m['tile_raw']-1)


def cubic_weights(f):
    f2=f*f;f3=f2*f
    return [-.5*f+f2-.5*f3,1-2.5*f2+1.5*f3,
            .5*f+2*f2-1.5*f3,-.5*f2+.5*f3]


def lanczos_weights(f):
    d=np.arange(-1,3)[:,None,None]-f
    weights=np.where(np.abs(d)<2,np.sinc(d)*np.sinc(d/2),0)
    return weights/weights.sum(0)


def cubic_sample(source,px,py,kernel=cubic_weights):
    ix=np.floor(px).astype('i4');iy=np.floor(py).astype('i4')
    wx=kernel(px-ix);wy=kernel(py-iy)
    value=np.zeros((*px.shape,source.shape[-1]),'f4')
    for j in range(4):
        row=np.zeros_like(value)
        for i in range(4):
            tap=source[np.clip(iy+j-1,0,source.shape[0]-1),np.clip(ix+i-1,0,source.shape[1]-1)]
            row+=tap*wx[i][...,None]
        value+=row*wy[j][...,None]
    return value


def green_sample(source,u,v,kernel=cubic_weights):
    """Cubic on the physical rotated green lattice, not on packed RGBA."""
    iu=np.floor(u).astype('i4');iv=np.floor(v).astype('i4')
    wu=kernel(u-iu);wv=kernel(v-iv);out=np.zeros_like(u,dtype='f4')
    for j in range(4):
        for i in range(4):
            tu=iu+i-1;tv=iv+j-1;rx=tu+tv+1;ry=tu-tv
            qx=np.clip(np.floor_divide(rx,2),0,source.shape[1]-1)
            qy=np.clip(np.floor_divide(ry,2),0,source.shape[0]-1)
            tap=source[qy,qx,np.where(rx%2==1,1,2)]
            out+=tap*wu[i]*wv[j]
    return out


def residual(base,source,motion,ns,no,strength=.5,confidence_mode='current',sampling='bilinear'):
    h,w,_=base.shape;y,x=np.mgrid[:h,:w].astype('f4')
    px=x+motion[...,0];py=y+motion[...,1]
    observation=sample(source,px,py)
    fx=px-np.floor(px);fy=py-np.floor(py)
    sx=fx*(1-fx);sy=fy*(1-fy)
    wx=[sx,1-2*sx,sx];wy=[sy,1-2*sy,sy]
    predicted=np.zeros_like(base);total=np.zeros_like(base);square=np.zeros_like(base)
    p=np.pad(base,((1,1),(1,1),(0,0)),mode='edge')
    for j in range(3):
        row=np.zeros_like(base)
        for i in range(3):
            v=p[j:j+h,i:i+w]
            row+=v*wx[i][...,None];total+=v;square+=v*v
        predicted+=row*wy[j][...,None]
    mean=total/9;variance=np.maximum(square/9-mean*mean,0)
    noise=np.maximum(mean*ns+no,0)
    confidence=np.maximum(variance-noise,0).mean(-1)/np.maximum(variance.mean(-1),1e-10)
    if confidence_mode=='one':confidence[:]=1
    if confidence_mode=='zero':confidence[:]=0
    if sampling in ('cubic','quincunx-cubic','quincunx-lanczos2'):
        kernel=lanczos_weights if sampling=='quincunx-lanczos2' else cubic_weights
        observation=cubic_sample(source,px,py,kernel)
        cx=kernel(fx);cy=kernel(fy)
        nx=[sum(cx[i]*cx[i+d] for i in range(4-d)) for d in range(4)]
        ny=[sum(cy[i]*cy[i+d] for i in range(4-d)) for d in range(4)]
        p=np.pad(base,((3,3),(3,3),(0,0)),mode='edge');predicted=np.zeros_like(base)
        for j in range(-3,4):
            row=np.zeros_like(base)
            for i in range(-3,4):row+=p[j+3:j+3+h,i+3:i+3+w]*nx[abs(i)][...,None]
            predicted+=row*ny[abs(j)][...,None]
        if sampling.startswith('quincunx-'):
            u=x+y+motion[...,0]+motion[...,1]
            v=x-y+motion[...,0]-motion[...,1]
            observation[...,1]=green_sample(source,u,v,kernel)
            observation[...,2]=green_sample(source,u,v-1,kernel)
            gu=kernel(u-np.floor(u));gv=kernel(v-np.floor(v))
            nu=[sum(gu[i]*gu[i+d] for i in range(4-d)) for d in range(4)]
            nv=[sum(gv[i]*gv[i+d] for i in range(4-d)) for d in range(4)]
            predicted[...,1:3]=0
            def weight(du,dv):return nu[abs(du)]*nv[abs(dv)] if abs(du)<=3 and abs(dv)<=3 else 0.
            for j in range(-3,4):
                for i in range(-3,4):
                    tap=p[j+3:j+3+h,i+3:i+3+w]
                    same=weight(i+j,i-j);wg=weight(i+j,i-j-1);wb=weight(i+j,i-j+1)
                    predicted[...,1]+=tap[...,1]*same+tap[...,2]*wg
                    predicted[...,2]+=tap[...,2]*same+tap[...,1]*wb
    candidate=observation+strength*confidence[...,None]*(base-predicted)
    return store_half(np.clip(candidate,0,1)),confidence


@numba.njit(parallel=True,cache=True)
def combine(base,candidate,kernels,support,ns,no,brightness=False,accept_all=False):
    h,w,_=base.shape;out=np.empty_like(base);new_support=np.empty_like(support)
    weights=np.empty((h,w),np.float32)
    phase_weights=np.empty_like(base)
    for y in numba.prange(h):
        for x in range(w):
            mean=np.zeros(4);ma=np.zeros(4);ms=np.zeros(4);me=np.zeros(4)
            z=np.full(4,.001);z2=np.full(4,.001);count=0
            s1=max(kernels[y,x,0],1e-6);s2=max(kernels[y,x,1],1e-6)
            rho=min(max(kernels[y,x,2],-1+1e-6),1-1e-6);det=max(1-rho*rho,1e-6)
            a=1/(s1*s1*det);b=-rho/(s1*s2*det);c=1/(s2*s2*det)
            for i in range(-5,6):
                for j in range(-5,6):
                    xx=x+i;yy=y+j
                    if xx<0 or xx>=w or yy<0 or yy>=h:continue
                    count+=1
                    diff=np.empty(4)
                    for ch in range(4):
                        mean[ch]+=base[yy,xx,ch]
                        diff[ch]=candidate[yy,xx,ch]-base[yy,xx,ch]
                    weight=math.exp(-(c*i*i+2*b*i*j+a*j*j))
                    if brightness:
                        value=(diff[0]+diff[1]+diff[2]+diff[3])*.25
                        for ch in range(4):
                            ma[ch]+=abs(value)*weight;ms[ch]+=value*weight;me[ch]+=value*value*weight
                            z[ch]+=weight;z2[ch]+=weight*weight
                    else:
                        wg=math.exp(-(c*(i-.5)**2+2*b*(i-.5)*(j+.5)+a*(j+.5)**2))
                        wb=math.exp(-(c*(i+.5)**2+2*b*(i+.5)*(j-.5)+a*(j-.5)**2))
                        for ch in range(4):
                            value=diff[ch]
                            ma[ch]+=abs(value)*weight;ms[ch]+=value*weight;me[ch]+=value*value*weight
                            z[ch]+=weight;z2[ch]+=weight*weight
                        ma[1]+=abs(diff[2])*wg;ms[1]+=diff[2]*wg;me[1]+=diff[2]**2*wg;z[1]+=wg;z2[1]+=wg*wg
                        ma[2]+=abs(diff[1])*wb;ms[2]+=diff[1]*wb;me[2]+=diff[1]**2*wb;z[2]+=wb;z2[2]+=wb*wb
            acceptance=1.
            for ch in range(4):
                mu=mean[ch]/count
                if brightness:mu=(mean[0]+mean[1]+mean[2]+mean[3])/(4*count)
                sigma=math.sqrt(max((mu*ns+no)*(.25 if brightness else 1.),1e-10)*(1+1/max(support[y,x],1)))
                inv=math.sqrt(z2[ch])/z[ch]
                ta=(ma[ch]/z[ch]-.7978845608*sigma)/(.6027980*sigma*inv)
                ts=(abs(ms[ch])/z[ch]-.7978845608*sigma*inv)/(.6027980*sigma*inv)
                te=(me[ch]/z[ch]-sigma*sigma)/(1.41421356*sigma*sigma*inv)
                t=max(ta,ts,te,0.)
                phase_weights[y,x,ch]=6.25/(t*t+6.25)
                acceptance=min(acceptance,phase_weights[y,x,ch])
            if accept_all:acceptance=1.
            mass=support[y,x]+acceptance;new_support[y,x]=mass;weights[y,x]=acceptance
            for ch in range(4):out[y,x,ch]=base[y,x,ch]+acceptance/mass*(candidate[y,x,ch]-base[y,x,ch])
    return out,new_support,weights,phase_weights


def run(folder,phone,name,oracle=False,brightness=False,accept_all=False,confidence_mode='current',sampling='bilinear'):
    manifest=json.loads((folder/'manifest.json').read_text());scene=json.loads((folder/'scene.json').read_text())
    ns,no=scene['noise_s'],scene['noise_o'];diag=OUT/(phone+'-merge')
    kw,kh=json.loads((diag/'kernel-size.json').read_text())
    k=np.fromfile(diag/'kernels.f32','<f4').reshape(kh,kw,4)
    base=load_source(folder/manifest['frames'][0]['name']);h,w,_=base.shape
    y,x=np.mgrid[:h,:w].astype('f4');kernels=sample(k,x*.5-.5,y*.5-.5)
    support=np.ones((h,w),'f4');records=json.loads((diag/'records.json').read_text());errors=[]
    for i,entry in enumerate(manifest['frames'][1:],1):
        source=load_source(folder/entry['name'])
        motion=np.broadcast_to(np.array(scene['shifts_raw_xy'][i],dtype='f4')/2,(h,w,2)) if oracle else motion_field(OUT/(phone+'-alignment'),i,(h,w))
        candidate,confidence=residual(base,source,motion,ns,no,confidence_mode=confidence_mode,sampling=sampling)
        merged,support,weights,_=combine(base,candidate,kernels,support,ns*2**-.5,no*2**-.5,brightness,accept_all)
        merged=store_half(merged)
        if not oracle and not brightness and not accept_all and confidence_mode=='current':
            for region,box in enumerate(records[i-1]['regions']):
                ox,oy,rw,rh=box;sl=np.s_[oy+8:oy+rh-8,ox+8:ox+rw-8]
                row={'frame':i,'region':region}
                for kind,pred in [('base',base),('candidate',candidate),('merged',merged)]:
                    actual=np.fromfile(diag/f'f{i:02d}-r{region}-{kind}.f32','<f4').reshape(rh,rw,4)[8:-8,8:-8]
                    row[kind+'_rmse']=float(np.mean((pred[sl]-actual)**2)**.5)
                errors.append(row)
        base=merged
        print(name,i,float(confidence.mean()),float(weights.mean()),flush=True)
    np.save(OUT/(name+'.npy'),unpack(base));np.rint(unpack(base)*65535).astype('<u2').tofile(OUT/(name+'.u16'))
    (OUT/(name+'-validation.json')).write_text(json.dumps(errors,indent=2)+'\n')
    return base


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--folder',type=Path,default=OUT/'input')
    p.add_argument('--phone',default='phone-current');p.add_argument('--name',default='python-current')
    p.add_argument('--oracle',action='store_true');p.add_argument('--brightness',action='store_true')
    p.add_argument('--accept-all',action='store_true');p.add_argument('--confidence',default='current',choices=['current','one','zero'])
    p.add_argument('--sampling',choices=['bilinear','cubic','quincunx-cubic','quincunx-lanczos2'],default='bilinear')
    a=p.parse_args();numba.set_num_threads(8)
    run(a.folder,a.phone,a.name,a.oracle,a.brightness,a.accept_all,a.confidence,a.sampling)
