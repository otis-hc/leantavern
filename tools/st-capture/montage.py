#!/usr/bin/env python3
"""Lays screenshots side by side: montage.py out.png a.png b.png ... (all scaled to the first's height)."""
import sys
from PIL import Image

images = [Image.open(p).convert("RGB") for p in sys.argv[2:]]
h = images[0].height
images = [i if i.height == h else i.resize((round(i.width * h / i.height), h), Image.LANCZOS) for i in images]
out = Image.new("RGB", (sum(i.width for i in images) + 8 * (len(images) - 1), h), "white")
x = 0
for i in images:
    out.paste(i, (x, 0))
    x += i.width + 8
out.save(sys.argv[1])
