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

## The one exception: the Frame tab

The Frame tab's top-right toolbar is **not** a `GlassToolbar`. It uses **live AGSL refraction**
(`Glass.apply(view, glassBackdrop, radius)` re-refracts the moving slideshow every frame) plus the
tab-fan scaling (`applyChromeScale`). Its dropdowns use `openMorph`/`showChoiceMorph`, which are the
live-refracting sibling of `MenuCard`. This is deliberate: only the Frame sits over a moving backdrop.
It stays bespoke in `SlideshowActivity`, and it is the behavior the other pieces were built to match.

The menu **rows and heading are shared**, though: `MenuCard.row()` and `MenuCard.titleView()` are the
one definition of a check-row and title, used by both `MenuCard.show()` (static glass) and the Frame's
`choiceRow` / choice title (live glass). So the two card looks can't drift; only the glass backing and
the scale/dismiss engine differ.

## Settings-as-data

`SettingsActivity` is declared, not hand-built: `buildSections()` returns a `List<SettingsSection>`
of `Setting` objects (`Toggle`, `Choice`, `Slider`, `TimePick`, `Action`, `Custom`), and
`renderSettings()` draws them with the shared row helpers (see `SettingsModel.kt`). **Adding a setting
is a new entry in `buildSections()`** — no new view code. Common rows persist **live** through their
`set` lambda the moment they change (iOS-style); only the two free-text fields (weather location,
local folders) defer to `save()` on Close/idle. `Custom` is the escape hatch for composite/async rows
(text fields, Storage, Updates, AirPlay).

## Deferred (next steps)

1. **Full morph-engine merge** — the row/title are already shared (above). The remaining step is to give
   `MenuCard` an optional live-glass backing so `openMorph` / `showChoiceMorph` collapse into it entirely
   and the Frame's dropdowns, brightness and Wi-Fi all route through one engine. Deferred as higher-risk:
   the Frame can't be screenshotted, and its live-refraction lifecycle is deeply coupled.
2. **Live mode for `GlassToolbar`** — an opt-in `applyLiveGlass(backdrop, radius)` so the Frame's
   toolbar can adopt the component too.
