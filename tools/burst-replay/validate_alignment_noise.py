"""Monte Carlo check of the effective pyramid noise-variance reduction.

The ideal floating-point check isolates filter propagation; the encoded check
shows deviations from quantization, clipping, and the sqrt delta approximation.
"""
import json
from pathlib import Path
import numpy as np

def down(a,quantized=False):
    h=(a[:,0:-2:2]+2*a[:,1:-1:2]+a[:,2::2])/4
    if quantized:h=np.floor(h+.5)
    v=(h[0:-2:2]+2*h[1:-1:2]+h[2::2])/4
    return np.floor(v+.5) if quantized else v

def validate(output):
    rng=np.random.default_rng(20261115);acc=[[] for _ in range(5)]
    for _ in range(8):
        a=rng.normal(size=(1024,1024)).astype('f4')
        for l in range(5):
            acc[l].append(float(a.var()));a=down(a)
    checks=[]
    for l,samples in enumerate(acc):
        n=2**l;expected=((2*n*n+1)/(3*n**3))**2;measured=float(np.mean(samples))
        assert abs(measured/expected-1)<.05,(l,measured,expected)
        checks.append({'level':l,'ideal_variance_gain':expected,'measured_gain':measured})
    pairs=[]
    for signal in [.005,.02,.2]:
        s=.00254347455;o=.0000468228973
        actual=[[]for _ in range(5)]
        for _ in range(4):
            raws=[np.maximum(signal+rng.normal(size=(2048,2048))*np.sqrt(s*signal+o),0) for i in range(2)]
            enc=[]
            for raw in raws:
                a=raw.reshape(1024,2,1024,2).mean(axis=(1,3))
                enc.append(np.clip(np.floor(255*np.sqrt(a)+.5),0,255))
            for l in range(5):
                actual[l].append(float((enc[0]-enc[1]).var()));enc=[down(a,True)for a in enc]
        for l,check in enumerate(checks):
            v0=65025*(2*s+2*o/signal)/16
            pairs.append({'signal':signal,'level':l,'predicted_pair_variance':v0*check['ideal_variance_gain'],'measured_encoded_pair_variance':float(np.mean(actual[l]))})
    result={'filter_check':checks,'encoded_check':pairs,'note':'Independent flat-field noise; encoded quantization and near-black clipping differ from the ideal variance model. Production uses a conservative one-unit variance floor.'}
    Path(output).write_text(json.dumps(result,indent=2));print(json.dumps(checks,indent=2))

if __name__=='__main__':
    import argparse
    p=argparse.ArgumentParser();p.add_argument('output');validate(p.parse_args().output)
