"""Write tiny endian/orientation DNG fixtures for the standalone dng_check runner."""
import struct, pathlib, sys
root=pathlib.Path(sys.argv[1]);root.mkdir(exist_ok=True)
def make(orientation=6,endian='<'):
    tags={}
    def tag(n,t,vals):
        fmt={1:'B',3:'H',4:'I',5:'II',10:'ii'}[t]
        if t in (5,10): data=b''.join(struct.pack(endian+fmt,*x) for x in vals)
        else:data=struct.pack(endian+fmt*len(vals),*vals)
        tags[n]=(t,len(vals),data)
    tag(256,4,[20]);tag(257,4,[20]);tag(258,3,[16]);tag(259,3,[1]);tag(262,3,[32803]);tag(273,4,[0]);tag(274,3,[orientation]);tag(277,3,[1]);tag(278,4,[20]);tag(279,4,[800]);tag(284,3,[1]);tag(33421,3,[2,2]);tag(33422,1,[0,1,1,2]);tag(50706,1,[1,4,0,0]);tag(50713,3,[2,2]);tag(50714,5,[(1,2),(3,2),(5,2),(7,2)]);tag(50717,4,[1023]);tag(50719,4,[1,1]);tag(50720,4,[16,16]);tag(50721,10,[(1,1) if i%4==0 else (0,1) for i in range(9)]);tag(50728,5,[(1,2),(1,1),(3,4)]);tag(50778,3,[21]);tag(50829,4,[0,0,20,20])
    offset=8+2+12*len(tags)+4; entries=[];extra=bytearray()
    for n,(t,c,data) in sorted(tags.items()):
        if len(data)>4: value=struct.pack(endian+'I',offset+len(extra));extra.extend(data)
        else:value=data.ljust(4,b'\0')
        entries.append([n,struct.pack(endian+'HHI',n,t,c)+value])
    rawoff=offset+len(extra)
    entries=[struct.pack(endian+'HHII',273,4,1,rawoff) if n==273 else e for n,e in entries]
    payload=(b'II' if endian=='<' else b'MM')+struct.pack(endian+'HIH',42,8,len(tags))+b''.join(entries)+struct.pack(endian+'I',0)+extra+struct.pack(endian+'H'*400,*([512]*400))
    (root/f'test-{orientation}-{"le" if endian=="<" else "be"}.dng').write_bytes(payload)
for o in range(1,9):
    for e in ['<','>']:make(o,e)
(root/'invalid.dng').write_bytes(b'not a dng')
