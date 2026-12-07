"""Controlled known-motion / wrong-motion replay; restore the original APKs."""
import argparse
import json
import subprocess
from pathlib import Path

import numpy as np
from replay import DEVICE, ROOT, replay

OUT = ROOT/'outputs/synthetic-maze'


def atlas(folder, metadata, error_raw=0.):
    scene=json.loads((folder/'scene.json').read_text())
    aw,ah=metadata['atlas_size'];gw,gh=metadata['frame_grid']
    result=np.zeros((ah,aw,4),'f4')
    y,x=np.mgrid[:gh,:gw]
    # Smooth local error, alternating affected frames; maximum is in the ROI.
    envelope=np.exp(-((x*32-448)**2+(y*32-448)**2)/(2*220**2))
    for frame,d in enumerate(scene['shifts_raw_xy'][1:],1):
        motion=np.broadcast_to(np.array(d)/2,(gh,gw,2)).copy()
        if frame%2==0:motion[...,0]+=error_raw*.5*envelope
        integer=np.floor(motion)
        ox=(frame-1)%metadata['tiles_x']*gw;oy=(frame-1)//metadata['tiles_x']*gh
        result[oy:oy+gh,ox:ox+gw,:2]=integer/(scene['size']/2)
        result[oy:oy+gh,ox:ox+gw,2:]=motion-integer
    path=OUT/f'gradient-motion-error-{error_raw:g}.f32'
    result.tofile(path)
    return path


def run(transport):
    adb=['adb','-t',transport]
    def install(path):subprocess.run(adb+['install','-r','-d','-t',str(path)],check=True)
    folder=OUT/'gradient-texture-input';remote=DEVICE+'/synthetic-gradient-texture-input'
    meta=json.loads((OUT/'phone-gradient-alignment/metadata.json').read_text())
    exact=atlas(folder,meta);wrong=atlas(folder,meta,1.5)
    try:
        apkdir=ROOT.parents[1]/'app/build/outputs/apk/debug'
        install(apkdir/json.loads((apkdir/'output-metadata.json').read_text())['elements'][0]['outputFile'])
        install(ROOT.parents[1]/'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk')
        subprocess.run(adb+['shell','mkdir','-p',remote],check=True)
        subprocess.run(adb+['push']+[str(p) for p in folder.iterdir() if p.is_file()]+[remote+'/'],check=True)
        for name,override,joint in [('gradient-detail-halide',None,False),
                                    ('gradient-detail-exact',exact,False),
                                    ('gradient-detail-wrong',wrong,False),
                                    ('gradient-detail-wrong-joint',wrong,True)]:
            replay(name,noise=folder/'noise.json',transport=transport,
                   device_input=remote,output=OUT,residual_fusion=.5,joint_green=joint,
                   hot_pixels=False,dump_merge=True,dump_regions=[[96,96,256,256]],
                   dump_atlas=True,alignment_override=override)
        for joint in [False,True]:
            replay('dark-weight-joint' if joint else 'dark-weight-separate',
                   noise=ROOT/'outputs/dark-130552/first-noise-profile.json',
                   transport=transport,device_input=DEVICE+'/dark-130552',
                   output=OUT,residual_fusion=.5,joint_green=joint,hot_pixels=True,
                   dump_merge=True,dump_regions=[[784,816,128,128]],dump_atlas=True)
    finally:
        install(OUT/'installed.apk')
        install(OUT/'installed-test.apk')


if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--transport',required=True)
    run(p.parse_args().transport)
