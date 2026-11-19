#!/usr/bin/env python3
"""Copies the play pack to a public staging dir, dropping private additions (LOTR mod block IDs).

  public_pack.py <pack-dir> <staging-dir>
"""
import re
import shutil
import sys

PRIVATE_TOKEN = re.compile(r"(?<![^\s=])lotr:\S+[ \t]*")


def clean_block_properties(text):
    out = []
    for line in text.split("\n"):
        if "lotr:" not in line:
            out.append(line)
            continue
        cont = line.rstrip().endswith("\\")
        body = PRIVATE_TOKEN.sub("", line).rstrip()
        if re.fullmatch(r"\s*\\?", body):           # only private tokens on a continuation line
            if not cont and out and out[-1].rstrip().endswith("\\"):
                out[-1] = out[-1].rstrip()[:-1].rstrip()  # it ended a chain: end the chain one line earlier
            continue
        if re.fullmatch(r"\s*block\.\d+\s*=\s*", body):  # whole entry was private
            continue
        out.append(body)
    return "\n".join(out)


def main():
    src, dst = sys.argv[1:]
    shutil.rmtree(dst, ignore_errors=True)
    shutil.copytree(src, dst)
    p = f"{dst}/shaders/block.properties"
    with open(p, encoding="utf-8", newline="") as f:
        text = f.read()
    cleaned = clean_block_properties(text)
    if "lotr" in cleaned.lower():
        sys.exit("private references left in block.properties")
    with open(p, "w", encoding="utf-8", newline="") as f:
        f.write(cleaned)


if __name__ == "__main__":
    main()
