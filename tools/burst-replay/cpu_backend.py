"""Execute Jamy-L's independent CUDA thread bodies with Numba CPU JIT.

The pinned source is copied to outputs/cpu-source, then mechanically adapted.
Torch FFT/convolution/interpolation stay Torch, on CPU. Shared-memory alignment
kernels use the explicitly documented reductions in cpu_alignment.py. No
fastmath, no alternative optical flow, no omitted robustness or merge stages.
This is a CPU port, not a claim of bitwise CUDA equivalence.
"""
import ast
import inspect
import math
import textwrap
import shutil
from pathlib import Path
import numpy as np
import numba
from numba import njit, prange


class DeviceNDArray(np.ndarray):
    def copy_to_host(self): return np.asarray(self).copy()
    def __bool__(self): return True


def as_cuda_array(value):
    if hasattr(value, 'detach'): value = value.detach().numpy()
    return np.asarray(value).view(DeviceNDArray)


def to_device(value, to=None, stream=None):
    if to is not None:
        to[...] = value
        return to
    return np.array(value).view(DeviceNDArray)


def device_array(shape, dtype=np.float32, stream=None):
    return np.empty(shape, dtype=dtype).view(DeviceNDArray)


def device_array_like(value, stream=None): return device_array(value.shape, value.dtype)
def synchronize(): pass
class stream:
    def synchronize(self): pass


@njit(inline='always')
def modf(v):
    integral = math.trunc(v)
    return v-integral, float(integral)


class ThreadTransform(ast.NodeTransformer):
    def visit_Call(self, node):
        text = ast.unparse(node.func)
        if text == 'cuda.grid':
            n = ast.literal_eval(node.args[0])
            return ast.Tuple(elts=[ast.Name(id=f'__g{i}', ctx=ast.Load()) for i in range(n)], ctx=ast.Load())
        if text == 'cuda.local.array':
            node.func = ast.parse('np.empty', mode='eval').body
        if text == 'math.modf':
            node.func = ast.Name(id='__cpu_modf', ctx=ast.Load())
        return self.generic_visit(node)


def jit(fn=None, *, device=False, **unused):
    def decorate(function):
        source = textwrap.dedent(inspect.getsource(function))
        # Block collectives cannot be independently parallelized. Their callers
        # are replaced explicitly, and accidental use must fail loudly.
        if any(s in source for s in ('cuda.shared', 'cuda.syncthreads', 'cuda.shfl', 'cuda.threadIdx', 'cuda.blockIdx')):
            return UnsupportedKernel(function.__name__)
        tree = ast.parse(source)
        node = tree.body[0]
        node.decorator_list = []
        argnames = [a.arg for a in node.args.args]
        node = ThreadTransform().visit(node)
        if not device:
            node.args.args.extend(ast.arg(arg=f'__g{i}') for i in range(3))
        env = function.__globals__
        env['np'] = np
        env['__cpu_modf'] = modf
        env['__cpu_prange'] = prange
        tree = ast.fix_missing_locations(ast.Module(body=[node], type_ignores=[]))
        namespace = {}
        exec(compile(tree, inspect.getfile(function), 'exec'), env, namespace)
        point = njit(inline='always', error_model='numpy')(namespace[function.__name__])
        if device: return point
        internal_name = '__cpu_point_'+function.__name__
        env[internal_name] = point
        args = ', '.join(argnames)
        loop_source = f'''def run(__nx, __ny, __nz, {args}):
    for __p in __cpu_prange(__nx * __ny * __nz):
        __x = __p % __nx
        __y = (__p // __nx) % __ny
        __z = __p // (__nx * __ny)
        {internal_name}({args}, __x, __y, __z)
'''
        exec(loop_source, env, namespace)
        return Kernel(njit(parallel=True, error_model='numpy')(namespace['run']))
    return decorate(fn) if fn is not None else decorate


class UnsupportedKernel:
    def __init__(self, name): self.name = name
    def __getitem__(self, launch): raise NotImplementedError(self.name+' needs block collective port')


class Kernel:
    def __init__(self, run): self.run = run
    def __getitem__(self, launch):
        blocks, threads = launch[:2]
        if isinstance(blocks, int): blocks = (blocks,)
        if isinstance(threads, int): threads = (threads,)
        shape = [b*t for b,t in zip(blocks,threads)]
        shape += [1]*(3-len(shape))
        def call(*args):
            values = [np.asarray(x.detach().numpy()) if hasattr(x,'detach') else np.asarray(x) if isinstance(x,np.ndarray) else x for x in args]
            return self.run(*shape,*values)
        return call


def install(source: Path, destination: Path):
    """Leave upstream checkout intact; emit inspectable CPU-adapted sources."""
    import sys
    package = destination/'handheld_super_resolution'
    package.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(source/'LICENSE', destination/'LICENSE')
    for path in (source/'handheld_super_resolution').glob('*.py'):
        code = path.read_text()
        code = code.replace('from numba import cuda, uint8', 'from numba import uint8\nimport cpu_backend as cuda')
        code = code.replace('from numba import uint8, cuda', 'from numba import uint8\nimport cpu_backend as cuda')
        code = code.replace('from numba import float32, float64, complex64, cuda', 'from numba import float32, float64, complex64\nimport cpu_backend as cuda')
        code = code.replace('from numba import cuda', 'import cpu_backend as cuda')
        code = code.replace('from numba.cuda.cudadrv.devicearray import DeviceNDArray', 'from cpu_backend import DeviceNDArray')
        code = code.replace('device="cuda"', 'device="cpu"').replace('.to("cuda")', '.to("cpu")')
        (package/path.name).write_text(code)
    sys.path.insert(0,str(destination.resolve()))
    import handheld_super_resolution.alignment as alignment
    from cpu_alignment import align_l1, align_ica
    alignment.align_lvl_block_matching_L1 = align_l1
    alignment.align_lvl_ica = align_ica
