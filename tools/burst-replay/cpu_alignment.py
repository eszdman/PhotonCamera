"""CPU block-collective equivalents for the pinned Jamy-L alignment.

ICA 8/16 use the same binary tree; L1 16/32 use warp trees then serial
warp sums. Larger tiles are intentionally rejected until validated.
"""
import numpy as np
from numba import njit, prange


@njit(inline='always')
def tree_sum(a, count):
    half = count//2
    while half:
        for i in range(half): a[i] += a[i+half]
        half //= 2
    return a[0]


@njit(inline='always')
def warp_sum(a, count):
    total = np.float32(0)
    for start in range(0,count,32):
        half=16
        while half:
            for i in range(half): a[start+i]+=a[start+i+half]
            half//=2
        total+=a[start]
    return total


@njit(parallel=True, cache=True)
def l1(ref, moving, flow, ts, radius):
    ny,nx,_=flow.shape
    h,w=moving.shape
    for p in prange(ny*nx):
        py,px=p//nx,p%nx
        fx,fy=round(flow[py,px,0]),round(flow[py,px,1])
        costs=np.empty(ts*ts,np.float32)
        best=np.float32(np.inf); bx=-radius; by=-radius
        for dy in range(-radius,radius+1):
            for dx in range(-radius,radius+1):
                for i in range(ts*ts):
                    y,x=py*ts+i//ts,px*ts+i%ts
                    my,mx=y+fy+dy,x+fx+dx
                    v=moving[my,mx] if 0<=my<h and 0<=mx<w else np.float32(0)
                    costs[i]=abs(ref[y,x]-v)
                cost=warp_sum(costs,ts*ts)
                if cost<best: best=cost; bx=dx; by=dy
        flow[py,px,0]=fx+bx; flow[py,px,1]=fy+by


@njit(parallel=True, cache=True, error_model='numpy')
def ica(ref,gx,gy,hessian,moving,flow,ts,niter,radius):
    ny,nx,_=flow.shape
    h,w=moving.shape
    for p in prange(ny*nx):
        py,px=p//nx,p%nx
        a00,a01=hessian[py,px,0,0],hessian[py,px,0,1]
        a10,a11=hessian[py,px,1,0],hessian[py,px,1,1]
        det=a00*a11-a01*a10
        if abs(det)<np.float32(1e-10): continue
        inv=np.float32(1)/det
        fx,fy=flow[py,px,0],flow[py,px,1]
        b0=np.empty(ts*ts,np.float32); b1=np.empty(ts*ts,np.float32)
        for iteration in range(niter):
            for i in range(ts*ts):
                y,x=py*ts+i//ts,px*ts+i%ts
                xx=x+fx; yy=y+fy
                ix=int(np.floor(xx)); iy=int(np.floor(yy))
                ax=xx-ix; ay=yy-iy
                m00=moving[iy,ix] if 0<=iy<h and 0<=ix<w else np.float32(0)
                m01=moving[iy,ix+1] if 0<=iy<h and 0<=ix+1<w else np.float32(0)
                m10=moving[iy+1,ix] if 0<=iy+1<h and 0<=ix<w else np.float32(0)
                m11=moving[iy+1,ix+1] if 0<=iy+1<h and 0<=ix+1<w else np.float32(0)
                top=m00+(m01-m00)*ax; bot=m10+(m11-m10)*ax
                dt=top+(bot-top)*ay-ref[y,x]
                b0[i]=-gx[y,x]*dt; b1[i]=-gy[y,x]*dt
            if ts<=16:
                v0=tree_sum(b0,ts*ts); v1=tree_sum(b1,ts*ts)
            else:
                v0=warp_sum(b0,ts*ts); v1=warp_sum(b1,ts*ts)
            fx=np.float32(fx+max(min(inv*(a11*v0-a01*v1),radius),-radius))
            fy=np.float32(fy+max(min(inv*(-a10*v0+a00*v1),radius),-radius))
        flow[py,px,0]=fx; flow[py,px,1]=fy


def asarray(v): return v.detach().numpy() if hasattr(v,'detach') else np.asarray(v)
def align_l1(ref,moving,flow,l,config):
    ts=config.alignment.tile_sizes[l]
    if ts not in (16,32): raise NotImplementedError(f'L1 tile {ts}')
    l1(asarray(ref),asarray(moving),asarray(flow),ts,config.alignment.search_radii[l])
def align_ica(ref,gx,gy,hessian,moving,flow,l,config):
    ts=config.alignment.tile_sizes[l]
    if ts not in (8,16,32): raise NotImplementedError(f'ICA tile {ts}')
    radius=config.alignment.search_radii[l] if config.alignment.ica.clip else 32767
    ica(*map(asarray,(ref,gx,gy,hessian,moving,flow)),ts,config.alignment.ica.n_iter,radius)
