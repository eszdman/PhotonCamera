#!/usr/bin/env python3
"""Aggregate interleaved, matched Classic LLF timings. No external dependencies."""
import csv
import math
import statistics
import sys
from collections import defaultdict
from pathlib import Path


def report(name, rows):
    other = 'slide_ns' if 'slide_ns' in rows[0] else 'hybrid_ns'
    def times(key):
        ns = sorted(int(r[key]) for r in rows)
        return (statistics.median(ns) / 1e6, ns[math.ceil(.95 * len(ns)) - 1] / 1e6)
    root, slide = times('root_ns'), times(other)
    ratios = [int(r[other]) / int(r['root_ns']) for r in rows]
    print(f'{name:23} {len(rows):4d}  {root[0]:7.3f} {root[1]:7.3f}  {slide[0]:7.3f} {slide[1]:7.3f}'
          f'   {100*(statistics.median(ratios)-1):+5.1f}%    {sum(t>1 for t in ratios)/len(rows):6.1%}')


if __name__ == '__main__':
    groups = defaultdict(list)
    other = None
    print('                           n  root ms  p95 ms other ms  p95 ms  paired Δ  root wins')
    for filename in sorted(sys.argv[1:]):
        with Path(filename).open() as f:
            data = list(csv.DictReader(f))
        assert data and len(data) % 6 == 0, filename
        assert len({r['cpu'] for r in data}) == 1
        if other is None:
            other = 'slide' if 'slide_ns' in data[0] else 'hybrid'
            print('root vs',other)
        assert all(int(r[k]) > 0 for r in data for k in ('root_ns',other+'_ns'))
        assert len({(r['pair'],r['scene']) for r in data}) == len(data)
        for s in ('gradient', 'interior', 'noise'):
            for v in ('root',other):
                assert sum(r['scene']==s and r['first']==v for r in data)*6 == len(data)
        report(Path(filename).stem, data)
        groups[data[0]['cpu']].extend(data)
    for cpu, data in sorted(groups.items()):
        for s in ('gradient','interior','noise'):
            report('CPU '+cpu+' '+s, [r for r in data if r['scene']==s])
        report('CPU '+cpu+' ALL', data)
