"""On-device cubic quincunx validation and paired timings; restores installed APKs."""
import json
import shutil
import subprocess
from pathlib import Path
from replay import ROOT, DEVICE, replay

OUT=ROOT/'outputs/synthetic-maze'
ADB=['adb','-t','99']


def install(path):subprocess.run(ADB+['install','-r','-d','-t',str(path)],check=True)


if __name__=='__main__':
    apkdir=ROOT.parents[1]/'app/build/outputs/apk/debug'
    apk=apkdir/json.loads((apkdir/'output-metadata.json').read_text())['elements'][0]['outputFile']
    shutil.copy2(apk,OUT/'quincunx-cubic.apk')
    try:
        install(apk)
        install(ROOT.parents[1]/'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')
        for name,override in [('gradient-cubic-exact','gradient-motion-error-0.f32'),
                              ('gradient-cubic-wrong','gradient-motion-error-1.5.f32')]:
            replay(name,noise=OUT/'gradient-texture-input/noise.json',
                   transport='99',device_input=DEVICE+'/synthetic-gradient-texture-input',output=OUT,
                   residual_fusion=.5,joint_green=True,hot_pixels=False,dump_merge=True,
                   dump_regions=[[96,96,256,256]],dump_atlas=True,alignment_override=OUT/override)
        for name,variant in [('dark-quincunx-cubic','accurate'),('dark-quincunx-bilinear','bilinear')]:
            replay(name,variant=variant,noise=ROOT/'outputs/dark-130552/first-noise-profile.json',
                   transport='99',device_input=DEVICE+'/dark-130552',output=OUT,
                   residual_fusion=.5,joint_green=True,hot_pixels=True,dump_merge=True,
                   dump_regions=[[784,816,128,128]],dump_atlas=True)
        timings=[]
        for i,variant in enumerate(['bilinear','accurate','accurate','bilinear','bilinear','accurate']):
            name=f'cubic-timing-{i}'
            replay(name,variant=variant,noise=ROOT/'outputs/dark-130552/first-noise-profile.json',
                   transport='99',device_input=DEVICE+'/dark-130552',output=OUT,
                   residual_fusion=.5,joint_green=True,hot_pixels=True)
            report=json.loads((OUT/(name+'.json')).read_text())
            timings.append(dict(variant=variant,processing_ms=report['processing_ms']))
        (OUT/'quincunx-cubic-timing.json').write_text(json.dumps(timings,indent=2)+'\n')
    finally:
        install(OUT/'installed.apk');install(OUT/'installed-test.apk')
