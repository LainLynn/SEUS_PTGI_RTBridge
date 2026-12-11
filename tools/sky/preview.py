"""Render a view of the baked sky blob the way lib/StarSky.inc will (cell lookup, gaussian dots, Milky Way)."""
import math, struct, sys
import numpy as np
from PIL import Image
blob = np.fromfile(sys.argv[1], dtype='<u4')
magic, ver, N, n_entries, cells_off, stars_off, mw_off, W, H, scale_bits = blob[:10]
assert magic == 0x594B5352
scale = struct.unpack('<f', struct.pack('<I', int(scale_bits)))[0]
cells = blob[cells_off:cells_off + 6 * N * N * 2].reshape(-1, 2)
stars = blob[stars_off:stars_off + n_entries * 8].view(np.float32).reshape(-1, 8)
mw = blob[mw_off:mw_off + W * H].reshape(H, W)
ra0, dec0, fov, out, size = float(sys.argv[2]), float(sys.argv[3]), float(sys.argv[4]), sys.argv[5], int(sys.argv[6])
mwgain = float(sys.argv[7]) if len(sys.argv) > 7 else 1.0

def face_cell(c):
    a = np.abs(c)
    if a[0] >= a[1] and a[0] >= a[2]: face, uv = (0 if c[0] > 0 else 1), (c[1] / a[0], c[2] / a[0])
    elif a[1] >= a[2]: face, uv = (2 if c[1] > 0 else 3), (c[0] / a[1], c[2] / a[1])
    else: face, uv = (4 if c[2] > 0 else 5), (c[0] / a[2], c[1] / a[2])
    i = min(max(int(math.floor((uv[0] * .5 + .5) * N)), 0), N - 1); j = min(max(int(math.floor((uv[1] * .5 + .5) * N)), 0), N - 1)
    return (face * N + j) * N + i

# camera inside the sphere looking at (ra0, dec0); up = towards the north pole; east (higher RA) to the LEFT
r, d = math.radians(ra0), math.radians(dec0)
fwd = np.array([math.cos(d) * math.cos(r), math.cos(d) * math.sin(r), math.sin(d)])
north = np.array([0, 0, 1.0]); right = np.cross(fwd, north); right /= np.linalg.norm(right)  # west on the right
up = np.cross(right, fwd)
img = np.zeros((size, size, 3))
px = 2 * math.tan(math.radians(fov) / 2) / size
for y in range(size):
    for x in range(size):
        v = fwd + right * ((x + .5) * px - math.tan(math.radians(fov) / 2)) + up * (math.tan(math.radians(fov) / 2) - (y + .5) * px)
        v /= np.linalg.norm(v)
        sig = max(px * 0.75, 1e-6)
        first, cnt = cells[face_cell(v)]
        s = stars[first:first + cnt]
        if cnt:
            t2 = 2 * (1 - s[:, :3] @ v)
            w = s[:, 3] * np.exp(-t2 / (2 * sig * sig)) / (2 * math.pi * sig * sig)
            img[y, x] += (w[:, None] * s[:, 4:7]).sum(0)
        ra = math.degrees(math.atan2(v[1], v[0])) % 360; dec = math.degrees(math.asin(v[2]))
        mx = int(((0.5 - ra / 360) % 1) * W) % W; my = min(int((0.5 - dec / 180) * H), H - 1)
        c = mw[my, mx]; rgb = np.array([(c & 1023), (c >> 10) & 1023, (c >> 20) & 1023]) / 1023.0
        img[y, x] += rgb ** 3 * scale * mwgain
# exposure: a magnitude-2 star's peak ~ 1
k = 1.0 / (10 ** (-0.4 * 2) / (2 * math.pi * (px * .75) ** 2))
img = 1 - np.exp(-img * k)
Image.fromarray((np.clip(img, 0, 1) ** (1 / 2.2) * 255).astype(np.uint8)).save(out)
print('saved', out)
