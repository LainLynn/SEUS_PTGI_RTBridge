"""Parse the Yale Bright Star Catalogue (ybsc5 ASCII, fixed columns)."""
import math

def parse(path):
    stars = []
    with open(path, 'r', encoding='latin-1') as f:
        for line in f:
            line = line.rstrip('\n').ljust(200)
            try:
                rah, ram, ras = int(line[75:77]), int(line[77:79]), float(line[79:83])
                sign = -1.0 if line[83] == '-' else 1.0
                ded, dem, des = int(line[84:86]), int(line[86:88]), int(line[88:90])
                v = float(line[102:107])
            except ValueError:
                continue  # entries without position / magnitude (novae, removed objects)
            bv_s = line[109:114].strip()
            bv = float(bv_s) if bv_s else None
            ra = (rah + ram / 60.0 + ras / 3600.0) * 15.0
            dec = sign * (ded + dem / 60.0 + des / 3600.0)
            stars.append((int(line[0:4]), ra, dec, v, bv, line[4:14].strip()))
    return stars

def unit(ra, dec):
    r, d = math.radians(ra), math.radians(dec)
    return (math.cos(d) * math.cos(r), math.cos(d) * math.sin(r), math.sin(d))
