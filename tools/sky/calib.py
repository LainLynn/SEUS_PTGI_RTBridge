import sys, math
import numpy as np
sys.path.insert(0, sys.argv[1])
import bsc
stars = bsc.parse(sys.argv[2])
H, W = 2048, 4096
ht = np.fromfile(sys.argv[3], dtype=np.float32).reshape(H, W, 3)
lum = ht @ np.array([0.2126, 0.7152, 0.0722], dtype=np.float32)
print('parsed', len(stars), 'stars; V range', min(s[3] for s in stars), max(s[3] for s in stars))
# isolated stars with |dec| < 50 (less distortion), V 0..5
dirs = np.array([bsc.unit(s[1], s[2]) for s in stars])
vals = []
for i, s in enumerate(stars):
    _, ra, dec, v, bv, name = s
    if abs(dec) > 50 or v > 5.5: continue
    # no other star brighter than v+3 within 1 deg
    d = dirs @ dirs[i]
    near = [j for j in np.where(d > math.cos(math.radians(1.0)))[0] if j != i and stars[j][3] < v + 3]
    if near: continue
    x = ((0.5 - ra / 360.0) % 1.0) * W
    y = (0.5 - dec / 180.0) * H
    xi, yi = int(x), int(y)
    r = 6
    win = lum[max(yi - r, 0):yi + r + 1, :]
    cols = [(xi + k) % W for k in range(-r, r + 1)]
    S = win[:, cols].sum()
    pix = (2 * math.pi / W) * (math.pi / H) * math.cos(math.radians(dec))
    vals.append((v, S * pix, name, ra, dec))
vals.sort()
arr = np.array([(v, f) for v, f, *_ in vals])
# fit log10(flux) = a + b*v ; expect b = -0.4
b, a = np.polyfit(arr[:, 0], np.log10(arr[:, 1]), 1)
print('isolated stars', len(vals), 'fit slope', round(b, 3), '(linear flux: -0.4)')
for v, f, name, ra, dec in vals[:6] + vals[len(vals)//2:len(vals)//2+3] + vals[-3:]:
    print(f'  V {v:5.2f}  flux*sr {f:.3e}  -> mag0 {f*10**(0.4*v):.3e}  {name} ra {ra:.1f} dec {dec:.1f}')
m0 = np.median(arr[:, 1] * 10 ** (0.4 * arr[:, 0]))
print('median mag-0 flux (map units * sr):', m0)
mw = np.fromfile(sys.argv[4], dtype=np.float32).reshape(H, W, 3)
mwl = mw @ np.array([0.2126, 0.7152, 0.0722], dtype=np.float32)
print('milky way map luminance: median', np.median(mwl), 'p90', np.percentile(mwl, 90), 'p99', np.percentile(mwl, 99), 'max', mwl.max())
print('=> milky way radiance in mag-0-star fluxes per sr: median', np.median(mwl) / m0, 'p99', np.percentile(mwl, 99) / m0)
for lo, hi in ((2.5, 4.0), (3.5, 5.5), (4.5, 5.5)):
    sel = arr[(arr[:, 0] >= lo) & (arr[:, 0] <= hi)]
    b, a = np.polyfit(sel[:, 0], np.log10(sel[:, 1]), 1)
    print(f'V {lo}-{hi}: {len(sel)} stars, slope {b:.3f}, mag0 (median) {np.median(sel[:,1]*10**(0.4*sel[:,0])):.3e}, peak px median {0}')
pk = []
for v, f, name, ra, dec in vals:
    x = int(((0.5 - ra / 360.0) % 1.0) * W); y = int((0.5 - dec / 180.0) * H)
    pk.append((v, lum[y-2:y+3, [(x+k) % W for k in range(-2,3)]].max()))
pk = np.array(pk)
for lo in (-1.5, 0, 1, 2, 3, 4, 5):
    sel = pk[(pk[:, 0] >= lo) & (pk[:, 0] < lo + 1)]
    if len(sel): print(f'peak pixel V {lo}..{lo+1}: median {np.median(sel[:,1]):.3f}')
