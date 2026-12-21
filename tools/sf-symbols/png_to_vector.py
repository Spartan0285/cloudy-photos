#!/usr/bin/env python3
"""Trace a high-res black-on-transparent symbol PNG into an Android <vector>.

Usage: png_to_vector.py in.png out.xml [size_dp] [color]
Uses potracer; normalizes (uniform scale, centered) to size_dp viewport.
"""
import sys
import numpy as np
from PIL import Image
import potrace

def main():
    inp, outp = sys.argv[1], sys.argv[2]
    size = float(sys.argv[3]) if len(sys.argv) > 3 else 24.0
    color = sys.argv[4] if len(sys.argv) > 4 else "#FFFFFF"

    im = Image.open(inp).convert("RGBA")
    a = np.array(im)[:, :, 3]
    mask = a > 96  # alpha threshold
    if not mask.any():
        print("EMPTY", inp); sys.exit(1)

    H_img, W_img = mask.shape
    bmp = potrace.Bitmap(mask)
    path = bmp.trace(turdsize=2, alphamax=1.0, opttolerance=0.2)

    ys, xs = np.where(mask)
    minx, maxx = xs.min(), xs.max()
    miny, maxy = ys.min(), ys.max()
    w = maxx - minx + 1
    h = maxy - miny + 1

    def curve_bbox(curve):
        xs2 = [curve.start_point.x]; ys2 = [curve.start_point.y]
        for s in curve:
            if not s.is_corner:
                xs2 += [s.c1.x, s.c2.x]; ys2 += [s.c1.y, s.c2.y]
            else:
                xs2 += [s.c.x]; ys2 += [s.c.y]
            xs2 += [s.end_point.x]; ys2 += [s.end_point.y]
        return min(xs2), min(ys2), max(xs2), max(ys2)

    # potracer emits the full-image frame as an extra contour; drop any curve
    # whose bbox covers ~the whole image.
    curves = [c for c in path
              if not (lambda b: (b[2]-b[0]) >= 0.95*W_img and (b[3]-b[1]) >= 0.95*H_img)(curve_bbox(c))]
    scale = (size * 0.90) / max(w, h)
    offx = (size - w * scale) / 2 - minx * scale
    offy = (size - h * scale) / 2 - miny * scale

    def fx(x): return round(x * scale + offx, 3)
    def fy(y): return round(y * scale + offy, 3)

    out = []
    for curve in curves:
        start = curve.start_point
        out.append(f"M{fx(start.x)},{fy(start.y)}")
        for seg in curve:
            if seg.is_corner:
                c = seg.c; e = seg.end_point
                out.append(f"L{fx(c.x)},{fy(c.y)}L{fx(e.x)},{fy(e.y)}")
            else:
                c1 = seg.c1; c2 = seg.c2; e = seg.end_point
                out.append(f"C{fx(c1.x)},{fy(c1.y)} {fx(c2.x)},{fy(c2.y)} {fx(e.x)},{fy(e.y)}")
        out.append("Z")

    path_data = "".join(out)
    xml = f'''<vector xmlns:android="http://schemas.android.com/apk/res/android"
    android:width="{int(size)}dp"
    android:height="{int(size)}dp"
    android:viewportWidth="{int(size)}"
    android:viewportHeight="{int(size)}">
    <path
        android:fillColor="{color}"
        android:pathData="{path_data}" />
</vector>
'''
    open(outp, "w").write(xml)
    print("WROTE", outp, "curves:", len(list(path)), f"bbox={w}x{h}")

if __name__ == "__main__":
    main()
