"""Dispatch merge over small sensor regions on desktop EGL."""
import moderngl
import numpy as np
from merge_shader import combine_shader


class Combine:
    def __init__(self, ctx, kernels, code=None, robust=False):
        self.ctx = ctx
        self.robust = robust
        self.support = self.origin = None
        if code is None:
            code = combine_shader(robust)
        elif robust:  # Historical single-source shaders used by comparison tests.
            code = code.replace('#define RESIDUAL_ROBUSTNESS 0', '#define RESIDUAL_ROBUSTNESS 1')
        code = code.replace('#define LAYOUT //', '#define LAYOUT layout(local_size_x=8,local_size_y=8) in;')
        # Kernel UVs and CFA validity are in sensor coordinates; loads still
        # need bounds checks at the artificial edges of the test region.
        code = code.replace('vec2(xy) / vec2(2.0', 'vec2(xy+roiOrigin) / vec2(2.0')
        code = code.replace('vec2(2*p-cfaShift)', 'vec2(2*(p+roiOrigin)-cfaShift)')
        code = code.replace('xy-ivec2(5),cfaShift', 'xy+roiOrigin-ivec2(5),cfaShift')
        code = code.replace('xy+ivec2(5),rawHalf', 'xy+roiOrigin+ivec2(5),rawHalf')
        code = code.replace('bool fullWindow =', 'bool fullWindow = all(greaterThanEqual(xy,ivec2(5))) && '
                            'all(lessThan(xy+ivec2(5),size)) &&')
        self.program = ctx.compute_shader('#version 430\nuniform ivec2 roiOrigin;\n'+code)
        kh, kw, _ = kernels.shape
        self.kernel = ctx.texture((kw, kh), 4, kernels.astype('f2').tobytes(), dtype='f2')
        self.kernel.filter = (moderngl.LINEAR, moderngl.LINEAR)
        self.kernel.repeat_x = self.kernel.repeat_y = False

    def run(self, base, candidate, origin, weight, ns, no):
        h, w, _ = base.shape
        if self.robust:
            first = self.origin != origin or weight == .5
            if self.support is None or self.support.size != (w, h):
                if self.support is not None:
                    self.support.release()
                self.support = self.ctx.texture((w, h), 1, dtype='f4')
                first = True
            self.origin = origin
            self.support.bind_to_image(3, read=True, write=True)
            self.program['supportInitialized'].value = not first
            self.program['rawHalf'].value = (2048, 1536)
            self.program['cfaShift'].value = (0, 0)
        textures = [self.ctx.texture((w,h), 4, a.astype('f2').tobytes(), dtype='f2') for a in (base, candidate)]
        textures.append(self.ctx.texture((w,h), 4, dtype='f2'))
        for i, texture in enumerate(textures):
            texture.bind_to_image(i, read=i<2, write=i==2)
        self.kernel.use(0)
        uniforms = dict(roiOrigin=origin, kernelsMap=0, weight=weight, noiseS=ns, noiseO=no, exposure=1)
        for key, value in uniforms.items():
            if key in self.program:
                self.program[key].value = value
        self.program.run((w+7)//8, (h+7)//8)
        self.ctx.memory_barrier()
        result = np.frombuffer(textures[-1].read(), 'f2').astype('f4').reshape(h,w,4)
        for texture in textures:
            texture.release()
        return result
