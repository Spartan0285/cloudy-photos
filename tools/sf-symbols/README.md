# SF Symbols → Android vector drawables

Converts real Apple SF Symbols into Android `<vector>` drawables, so the app's
icons match iOS exactly. Personal-use only (SF Symbols are Apple-licensed).

Pipeline: `RenderPNG.swift` uses AppKit `NSImage(systemSymbolName:)` to render each
symbol to a hi-res (1024pt) PNG; `png_to_vector.py` traces it with potrace and
normalizes to a 24-unit viewport. `gen_icons.sh` ties it together — edit its MAP
(drawable | SF Symbol name | hex color | display dp) and run.

Setup:
    python3 -m venv venv && ./venv/bin/pip install fonttools pymupdf numpy pillow potracer
    ./gen_icons.sh ../../app/src/main/res/drawable
