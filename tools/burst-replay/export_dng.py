"""Write valid CFA or LinearRaw DNG, retaining the source camera calibration.

No demosaic/WB/tone curve is baked into CFA outputs. The Jamy-L result already
contains camera RGB, so its DNG is LinearRaw, not a remosaiced Bayer image.
"""
import argparse
import struct
import subprocess
from pathlib import Path
import numpy as np
import tifffile


def linear_gain_maps(opcode, cfa, height, width):
    """Re-express four phase-specific Bayer gain maps as three RGB plane maps."""
    by_channel=[[],[],[]]; pos=4
    for _ in range(struct.unpack_from('>I',opcode)[0]):
        ident,version,flags,size=struct.unpack_from('>4I',opcode,pos); pos+=16
        if ident!=9: raise ValueError('Unsupported opcode for LinearRaw export')
        values=struct.unpack_from('>10I4dI',opcode,pos)
        top,left,bottom,right,plane,planes,row,col,ny,nx,sy,sx,oy,ox,nplanes=values
        assert plane==0 and planes==nplanes==1 and row==col==2
        gains=np.frombuffer(opcode,dtype='>f4',count=ny*nx,offset=pos+76).copy()
        by_channel[int(cfa[top%2,left%2])].append((values,gains))
        pos+=size
    blocks=[]
    for c,group in enumerate(by_channel):
        v=group[0][0]; ny,nx,sy,sx,oy,ox=v[8:14]
        assert all(g[0][8:]==v[8:] for g in group)
        gains=np.mean([g[1] for g in group],axis=0).astype('>f4')
        payload=struct.pack('>10I4dI',0,0,height,width,c,1,1,1,ny,nx,sy,sx,oy,ox,1)+gains.tobytes()
        blocks.append(struct.pack('>4I',9,0x01030000,1,len(payload))+payload)
    return struct.pack('>I',len(blocks))+b''.join(blocks)


def write_dng(output, pixels, reference, description):
    rgb=pixels.ndim==3
    assert pixels.dtype==np.uint16
    with tifffile.TiffFile(reference) as tf:
        source={t.code:t for t in tf.pages[0].tags.values()} # last duplicate wins
        tags={code:(int(t.dtype),t.count,t.value) for code,t in source.items()}
        # TIFF layout and mutable provenance are written afresh. Noise after
        # nonlinear merging is not described by the single-frame profile.
        for code in [254,256,257,258,259,262,270,273,277,278,279,282,283,284,296,305,330,34665,34853,51041,
                     33434,33437,34855,36864,36867,36868,37386]:
            tags.pop(code,None)
        tags[50706]=(1,4,b'\x01\x04\x00\x00')
        tags[50707]=(1,4,b'\x01\x03\x00\x00')
        tags[50717]=(4,1,65535)
        if rgb:
            cfa=np.frombuffer(source[33422].value,dtype='u1').reshape(2,2)
            for code in (33421,33422,50710,50711): tags.pop(code,None)
            tags[50713]=(3,2,(1,1)); tags[50714]=(3,3,(0,0,0))
            if 51009 in tags:
                opcodes=linear_gain_maps(tags[51009][2],cfa,*pixels.shape[:2])
                tags[51009]=(7,len(opcodes),opcodes)
        else:
            tags[50714]=(3,4,(0,0,0,0))
        extras=[(code,*item,False) for code,item in sorted(tags.items())]
        tifffile.imwrite(output,pixels,photometric=34892 if rgb else 32803,
            planarconfig='contig' if rgb else None,
            metadata=None,description=description,software='PhotonCamera burst comparison',
            compression=None,rowsperstrip=pixels.shape[0],extratags=extras)
    # The source writer puts these EXIF tags in IFD0. Re-home them in a real
    # ExifIFD rather than reproducing that invalid directory placement.
    subprocess.run(['exiftool','-overwrite_original','-TagsFromFile',str(reference),
        '-ExifIFD:ExposureTime<ExposureTime','-ExifIFD:FNumber<FNumber',
        '-ExifIFD:ISO<ISO','-ExifIFD:ExifVersion<ExifVersion',
        '-ExifIFD:DateTimeOriginal<DateTimeOriginal','-ExifIFD:CreateDate<CreateDate',
        '-ExifIFD:FocalLength<FocalLength',str(output)],check=True,capture_output=True)
    with tifffile.TiffFile(output) as tf:
        assert len(tf.pages)==1
        assert tf.pages[0].shape==pixels.shape
        assert tf.pages[0].samplesperpixel==(3 if rgb else 1)
        assert np.array_equal(tf.asarray(),pixels)
        assert tf.pages[0].tags[50717].value==65535


if __name__=='__main__':
    p=argparse.ArgumentParser(); p.add_argument('input',type=Path); p.add_argument('reference',type=Path)
    p.add_argument('output',type=Path); p.add_argument('--description',default='Alignment and merge comparison; linear sensor data')
    args=p.parse_args()
    if args.input.suffix=='.npy':
        pixels=np.rint(np.clip(np.load(args.input),0,1)*65535).astype('u2')
    else:
        with tifffile.TiffFile(args.reference) as tf: shape=tf.pages[0].shape
        pixels=np.fromfile(args.input,dtype='<u2').reshape(shape)
    write_dng(args.output,pixels,args.reference,args.description)
    print(args.output)
