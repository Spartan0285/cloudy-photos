# Toolbar & menu system

The shared UI foundation for chrome (toolbars, buttons, dropdowns). The goal: **adding an icon or a
setting is a one-place change**, and every toolbar looks and animates alike. The Frame tab is the
visual reference; everything else is built from these pieces.

## The pieces

| Piece | What it is | Use for |
|---|---|---|
| **`GlassToolbar`** (view) | A horizontal capsule that owns its glass fill + rim glow. Use in XML around `ImageView` buttons, or `addIcon(...)` in code. `light` themes it; default dark. | Any multi-icon toolbar (Filter/More, the viewer's info+eye). |
| **`Glass.glassCircle(view, light)`** | Round glass icon button: circle fill + rim glow (dark) / light circle (light). | Single round buttons (back, filter, viewer back). |
| **`Glass.glassPill(view, light)`** | True-pill glass **text** button: pill fill + pill glow (dark) / light pill (light). Never an oval. | Text buttons (Select, Close). |
| **`MenuCard.show(anchor, labels, selected, title, onPick)`** | The shared dropdown. A frosted glass card that **grows out of the anchor** (the toolbar becomes the card) and fades the anchor, matching the Frame's `openMorph`. | Every dropdown/picker (Library filter, Album Filter/More, Settings pickers). |

Round/pill/capsule glass tokens all come from `Glass` (`circle`, `pill`, `capsule`, `glow`) so the
fills and radii stay consistent. `GlassEdgeDrawable(density, -1f, 0.5f)` is the pill rim glow.

## Adding things

- **An icon to a toolbar** — drop an `ImageView` child inside the `GlassToolbar` in XML (or call
  `addIcon`), then wire its click. The glass capsule stretches automatically; no per-screen glass code.
- **A round button** — add the `ImageView`, call `Glass.glassCircle(view, light)`. In light mode also
  tint the glyph: `view.imageTintList = ColorStateList.valueOf(Theme.icon(true))`.
- **A choice setting (dropdown)** — call `MenuCard.show(anchor, labels, currentIndex, title = "…") { i -> … }`.
  It themes, animates and checks the current row for you. Anchor it to the toolbar/button it belongs to.

## Theming

Browse screens (Library, Albums, Settings) follow the light/dark toggle: pass `light` to
`glassCircle` / `glassPill` and set `GlassToolbar.light`, and tint glyphs with `Theme.icon(light)`.
The full-screen **viewers stay dark always** — pass `light = false` (the default).

## Frame controls and menus

The Frame starts with a neutral gradient and a thin edge highlight. Sample each
still once on an 8 × 8 grid, weighting the two photos equally on a paired slide.
Blend 24% of the sampled color into the dark material. Interpolate the color
stops with the slideshow transition and keep opacity and edge highlights fixed.
An open menu follows the toolbar. A video holds its poster tint or the neutral
finish throughout playback. Settings surfaces stay independent of photo colors.
Keep the toolbar unified and preserve its existing morph into each card.

Use `MenuCard.titleView` for the 15 sp heading with an 18 dp leading inset.
`MenuCard.row` reserves a checkmark column and starts the 19 sp choices at
48 dp. Run footer separators across the full card. In short landscape layouts,
keep the heading and footer pinned while the choices scroll.

The tab bar measures each single-line label at its expanded width. Animate the
column width and reveal the label without reflowing its text.

## Settings surfaces

Use flat grouped backgrounds with 16 dp corners. Standard rows have a 56 dp
minimum height, 18 dp horizontal padding and 10 dp vertical padding. Allow
multi-line rows to grow. Keep one fixed 48 dp Close control above the scrolling
content while the large and compact titles crossfade.

## Settings-as-data

`SettingsActivity` is declared, not hand-built: `buildSections()` returns a `List<SettingsSection>`
of `Setting` objects (`Toggle`, `Choice`, `Slider`, `TimePick`, `Action`, `Custom`), and
`renderSettings()` draws them with the shared row helpers (see `SettingsModel.kt`). **Adding a setting
is a new entry in `buildSections()`** — no new view code. Common rows persist **live** through their
`set` lambda the moment they change (iOS-style); only the two free-text fields (weather location,
local folders) defer to `save()` on Close/idle. `Custom` is the escape hatch for composite/async rows
(text fields, Storage, Updates, AirPlay).
