"""Encode pinned Jamy-L BGGR burst flow on Photon replay's fixed atlas grid."""
import argparse,json
from pathlib import Path
import numpy as np
from scipy.ndimage import map_coordinates

def convert(metadata,original,flows,pattern,output):
    m=json.loads(Path(metadata).read_text());aw,ah=m['atlas_size'];gw,gh=m['frame_grid'];tiles=m['tiles_x']
    atlas=np.fromfile(original,'<f4').reshape(ah,aw,4).copy();yy,xx=np.mgrid[:gh,:gw]
    paths=sorted(Path(flows).glob(pattern.replace('{frame:02}','*')))
    if len(paths)!=21: raise ValueError('This diagnostic mapping expects the 22-frame dark BGGR burst')
    for frame in range(1,22):
        flow=-np.load(Path(flows)/pattern.format(frame=frame))[::-1,::-1]
        # Full-resolution Jamy cells center at 15.5; Halide at 31.5 raw px.
        raw=np.stack([map_coordinates(flow[...,c],[yy+.5,xx+.5],order=1,mode='nearest') for c in range(2)],-1)
        d=raw/2;whole=np.floor(d);ox=(frame-1)%tiles*gw;oy=(frame-1)//tiles*gh
        atlas[oy:oy+gh,ox:ox+gw,:2]=whole/[2048,1536]
        atlas[oy:oy+gh,ox:ox+gw,2:]=d-whole
    atlas.astype('<f4').tofile(output)

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('metadata');p.add_argument('original');p.add_argument('flows');p.add_argument('pattern');p.add_argument('output');a=p.parse_args();convert(**vars(a))
