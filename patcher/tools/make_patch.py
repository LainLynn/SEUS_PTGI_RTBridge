#!/usr/bin/env python3
"""Builds the RTBridge delta for SEUS PTGI HRR Test 2.1 GFME 1.22 RC1.

The delta carries no SEUS/GFME text. Every output byte that exists anywhere in the GFME 1.22 tree is encoded as a
COPY reference (file, offset, length) into the user's own GFME output; only bytes that are not found there (our code)
are stored as literals. By construction no MIN_COPY-byte run inside a literal occurs anywhere in the GFME tree.

  make_patch.py <gfme-1.22.zip> <our-pack-dir> <out.delta> [--report report.txt]

Format (all integers big-endian, see Delta.java in the installer):
  magic "IDLSSD1\\0"
  32 bytes  SHA-256 of the GFME 1.22 zip this applies to
  u32       number of source files, then per source: utf path, 32-byte SHA-256
  u32       number of output files, then per output: utf path, 32-byte SHA-256 of the result, u32 op count, ops:
              0x01 COPY    u32 source index, u32 offset, u32 length
              0x02 LITERAL u32 length, bytes
  utf = u16 length + UTF-8 bytes
"""
import hashlib
import os
import struct
import sys
import zipfile

MIN_COPY = 12          # shortest run encoded as a copy; literals never contain a run this long from GFME
MAX_CANDIDATES = 64    # positions checked per k-gram lookup


def sha(b):
    return hashlib.sha256(b).digest()


def utf(s):
    b = s.encode("utf-8")
    return struct.pack(">H", len(b)) + b


class Corpus:
    def __init__(self, files):
        self.names = sorted(files)
        self.data = [files[n] for n in self.names]
        self.index = {}
        for si, d in enumerate(self.data):
            if self.names[si].endswith(".png"):
                continue  # binary: only ever copied whole
            for off in range(0, len(d) - MIN_COPY + 1):
                lst = self.index.setdefault(d[off:off + MIN_COPY], [])
                if len(lst) < MAX_CANDIDATES:
                    lst.append((si, off))

    def longest(self, out, i, prefer):
        """Longest match of out[i:] in the corpus; prefer = (source index, expected offset) to keep copies contiguous."""
        key = out[i:i + MIN_COPY]
        if len(key) < MIN_COPY:
            return None
        cands = self.index.get(key)
        if not cands:
            return None
        if prefer is not None:
            ps, po = prefer
            if ps is not None and out[i:i + MIN_COPY] == self.data[ps][po:po + MIN_COPY]:
                cands = [(ps, po)] + cands
        best = None
        n = len(out)
        for si, off in cands:
            d = self.data[si]
            l = MIN_COPY
            m = min(n - i, len(d) - off)
            while l < m and out[i + l] == d[off + l]:
                l += 1
            if best is None or l > best[2]:
                best = (si, off, l)
        return best


def encode(out, corpus, same_src):
    ops = []
    lit = bytearray()
    i = 0
    prefer = (same_src, 0) if same_src is not None else None
    while i < len(out):
        m = corpus.longest(out, i, prefer)
        if m is None:
            lit.append(out[i])
            i += 1
            continue
        if lit:
            ops.append(("L", bytes(lit)))
            lit = bytearray()
        si, off, l = m
        if ops and ops[-1][0] == "C" and ops[-1][1] == si and ops[-1][2] + ops[-1][3] == off:
            ops[-1] = ("C", si, ops[-1][2], ops[-1][3] + l)
        else:
            ops.append(("C", si, off, l))
        prefer = (si, off + l)
        i += l
    if lit:
        ops.append(("L", bytes(lit)))
    return ops


def main():
    args = sys.argv[1:]
    report = None
    if "--report" in args:
        k = args.index("--report")
        report = args[k + 1]
        del args[k:k + 2]
    gfme_zip, pack_dir, out_path = args

    gfme_bytes = open(gfme_zip, "rb").read()
    src = {}
    with zipfile.ZipFile(gfme_zip) as z:
        for info in z.infolist():
            if not info.is_dir():
                src[info.filename] = z.read(info)
    dst = {}
    for root, _, files in os.walk(pack_dir):
        for f in files:
            p = os.path.join(root, f)
            dst[os.path.relpath(p, pack_dir).replace(os.sep, "/")] = open(p, "rb").read()

    corpus = Corpus(src)
    blob = bytearray(b"IDLSSD1\0")
    blob += sha(gfme_bytes)
    blob += struct.pack(">I", len(corpus.names))
    for n, d in zip(corpus.names, corpus.data):
        blob += utf(n) + sha(d)
    blob += struct.pack(">I", len(dst))

    rep = []
    total_lit = total_copy = 0
    for path in sorted(dst):
        out = dst[path]
        same = corpus.names.index(path) if path in src else None
        if same is not None and src[path] == out:
            ops = [("C", same, 0, len(out))] if out else []
        else:
            ops = encode(out, corpus, same)
        blob += utf(path) + sha(out) + struct.pack(">I", len(ops))
        lits = []
        for op in ops:
            if op[0] == "C":
                blob += struct.pack(">BIII", 1, op[1], op[2], op[3])
                total_copy += op[3]
            else:
                blob += struct.pack(">BI", 2, len(op[1])) + op[1]
                total_lit += len(op[1])
                lits.append(op[1])
        if lits:
            rep.append((path, path in src, lits))

    with open(out_path, "wb") as f:
        f.write(blob)

    print(f"{len(dst)} files, {total_copy} bytes copied from GFME, {total_lit} literal bytes, delta {len(blob)} bytes")
    if report:
        with open(report, "w", encoding="utf-8", errors="replace") as f:
            f.write(f"Literal bytes stored in the delta: {total_lit} (copied from user's GFME: {total_copy})\n")
            f.write(f"No {MIN_COPY}-byte run inside any literal occurs in the GFME 1.22 tree.\n\n")
            for path, existed, lits in rep:
                f.write(f"=== {path} ({'modified' if existed else 'new'}), {sum(map(len, lits))} literal bytes\n")
                for l in lits:
                    f.write(l.decode("utf-8", "replace"))
                    f.write("\n--------\n")


if __name__ == "__main__":
    main()
