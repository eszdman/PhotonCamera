"""Compare cleaned-up cubic/Lanczos paths on the same installed build."""
import json
import shutil
from quincunx_cubic_phone import ROOT, OUT, DEVICE, replay, install


if __name__=='__main__':
    apkdir=ROOT.parents[1]/'app/build/outputs/apk/debug'
    apk=apkdir/json.loads((apkdir/'output-metadata.json').read_text())['elements'][0]['outputFile']
    shutil.copy2(apk,OUT/'quincunx-lanczos.apk')
    try:
        install(apk);install(ROOT.parents[1]/'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')
        replay('gradient-lanczos-exact',variant='lanczos2',noise=OUT/'gradient-texture-input/noise.json',
               transport='99',device_input=DEVICE+'/synthetic-gradient-texture-input',output=OUT,
               residual_fusion=.5,hot_pixels=False,dump_merge=True,dump_regions=[[96,96,256,256]],
               alignment_override=OUT/'gradient-motion-error-0.f32')
        for name,variant in [('dark-cleanup-cubic','accurate'),('dark-lanczos2','lanczos2')]:
            replay(name,variant=variant,noise=ROOT/'outputs/dark-130552/first-noise-profile.json',
                   transport='99',device_input=DEVICE+'/dark-130552',output=OUT,
                   residual_fusion=.5,hot_pixels=True,dump_merge=True,dump_regions=[[784,816,128,128]])
        timings=[]
        for i,variant in enumerate(['accurate','lanczos2','lanczos2','accurate','accurate','lanczos2']):
            name=f'lanczos-timing-{i}'
            replay(name,variant=variant,noise=ROOT/'outputs/dark-130552/first-noise-profile.json',
                   transport='99',device_input=DEVICE+'/dark-130552',output=OUT,
                   residual_fusion=.5,hot_pixels=True)
            report=json.loads((OUT/(name+'.json')).read_text())
            timings.append(dict(variant=variant,processing_ms=report['processing_ms']))
        (OUT/'quincunx-lanczos-timing.json').write_text(json.dumps(timings,indent=2)+'\n')
    finally:
        install(OUT/'installed.apk');install(OUT/'installed-test.apk')
