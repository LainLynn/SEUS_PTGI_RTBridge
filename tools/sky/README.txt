Night sky data for the pack's lib/StarSky.inc (mod: StarSky.java, resource assets/rtbridge/sky/sky.bin).

Inputs (not in the repo):
  ybsc5        Yale Bright Star Catalogue ASCII, http://tdc-www.harvard.edu/catalogs/ybsc5.gz (gunzip)
  mw.f32       NASA SVS Deep Star Maps 2020 milkyway_2020_4k.exr (https://svs.gsfc.nasa.gov/4851/) as raw float RGB:
               magick milkyway_2020_4k.exr -define quantum:format=floating-point -depth 32 rgb:mw.f32
  ht.f32       (calibration only) hiptyc_2020_4k.exr the same way

  python3 -I bake.py <this dir> ybsc5 mw.f32 sky.bin
  python3 -I preview.py sky.bin <ra deg> <dec deg> <fov deg> out.png <size> [milky way gain]
  python3 -I calib.py <this dir> ybsc5 ht.f32 mw.f32     (map units of a magnitude-0 star: MAG0_MAP in bake.py)

Calibration: in the NASA maps, stars of V 4.5-5.5 (not clipped) scale as -0.406 log10 per magnitude (linear flux);
a magnitude-0 star = 2.84e-4 map units x sr. The Milky Way map's median is then ~48 magnitude-0 stars per steradian,
close to the real integrated starlight (~23 mag/arcsec^2).
