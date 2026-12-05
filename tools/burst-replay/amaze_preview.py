"""Run PhotonCamera's actual 13 AMaZE compute passes with desktop EGL.

Same 1024-pixel tiles, 32-pixel skirts, fp16 RGBA / fp32 scalar scratch,
dispatch order, bindings and uniforms as Amaze.java. White balance precedes
demosaicing as in Bayer2Float. RGB is converted back to camera space for the
shared comparison transform. No sharpening or spatial denoising is added.
"""
from pathlib import Path
import re
import numpy as np
import moderngl

APP=Path(__file__).resolve().parents[2]/'app'
SHADERS=APP/'src/main/cpp/shaders/shared/shaders'


def demosaic(raw, neutral, cfa=(2,1,1,0)):
    ctx=moderngl.create_standalone_context(require=430,backend='egl')
    print('AMaZE EGL:',ctx.info['GL_RENDERER'],flush=True)
    height,width=raw.shape
    tile=1024; skirt=48; side=tile+2*skirt
    # Re-anchor any Bayer layout to RGGB by reversible spatial flips. There is no
    # resampling, pixel offset, or color-plane interpolation in this step.
    if tuple(cfa) not in [(0,1,1,2),(1,0,2,1),(1,2,0,1),(2,1,1,0)]:
        raise ValueError('Unsupported Bayer pattern '+str(cfa))
    if width%2 or height%2:
        raise ValueError('Bayer re-anchoring requires even image dimensions')
    red=tuple(cfa).index(0)
    ys=slice(None,None,-1) if red//2 else slice(None)
    xs=slice(None,None,-1) if red%2 else slice(None)
    raw=np.array(raw[ys,xs],dtype='f4',order='C',copy=True)
    pattern=(0,1,1,2)
    for sy in range(2):
        for sx in range(2): raw[sy::2,sx::2]/=neutral[pattern[2*sy+sx]]
    raw=np.clip(raw,0,1)
    textures={}
    textures['inTex']=ctx.texture((width,height),1,raw.astype('f2').tobytes(),dtype='f2')
    textures['WorkingTexture']=ctx.texture((width,height),4,dtype='f2')
    scalar={'cfa','hvwt','nyqTest','nyq2','hvwt2','hvwt3'}
    names='cfa grad cdA cdB cd2 hvwt nyqTest nyq2 hvwt2 hvwt3 greenD greenD2 rbpm pmrbint greenD3 dgrb01'.split()
    for name in names:
        textures[name]=ctx.texture((side,side),1 if name in scalar else 4,dtype='f4' if name in scalar else 'f2')
    for t in textures.values():
        t.filter=(moderngl.NEAREST,moderngl.NEAREST);t.repeat_x=False;t.repeat_y=False
    java=(APP/'src/main/java/com/particlesdevs/photoncamera/processing/opengl/postpipeline/Amaze.java').read_text()
    sections=re.split(r'glProg.useAssetProgram\("amaze/(\w+)", true\);',java)[1:]
    header=(SHADERS/'utils/import_amaze.glsl').read_text()
    programs=[]
    for name,body in zip(sections[::2],sections[1::2]):
        code=(SHADERS/'amaze'/f'{name}.glsl').read_text().replace('#import amaze',header)
        program=ctx.compute_shader('#version 430\n'+code)
        samplers=re.findall(r'glProg.setTexture\("(\w+)", (\w+)\);',body)
        stores=re.findall(r'glProg.setTextureCompute\("(\w+)", (\w+), true\);',body)
        bindings={m[2]:int(m[1]) for m in re.finditer(r'layout\(binding = (\d+), \w+\) writeonly uniform highp image2D (\w+);',code)}
        programs.append((name,program,samplers,stores,bindings))
    assert len(programs)==13
    for oy in range(0,height,tile):
        for ox in range(0,width,tile):
            tw,th=min(tile,width-ox),min(tile,height-oy)
            uniforms=dict(u_size=(side,side),u_fc=pattern,u_clip=1.,u_insize=(width,height),
                          u_off=(ox-skirt,oy-skirt),u_inner=(skirt,skirt),u_outsize=(tw,th),u_outoff=(ox,oy))
            for name,p,samplers,stores,bindings in programs:
                for key,value in uniforms.items():
                    if key in p: p[key].value=value
                for unit,(uniform,texture) in enumerate(samplers):
                    textures[texture].use(unit)
                    if uniform in p: p[uniform].value=unit
                for uniform,texture in stores:
                    textures[texture].bind_to_image(bindings[uniform],read=False,write=True)
                w,h=(tw,th) if name=='final' else (side,side)
                p.run((w+7)//8,(h+7)//8);ctx.memory_barrier()
    output=np.frombuffer(textures['WorkingTexture'].read(),dtype='f2').reshape(height,width,4)[:,:,:3].astype('f4')
    assert np.isfinite(output).all()
    output=output[ys,xs].copy()*np.asarray(neutral,dtype='f4')
    for t in textures.values():t.release()
    for _,p,*_ in programs:p.release()
    ctx.release()
    return output


if __name__=='__main__':
    neutral=np.array([.4453125,1,.7119140625])
    yy,xx=np.mgrid[:256,:256]
    rgb=np.stack([.12+.05*xx/256,.22+.03*yy/256,.3+.04*(xx+yy)/512],-1).astype('f4')
    for pattern in [(0,1,1,2),(1,0,2,1),(1,2,0,1),(2,1,1,0)]:
        raw=np.empty((256,256),'f4')
        for y in range(2):
            for x in range(2):raw[y::2,x::2]=rgb[y::2,x::2,pattern[2*y+x]]
        original=raw.copy()
        out=demosaic(raw,neutral,pattern)
        np.testing.assert_array_equal(raw,original)
        np.testing.assert_allclose(out[48:-48,48:-48],rgb[48:-48,48:-48],atol=.002,rtol=0)
    print('PASS AMaZE independently sampled color gradients in all four Bayer layouts')
