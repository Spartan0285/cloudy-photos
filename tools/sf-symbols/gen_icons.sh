#!/bin/bash
# Regenerate Android vector drawables from real SF Symbols.
# Requires: Xcode (swiftc) + a python venv with: fonttools pymupdf numpy pillow potracer
# Usage: edit the MAP below (drawable|symbolName|hexColor|dp), then run from this dir:
#   ./gen_icons.sh /path/to/app/src/main/res/drawable
# How it works: AppKit renders each SF Symbol to a hi-res PNG (NSImage systemSymbolName),
# potrace traces it to a clean vector, normalized to a 24-unit viewport.
set -e
DST="${1:?usage: gen_icons.sh <drawable-dir>}"
PY="${PY:-./venv/bin/python}"
swiftc -O RenderPNG.swift -o renderpng
MAP="ic_add|plus|#FFFFFF|26
ic_albums|rectangle.stack|#FFFFFF|24
ic_check|checkmark|#0A84FF|22
ic_chevron|chevron.right|#8E8E93|14
ic_chevron_left|chevron.left|#FFFFFF|22
ic_eye_slash|eye.slash|#FFFFFF|24
ic_frame|photo|#FFFFFF|24
ic_gear|gearshape.fill|#FFFFFF|24
ic_more|ellipsis|#FFFFFF|22
ic_paste|doc.on.clipboard|#FF0A84FF|20
ic_pause|pause.fill|#FFFFFF|20
ic_play|play.fill|#FFFFFF|20
ic_timer|timer|#FFFFFF|20
ic_transition|square.on.square|#FFFFFF|20
ic_library|square.grid.2x2|#FFFFFF|24
ic_filter|line.3.horizontal.decrease|#FFFFFF|22"
mkdir -p png
SYMS=$(echo "$MAP" | awk -F'|' 'NF{print $2}')
./renderpng png medium 1024 $SYMS
echo "$MAP" | while IFS='|' read -r dw sym col dp; do
  [ -z "$dw" ] && continue
  $PY png_to_vector.py "png/$sym.png" "/tmp/_$dw.xml" 24 "$col"
  sed -E "s|\"24dp\"|\"${dp}dp\"|g" "/tmp/_$dw.xml" > "$DST/$dw.xml"
done
echo "done -> $DST"
