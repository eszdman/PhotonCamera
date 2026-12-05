"""Compare ported kernels with upstream bodies in Numba's CUDA simulator.

Run with NUMBA_ENABLE_CUDASIM=1. This checks semantics without pretending that
the simulator validates NVIDIA rounding/FMA behavior or GPU timing.
"""
import os
assert os.environ.get('NUMBA_ENABLE_CUDASIM')=='1'
import importlib
import json
import sys
import shutil
from pathlib import Path
import numpy as np
import torch
import numba
from numba import cuda
import cpu_backend
from cpu_alignment import ica, l1

ROOT=Path(__file__).resolve().parent
source=ROOT/'reference/jamy-l/handheld_super_resolution'
dest=ROOT/'outputs/validation-source'
package=dest/'cuda_reference'; package.mkdir(parents=True,exist_ok=True)
shutil.copyfile(source.parent/'LICENSE',dest/'LICENSE')
for p in source.glob('*.py'):
    code=p.read_text().replace('device="cuda"','device="cpu"').replace('.to("cuda")','.to("cpu")')
    code=code.replace('from numba.cuda.cudadrv.devicearray import DeviceNDArray',
                      'from numba.cuda.simulator.cudadrv.devicearray import FakeCUDAArray as DeviceNDArray')
    (package/p.name).write_text(code)
sys.path.insert(0,str(dest))
cpu_backend.install(ROOT/'reference/jamy-l',ROOT/'outputs/cpu-source')
numba.set_num_threads(4); torch.set_num_threads(4)
rng=np.random.default_rng(734)
results=[]


def check(module,name,args,grid,outputs,atol=2e-6):
    simmod=importlib.import_module('cuda_reference.'+module)
    cpumod=importlib.import_module('handheld_super_resolution.'+module)
    simargs=[cuda.to_device(a) if isinstance(a,np.ndarray) else a for a in args]
    cpuargs=[a.copy() if isinstance(a,np.ndarray) else a for a in args]
    getattr(simmod,name)[grid]( *simargs )
    getattr(cpumod,name)[grid]( *cpuargs )
    error=0
    for i in outputs:
        expected=simargs[i].copy_to_host(); actual=cpuargs[i]
        np.testing.assert_allclose(actual,expected,atol=atol,rtol=2e-5,equal_nan=True)
        error=max(error,float(np.nanmax(abs(actual-expected))))
    results.append(dict(kernel=module+'.'+name,max_abs_error=error))
    print(results[-1],flush=True)


raw=rng.uniform(.03,.8,(32,32)).astype('f4')
alpha=(2.2e-6,2.7e-6,2.3e-6,2.7e-6); beta=(3.8e-8,3.1e-8,3.7e-8,3.1e-8)
check('utils_image','cuda_GAT',[raw,np.zeros_like(raw),alpha,beta],((4,4),(8,8)),[1],atol=2e-4)
check('utils_image','cuda_decimate_to_grey',[raw,np.zeros((16,16),'f4')],((2,2),(8,8)),[1])
check('robustness','cuda_compute_guide_image',[raw,np.zeros((3,16,16),'f4')],((2,2),(8,8)),[1])
guide=rng.uniform(.03,.8,(3,16,16)).astype('f4')
check('robustness','cuda_compute_local_stats',[guide,np.zeros_like(guide),np.zeros_like(guide)],((3,2,2),(1,8,8)),[1,2])
flow=rng.uniform(-.7,.7,(2,2,2)).astype('f4')
check('robustness','cuda_warp_dogson',[guide,flow,16,np.zeros_like(guide)],((2,2),(8,8)),[3])
check('robustness','cuda_compute_s',[flow,.8,2.,12.,np.zeros((2,2),'f4')],((1,1),(8,8)),[4])
ds=rng.uniform(.001,.01,(16,16)).astype('f4'); ss=np.full_like(ds,.005)
check('robustness','cuda_robustness_threshold',[ds,ss,np.full((2,2),12.,'f4'),.12,16,True,np.zeros_like(ds)],((2,2),(8,8)),[6])
check('robustness','cuda_compute_local_min',[ds,np.zeros_like(ds)],((2,2),(8,8)),[1])
grad=rng.normal(0,.3,(15,15,2)).astype('f4')
check('kernels','cuda_estimate_kernel',[grad,.25,3.,.71,1.,4.,2.,np.zeros((16,16,2,2),'f4'),1,False],((2,2),(8,8)),[7])
cov=np.zeros((16,16,2,2),'f4'); cov[:,:,0,0]=.35; cov[:,:,1,1]=.5; cov[:,:,0,1]=cov[:,:,1,0]=.03
check('merge','accumulate',[raw,flow,cov,np.ones((16,16),'f4'),True,1.,16,np.zeros((32,32,3),'f4'),np.zeros((32,32,3),'f4')],((4,4),(8,8)),[7,8])
check('utils','cuda_divide',[np.ones((16,16,3),'f4'),np.full((16,16,3),3.,'f4')],((2,2,3),(8,8,1)),[0])
gx=rng.normal(0,.2,(16,16)).astype('f4'); gy=rng.normal(0,.2,(16,16)).astype('f4')
hessian=np.zeros((1,1,2,2),'f4')
check('ICA','compute_hessian',[gx,gy,16,hessian],((1,1),(8,8)),[3])
from handheld_super_resolution.ICA import compute_hessian
compute_hessian[(1,1),(8,8)](gx,gy,16,hessian)
sim_ica=importlib.import_module('cuda_reference.ICA').ica_kernel_16
ref=raw[:16,:16].copy(); mov=ref*.98+.003
simflow=cuda.to_device(np.zeros((1,1,2),'f4')); cpuflow=np.zeros((1,1,2),'f4')
sim_ica[(1,1),(16,16)](ref,gx,gy,hessian,mov,simflow,3,1)
ica(ref,gx,gy,hessian,mov,cpuflow,16,3,1)
np.testing.assert_allclose(cpuflow,simflow.copy_to_host(),atol=1e-6,rtol=1e-5)
results.append(dict(kernel='ICA.ica_kernel_16',max_abs_error=float(np.max(abs(cpuflow-simflow.copy_to_host())))))
flow=np.zeros((2,2,2),'f4'); mov=np.roll(raw,(1,-1),axis=(0,1))
l1(raw,mov,flow,16,1)
for py in range(2):
    for px in range(2):
        costs=[]
        for dy in range(-1,2):
            for dx in range(-1,2):
                yy,xx=np.mgrid[py*16:(py+1)*16,px*16:(px+1)*16]
                my,mx=yy+dy,xx+dx
                vals=mov[my.clip(0,31),mx.clip(0,31)]* ((my>=0)&(my<32)&(mx>=0)&(mx<32))
                costs.append(np.abs(raw[yy,xx]-vals).sum(dtype='f4'))
        i=int(np.argmin(costs)); np.testing.assert_array_equal(flow[py,px],[i%3-1,i//3-1])
results.append(dict(kernel='L1',check='Independent exhaustive SAD minimum, all four tiles'))
(ROOT/'outputs/cpu-validation.json').write_text(json.dumps(results,indent=2))
print('PASS',len(results),'kernel checks')
