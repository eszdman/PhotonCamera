"""Compare native diagnostic blur with EGL and render exact 1x CFA outputs."""
import json,sys
from pathlib import Path
import moderngl,numpy as np
from PIL import Image,ImageDraw
ROOT=Path(__file__).resolve().parent
sys.path.insert(0,str(ROOT.parents[1]/'app/src/test/python'))
from cfa_convolution_test import blur_code
from inspect_merge_robustness import Combine
from render_burst import Comparison,orient
from export_dng import write_dng
from amaze_preview import demosaic

def show_anisotropy(out, comparison, images, kernels):
    """Plot the actual map sampled as in merge, in upright display coordinates."""
    import matplotlib
    matplotlib.use('Agg')
    import matplotlib.pyplot as plt
    from scipy.ndimage import map_coordinates

    samples = []
    fig, axes = plt.subplots(2, 3, figsize=(12, 8), layout='constrained')
    for row, (label, ux, uy) in enumerate([
        ('Marked flat area', 1307, 1692),
        ('Directional texture', 359, 564),
    ]):
        # EXIF orientation 6: upright (x,y) = (rawHeight-1-rawY, rawX).
        px, py = uy // 2, (3071-ux) // 2
        # GL normalized sampling uses texel centers at (index + 0.5).
        s1, s2, rho = [float(map_coordinates(kernels[..., c],
            [[py/2-.5], [px/2-.5]], order=1, mode='nearest')[0]) for c in range(3)]
        covariance = np.array([[s2*s2, rho*s1*s2], [rho*s1*s2, s1*s1]])
        eig = np.linalg.eigvalsh(covariance)
        ratio = float(np.sqrt(eig[1]/eig[0]))
        samples.append({'label': label, 'upright_xy': [ux, uy],
                        'packed_xy': [px, py], 'sampled_s1_s2_rho': [s1, s2, rho],
                        'major_minor_axis_ratio': ratio})
        for col, (name, rgb) in enumerate(images.items()):
            crop = comparison.display(rgb[uy-80:uy+80, ux-80:ux+80])
            axes[row, col].imshow(crop, interpolation='nearest')
            axes[row, col].plot(80, 80, '+', color='cyan', markersize=10)
            axes[row, col].set_title(f'{label}: ({ux}, {uy})\n{name}', fontsize=10)
            axes[row, col].set_axis_off()
        # Match the merge's exp(-q), including its existing width convention.
        dy, dx = np.mgrid[-4:4:161j, -4:4:161j]
        det = 1-rho*rho
        weights = np.exp(-(dx*dx/(s2*s2*det) - 2*rho*dx*dy/(s1*s2*det)
                           + dy*dy/(s1*s1*det)))
        ax = axes[row, 2]
        ax.imshow(np.rot90(weights, -1), extent=[-8, 8, 8, -8],
                  vmin=0, vmax=1, cmap='magma', interpolation='nearest')
        ax.set_title(f'KernelNet footprint at cross\ns1={s1:.3f}, s2={s2:.3f}, rho={rho:.4f}\n'
                     f'Axis ratio {ratio:.2f}:1', fontsize=10)
        ax.set_xlabel('Upright x offset (raw pixels)')
        ax.set_ylabel('Upright y offset (raw pixels)')
    fig.suptitle('Actual phone KernelNet map — merge convolution, RGBA16F\n'
                 'AMaZE, common +1 EV; convolution output is a diagnostic blur', fontsize=12)
    fig.savefig(out/'kernelnet-anisotropy.png', dpi=130)
    plt.close(fig)
    return samples

def main():
    out=ROOT/'outputs/convolution-phase';folder=ROOT/'data/IMG_20261113_130552'
    raw=np.fromfile(out/'conv-min.u16','<u2').reshape(3072,4096)
    packed=np.stack([raw[sy::2,sx::2] for sy,sx in [(0,0),(0,1),(1,0),(1,1)]],-1).astype('f4')/65535
    actual=np.fromfile(out/'conv-min-convolution.f32','<f4').reshape(1536,2048,4)
    assert np.isfinite(actual).all()
    mosaic=np.empty_like(raw)
    for c,(sy,sx) in enumerate([(0,0),(0,1),(1,0),(1,1)]):
        mosaic[sy::2,sx::2]=np.rint(np.clip(actual[...,c],0,1)*65535).astype('u2')
    mosaic.tofile(out/'conv-blur.u16')
    diag=out/'conv-min-merge';kw,kh=json.loads((diag/'kernel-size.json').read_text())
    kernels=np.fromfile(diag/'kernels.f32','<f4').reshape(kh,kw,4)
    ctx=moderngl.create_standalone_context(require=430,backend='egl')
    renderer=Combine(ctx,kernels,code=blur_code());checks=[]
    for x,y,w,h in [[784,816,128,128],[1688,896,160,160],[1800,744,160,144],[244,1312,96,96]]:
        a=packed[y:y+h,x:x+w]
        expected=renderer.run(a,a,(x,y),.5,0,.0001)
        error=expected[6:-6,6:-6]-actual[y+6:y+h-6,x+6:x+w-6]
        maximum=float(np.max(abs(error)));assert maximum<.0005,maximum
        checks.append({'packed_xywh':[x,y,w,h],'native_vs_egl_max_abs':maximum,'native_vs_egl_rmse':float(np.mean(error*error)**.5)})
    # Also expose the loop on its actual per-frame candidate, before merging.
    # The final-image blur above is a convenient full-frame native DNG; this
    # path ensures that it did not hide an error by first averaging the inputs.
    records=json.loads((diag/'records.json').read_text())
    last=records[-1];x,y,w,h=last['regions'][0]
    candidate=np.fromfile(diag/f'f{last["frame"]:02d}-r0-candidate.f32','<f4').reshape(h,w,4)
    previous=np.fromfile(diag/f'f{last["frame"]:02d}-r0-base.f32','<f4').reshape(h,w,4)
    candidate_blur=renderer.run(previous,candidate,(x,y),last['weight'],last['noise_s'],last['noise_o'])
    candidate_pair=[]
    for data in [candidate,candidate_blur]:
        m=np.empty((h*2,w*2),'f4')
        for c,(sy,sx) in enumerate([(0,0),(0,1),(1,0),(1,1)]):m[sy::2,sx::2]=data[...,c]
        candidate_pair.append(m)
    ctx.release()
    ref=folder/'IMG_20261113_130552_f00.dng'
    write_dng(out/'conv-min.dng',raw,ref,'Precise pyramid, cubic CFA sampling, no residuals, min of four comb weights')
    write_dng(out/'conv-blur.dng',mosaic,ref,'Diagnostic ONLY: production localDiff2/Z convolution of no-residual shared-min merge; no temporal blending; existing boundary behavior retained')
    comparison=Comparison(folder,out,1)
    images={'Merge: residual off, shared min':orient(comparison.camera_rgb('conv-min'),6),
            'Convolution only (diagnostic blur)':orient(comparison.camera_rgb('conv-blur'),6)}
    anisotropy = show_anisotropy(out, comparison, images, kernels)
    for region,(x,y,w,h) in {'maze':(1227,1612,160,160),'texture':(1020,3405,240,200)}.items():
        sheet=Image.new('RGB',(w*3*2,h*3+30),'#222222');draw=ImageDraw.Draw(sheet)
        for i,(label,rgb) in enumerate(images.items()):
            pic=Image.fromarray(comparison.display(rgb[y:y+h,x:x+w])).resize((w*3,h*3),Image.Resampling.NEAREST)
            draw.text((i*w*3+6,7),label,fill='white');sheet.paste(pic,(i*w*3,30))
        sheet.save(out/f'convolution-{region}.png')
    pictures=[orient(demosaic(m,comparison.neutral,comparison.cfa),6)[32:-32,32:-32] for m in candidate_pair]
    h,w=pictures[0].shape[:2]
    sheet=Image.new('RGB',(w*3*2,h*3+30),'#222222');draw=ImageDraw.Draw(sheet)
    for i,(label,rgb) in enumerate(zip(['Actual frame 21 candidate','Its convolution: localDiff2 / Z'],pictures)):
        draw.text((i*w*3+6,7),label,fill='white')
        sheet.paste(Image.fromarray(comparison.display(rgb)).resize((w*3,h*3),Image.Resampling.NEAREST),(i*w*3,30))
    sheet.save(out/'candidate-convolution-maze.png')
    report={'native_checks':checks,'anisotropy_samples':anisotropy,
            'kernel_convention':'s1 along raw y, s2 along raw x, rho retained. Matches PKN main.py anisotropic_gaussian_filter axes. Production exp(-q) retained; training uses exp(-0.5*q), so merge widths are smaller by sqrt(2).',
            'shader_output':'localDiff2 / Z','convolution_input':'Final no-residual shared-min CFA merge, convolved once',
            'texture_precision':'RGBA16F for input, output and KernelNet; CPU readback float32',
            'rendering':'Photon AMaZE, common +1EV display transform, no added sharpening or denoise',
            'limits':'Interior phase audit. Existing non-residual imageLoad border behavior retained in diagnostic DNG; outer 10 raw pixels are not a valid interior test. Blur is a diagnostic, not proposed final merge output.'}
    (out/'native-convolution-report.json').write_text(json.dumps(report,indent=2)+'\n');print(json.dumps(report,indent=2))

if __name__=='__main__':main()
