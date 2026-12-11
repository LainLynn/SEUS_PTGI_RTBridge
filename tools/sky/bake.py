"""Bake RTBridge's night sky data (one blob for the shader pack's bufferObject.8, uploaded by the mod).

Inputs: Yale Bright Star Catalogue (ybsc5 ASCII), NASA SVS Deep Star Maps 2020 "milkyway_2020_4k" (float RGB dump).
Layout (uints, little endian):
  header[16]: magic 'RSKY', version, N (cells per cube-face edge), star entries, cells offset, stars offset,
              Milky Way offset, MW width, MW height, MW scale (float bits), star count, reserved...
  cells: 6*N*N x (first entry, count)
  stars: entries of 8 floats: unit direction (J2000 equatorial: x to RA 0, z to the north pole), flux (mag-0 star = 1),
         linear sRGB colour normalised to luminance 1, 0
  Milky Way: W*H uints, RGB 10/10/10 cube-root coded, value = (code/1023)^3 * scale, in mag-0 star fluxes per steradian.
             Plate carree, x = (0.5 - ra/360) * W (RA increases to the left, 0h in the middle), y = (0.5 - dec/180) * H.
"""
import math, struct, sys
import numpy as np

sys.path.insert(0, sys.argv[1])
import bsc

CAT, MW_F32, OUT = sys.argv[2], sys.argv[3], sys.argv[4]
N = 32                 # cells per cube-face edge (~2.8 deg)
MARGIN_DEG = 1.0       # a star goes into every cell within this angle (the pack's star dots stay inside it)
MW_W, MW_H = 2048, 1024
MAG0_MAP = 2.84e-4     # NASA map units x sr of a magnitude-0 star (fitted on V 4.5-5.5, unsaturated stars)


def face_cell(c):
    """Same as lib/StarSky.inc SkyCell()."""
    a = np.abs(c)
    if a[0] >= a[1] and a[0] >= a[2]:
        face, uv = (0 if c[0] > 0 else 1), (c[1] / a[0], c[2] / a[0])
    elif a[1] >= a[2]:
        face, uv = (2 if c[1] > 0 else 3), (c[0] / a[1], c[2] / a[1])
    else:
        face, uv = (4 if c[2] > 0 else 5), (c[0] / a[2], c[1] / a[2])
    i = min(max(int(math.floor((uv[0] * 0.5 + 0.5) * N)), 0), N - 1)
    j = min(max(int(math.floor((uv[1] * 0.5 + 0.5) * N)), 0), N - 1)
    return (face * N + j) * N + i


def cells_around(d):
    """Cells within MARGIN_DEG of direction d (sampled: centre, two rings)."""
    d = np.asarray(d)
    t = np.cross(d, [0.0, 0.0, 1.0] if abs(d[2]) < 0.9 else [1.0, 0.0, 0.0])
    t /= np.linalg.norm(t)
    b = np.cross(d, t)
    out = {face_cell(d)}
    for r_deg, k in ((MARGIN_DEG * 0.5, 12), (MARGIN_DEG, 32)):
        r = math.radians(r_deg)
        for i in range(k):
            a = 2 * math.pi * i / k
            p = d * math.cos(r) + (t * math.cos(a) + b * math.sin(a)) * math.sin(r)
            out.add(face_cell(p / np.linalg.norm(p)))
    return out


# --- star colours: B-V -> temperature (Ballesteros) -> blackbody through the CIE 1931 observer -> linear sRGB
def g(l, mu, s1, s2):
    s = np.where(l < mu, s1, s2)
    return np.exp(-0.5 * ((l - mu) / s) ** 2)


LAM = np.arange(380.0, 781.0, 5.0)
XB = 1.056 * g(LAM, 599.8, 37.9, 31.0) + 0.362 * g(LAM, 442.0, 16.0, 26.7) - 0.065 * g(LAM, 501.1, 20.4, 26.2)
YB = 0.821 * g(LAM, 568.8, 46.9, 40.5) + 0.286 * g(LAM, 530.9, 16.3, 31.1)
ZB = 1.217 * g(LAM, 437.0, 11.8, 36.0) + 0.681 * g(LAM, 459.0, 26.0, 13.8)
XYZ2RGB = np.array([[3.2406, -1.5372, -0.4986], [-0.9689, 1.8758, 0.0415], [0.0557, -0.2040, 1.0570]])


def star_rgb(bv):
    if bv is None:
        return np.array([1.0, 1.0, 1.0])
    bv = min(max(bv, -0.4), 2.0)
    t = 4600.0 * (1.0 / (0.92 * bv + 1.7) + 1.0 / (0.92 * bv + 0.62))
    lm = LAM * 1e-9
    planck = 1.0 / (lm ** 5 * (np.exp(1.4388e-2 / (lm * t)) - 1.0))
    xyz = np.array([(planck * XB).sum(), (planck * YB).sum(), (planck * ZB).sum()])
    xyz /= xyz[1]
    rgb = np.maximum(XYZ2RGB @ xyz, 0.0)
    return rgb / (0.2126 * rgb[0] + 0.7152 * rgb[1] + 0.0722 * rgb[2])


stars = bsc.parse(CAT)
cells = [[] for _ in range(6 * N * N)]
entries = []
for hr, ra, dec, v, bv, name in stars:
    d = np.array(bsc.unit(ra, dec))
    rgb = star_rgb(bv)
    idx = len(entries)
    entries.append((d[0], d[1], d[2], 10 ** (-0.4 * v), rgb[0], rgb[1], rgb[2], 0.0))
    for c in cells_around(d):
        cells[c].append(idx)

# star list per cell (entries duplicated per cell so the shader reads one contiguous run)
star_words, cell_words = [], []
for c in cells:
    cell_words += [len(star_words) // 8, len(c)]
    for i in sorted(c, key=lambda i: -entries[i][3]):  # brightest first
        star_words += entries[i]
n_entries = len(star_words) // 8

# Milky Way: 4096x2048 float -> 2048x1024 box average, in mag-0 fluxes per sr, cube-root 10/10/10
mw = np.fromfile(MW_F32, dtype=np.float32).reshape(2048, 4096, 3).astype(np.float64)
mw = mw.reshape(MW_H, 2, MW_W, 2, 3).mean(axis=(1, 3)) / MAG0_MAP
scale = float(mw.max())
code = np.clip(np.round(np.cbrt(mw / scale) * 1023.0), 0, 1023).astype(np.uint32)
mw_words = code[..., 0] | (code[..., 1] << 10) | (code[..., 2] << 20)

HEADER = 16
cells_off = HEADER
stars_off = cells_off + len(cell_words)
mw_off = stars_off + len(star_words)
header = struct.pack('<11I', 0x594B5352, 1, N, n_entries, cells_off, stars_off, mw_off, MW_W, MW_H,
                     struct.unpack('<I', struct.pack('<f', scale))[0], len(entries)) + b'\0' * 20
with open(OUT, 'wb') as f:
    f.write(header)
    f.write(np.array(cell_words, dtype=np.uint32).tobytes())
    f.write(np.array(star_words, dtype=np.float32).tobytes())
    f.write(mw_words.astype('<u4').tobytes())
total = (mw_off + MW_W * MW_H) * 4
print(f'stars {len(entries)}, entries {n_entries} (x{n_entries / len(entries):.2f}), max per cell {max(len(c) for c in cells)}, '
      f'avg {np.mean([len(c) for c in cells]):.2f}; MW scale {scale:.1f} (median {np.median(mw):.1f}); bytes {total}')
for bv in (-0.3, 0.0, 0.65, 1.0, 1.6):
    print('  B-V', bv, np.round(star_rgb(bv), 3))
