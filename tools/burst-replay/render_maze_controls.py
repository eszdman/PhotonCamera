"""AMaZE comparisons with common WB/exposure; no sharpening or denoising."""
import json
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw
from render_burst import Comparison, orient
from synthetic_maze import OUT, ROOT, write_input


def sheet(folder,names,labels,roi,output,synthetic=True):
    c=Comparison(folder,OUT,1);x,y,w,h=roi
    result=Image.new('RGB',(w*3*len(names),h*3+36),'#222')
    draw=ImageDraw.Draw(result)
    for i,(name,label) in enumerate(zip(names,labels)):
        if name=='truth':
            name=folder.name+'-truth'
            np.rint(np.load(folder/'truth.npy')*65535).astype('<u2').tofile(OUT/(name+'.u16'))
        if synthetic:
            raw=np.fromfile(OUT/(name+'.u16'),'<u2').reshape(c.shape)
            write_input(OUT/(name+'.dng'),raw,name+'; residual strength 0.5',0,65535,False,c.neutral)
        rgb=orient(c.camera_rgb(name),int(c.exif['Orientation']))
        crop=Image.fromarray(c.display(rgb[y:y+h,x:x+w])).resize((w*3,h*3),Image.Resampling.NEAREST)
        result.paste(crop,(i*w*3,36));draw.text((i*w*3+6,9),label,fill='white')
        print('rendered',name,flush=True)
    result.save(OUT/(output+'.png'))


if __name__=='__main__':
    sheet(OUT/'gradient-texture-input',['truth','gradient-detail-exact','gradient-detail-wrong','gradient-detail-wrong-joint'],
          ['Clean truth','Known-correct motion','1.5px local error','Same error + joint green'],
          (352,352,144,144),'gradient-motion-controls')
    sheet(OUT/'textured-input',['truth','phone-textured'],['Clean truth','Actual Halide + merge'],
          (352,352,160,160),'textured-controls')
    sheet(ROOT/'data/IMG_20261113_130552',['dark-weight-separate','dark-weight-joint'],
          ['Separate green sampling','Joint green sampling'],(1227,1612,160,160),'dark-joint-controls',False)
