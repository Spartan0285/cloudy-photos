# Liquid-Glass / Chrome Consistency Audit

_Audit only — no code was changed. This is the fix plan._

Cloudy Photos has a signature "liquid glass / chrome" button treatment. It is applied
**correctly on the Frame, Library, Widgets, Settings and AirPlay screens**, but the
**Shared Album** screen diverges: its text buttons are drawn as **ovals** (stretched
ellipses) instead of **pills**, and the glass rim glow doesn't line up (or is missing in
light mode). This document records the canonical rules, every deviation, and a prioritized
fix list.

---

## Design baseline (the canonical rules)

Inferred from the reference-good chrome (`FrameTabsView`, `SlideshowActivity`,
`GalleryActivity`'s viewer, `MenuCard`, `IosAlert`, `WidgetsActivity`). The system has two
layers: a **shape**, a **glass fill**, and (over photos) a **rim glow**.

| Chrome type | Shape | Fill | Rim glow |
|---|---|---|---|
| Round icon button **over a photo** | circle (square view + oval drawable) | `circle_glass` (dark) / `Glass.circle(true)` (light) | `GlassEdgeDrawable(density, -1f, 0.5f)` as `foreground`, **dark mode only** |
| Round icon button, **live refracting** (slideshow) | circle | `Glass.apply(…, radius = box/2)` (AGSL) | `GlassEdgeDrawable` on the wrap |
| Multi-action **toolbar / pill** over a photo | true pill (radius = height/2) | `tabbar_capsule` (dark) / `Glass.capsule(h/2, true)` (light) | `GlassEdgeDrawable(-1f, 0.5f)` |
| Multi-action pill, **live refracting** (slideshow quick bar) | true pill | `Glass.apply(…, radius = h/2)` | `GlassEdgeDrawable` on the wrap |
| **Text / label button** (Select, Hide/Show, Close) | **true pill, radius = height/2** | `Glass.glow(radius)` where there's no photo (Settings/AirPlay); a dark glass pill + glow where there is | glow when over a photo |
| Card / dropdown / morph card | rounded rect (~18–22dp) | `menu_card` / `Glass.glow(radius)` / `Glass.apply` | rim is baked into `Glass.glow`; `GlassEdgeDrawable` optional |
| Selected segment / tab | pill | `tab_focus_pill` (dark) / white pill (light) | — |
| iOS alert | very-rounded card (28dp) | `Glass.glow` (dark) / local light card | — |

**Key rules the fixes must honor**

1. **A text button is a _pill_, never an oval.** A pill = a rounded rectangle whose corner
   radius equals half its height (`reaction_pill.xml`/`tabbar_capsule.xml` are the pattern:
   `radius = 100dp`/`44dp`, clamped to half-height). An **oval** (`<shape android:shape="oval">`,
   i.e. `circle_glass.xml` and `Glass.circle`) is only correct on a **square** view (a 44×44
   icon button), where it renders as a circle. Put an oval drawable on a wider-than-tall text
   button and you get a stretched ellipse with bulging sides — the exact "Select looks wrong"
   bug.
2. **The rim glow and the fill must be the same shape.** `GlassEdgeDrawable(-1f, …)` always
   draws a **pill** rim (radius = height/2). If the fill underneath is an oval, the glow
   corners float off the fill. So glow ⇒ pill fill.
3. **Light mode keeps the glow story.** Round buttons swap to `Glass.circle(true)` and drop the
   `GlassEdgeDrawable` (the light circle has its own rim) — that's the app's intentional
   convention. A **pill text button** in light mode should use `Glass.capsule(h/2, true)`, not
   `Glass.circle(true)` (which is still an oval).

**Where the codebase disagrees with itself (Adam to pick the standard)**

- There is **no dark "text-pill" fill token**. `circle_glass` (oval) is being misused as one.
  Two orphaned drawables that look purpose-built for exactly this already exist and are
  **unused anywhere**: `chrome_bar.xml` (dark pill, `#D91C1C1E` + hairline rim) and
  `chrome_circle.xml` (dark circle, same fill). Recommend adopting `chrome_bar` as the canonical
  text-pill fill (or add a small `pill_glass.xml`), and either wire or delete the orphans.
- `tab_selected.xml` is also defined but unused (the live selected-pill is `tab_focus_pill`).

---

## Findings by screen

### 1. Shared Album detail — `AlbumDetailActivity.kt` + `activity_album_detail.xml`  ⚠️ the problem screen

| # | Element | Where | Now | Should be | Fix |
|---|---|---|---|---|---|
| 1.1 | **`selectBtn`** ("Select"/"Done") | `activity_album_detail.xml:58-69`; dark glow set `AlbumDetailActivity.kt:122`; light bg `AlbumDetailActivity.kt:135` | `background=@drawable/circle_glass` (**oval**) + `paddingHorizontal=16dp paddingVertical=10dp` + 16sp text ⇒ a stretched ellipse. Dark mode adds a **pill** glow (`:122`) over the oval fill ⇒ shapes don't match. Light mode uses `Glass.circle(true)` (**oval**) and sets `foreground=null` ⇒ **no glow at all**. | A **pill**: radius = height/2, glass fill, pill rim glow (dark); `Glass.capsule(h/2, true)` (light). | In the XML replace `circle_glass` with a pill fill (`chrome_bar`/new `pill_glass`). Keep the `:122` glow. At `:135` replace `Glass.circle(true)` with `Glass.capsule(height/2f, true)`. |
| 1.2 | **`viewerHide`** ("Hide"/"Show", full-screen viewer) | `activity_album_detail.xml:220-231`; glow `AlbumDetailActivity.kt:336` | `background=@drawable/circle_glass` (**oval**) + `paddingHorizontal=16dp paddingVertical=10dp` + 16sp text ⇒ stretched ellipse; pill glow over an oval fill. | A **pill** (radius = height/2) with matching glow. Better: an **icon in a glass capsule**, to match the Library viewer (see 1.3). | Same pill swap as 1.1. (Viewer stays dark, so no light-mode branch needed.) |
| 1.3 | **Viewer chrome shape** vs Library viewer | `activity_album_detail.xml:190-232` vs `activity_gallery.xml:207-258` | Album viewer = a round `viewerBack` + a **standalone oval text** `viewerHide`, no info button, no shared capsule. | Library viewer = round `viewerBack` + a **unified `Glass.capsule` toolbar** (`viewerActions`) holding **icon** buttons (info + eye) with one shared glow. | Medium refactor: give the album viewer the same `viewerActions` capsule (an `ic_info` + `ic_eye_slash` pair), or at minimum make `viewerHide` a pill (1.2). |

Round **icon** buttons on this screen are already correct: `back`, `filterChip`, `moreBtn`,
`viewerBack` are 44×44 with `circle_glass` + glow (`:120-122`, `:335`), light-mode swap to
`Glass.circle(true)` (`:132-133`) — all consistent with the baseline.

### 2. Library / Albums grid + viewer — `GalleryActivity.kt` + `activity_gallery.xml`  ✅ reference-good

- `filterChip` (`activity_gallery.xml:87-99`, glow `GalleryActivity.kt:210`, light `:214`): correct circle.
- Viewer `viewerBack` round + `viewerActions` **capsule** of icon buttons (`activity_gallery.xml:207-258`;
  `Glass.circle`/`Glass.capsule` + glow at `GalleryActivity.kt:826-829`): **this is the canonical
  viewer-toolbar** that the Album viewer should match.
- Info/morph card `Glass.glow(dp(20), light)` (`:896`): correct.
- `FrameTabsView` / `ViewSwitcherBar`: correct pills with `tabbar_capsule` + glow (light swaps to
  `Glass.capsule`/segmented track).
- _Note (not a bug):_ in light mode the filter circle drops its glow (`:215`) — intentional app
  convention; keep it, but apply the same reasoning to the pill fixes above.

### 3. Frame / slideshow — `SlideshowActivity.kt` + `activity_slideshow.xml`  ✅ reference-good

- Settings / play / mute round buttons and the duration/transition/brightness/Wi-Fi **quick pill**
  use live `Glass.apply` (radius = box/2 for circles, h/2 for the pill: `:448-450`, `:478`) with
  `GlassEdgeDrawable` glows (`:197-200`). Morph cards use `Glass.apply` at the card radius. All
  correct; this is the gold standard.
- `hintAdd` onboarding CTA (`activity_slideshow.xml:448-456`) uses `btn_blue` (filled blue,
  14dp) — a different component (iOS filled action button), not glass chrome. Fine; consistent
  with `AddAlbumSheet`'s blue button.

### 4. Settings — `SettingsActivity.kt` + `activity_settings.xml`  ✅ mostly, 1 minor

- **`closePill()`** (`:157-165`, `:184`, `:217`): `Glass.glow(dp(19))` text pill, radius ≈ height/2 —
  correct no-backdrop pill (fill + rim + sheen baked in). This is the right pattern for the Album
  Select fix too.
- Grouped rows / single-row-group full pill (`:437-448`), custom `IosSwitch`, `IosAlert`
  (`Glass.glow` dark / light card): all consistent with iOS grouped lists.
- **Minor (4.1):** the Device-section **ghost buttons** (`ghostButton`, `:726-734`: Open Android
  Settings, Developer options, Restart Frame, Power Off, Reset) use a **stock Android `Button`**
  with a `GradientDrawable` fill and `stateListAnimator = null`. Visually close, but it still
  carries default `Button` ripple/padding semantics unlike the app's hand-built `TextView`
  controls. Low priority: convert to a styled `TextView` for ripple/elevation parity.

### 5. Widgets — `WidgetsActivity.kt`  ✅ reference-good

- The **Edit pill ⇄ Done circle** morph (`:188-225`, glass `:837`) uses a measured pill with
  `Glass.apply` + `GlassEdgeDrawable` glow — correct, mirrors the slideshow. Cards and the
  action-sheet Cancel pill are consistent.

### 6. AirPlay (beta) — `AirPlayActivity.kt`  ✅ consistent

- `closePill()` (`:150-158`) matches Settings' `Glass.glow(dp(19))` pill. `betaChip` is a small
  amber badge (not a button). Rows reuse the Settings grouped-list style. No glass-button
  deviations.

### 7. Shared custom views

- `FrameTabsView`, `ViewSwitcherBar`, `MenuCard`, `IosAlert`: all canonical (see above).
- _Global cleanup:_ orphaned drawables `chrome_bar.xml`, `chrome_circle.xml`, `tab_selected.xml`
  are unused. `chrome_bar` is a ready-made dark text-pill fill — adopt it for the fixes, or delete.

---

## Count of inconsistencies by screen

| Screen | Clear button bugs | Structural / minor | Notes |
|---|---|---|---|
| **Shared Album detail** | **2** (Select pill, Hide/Show pill) | 1 (viewer-chrome unification) | the problem screen |
| Library / Albums | 0 | 0 | reference-good |
| Frame / slideshow | 0 | 0 | gold standard |
| Settings | 0 | 1 (stock `Button` ghost buttons) | — |
| Widgets | 0 | 0 | reference-good |
| AirPlay | 0 | 0 | — |
| Global (drawables/helper) | — | 2 (3 orphaned drawables; no shared pill helper) | — |

---

## Prioritized fix list

**P0 — quick wins (the visible Shared Album problems)**
1. **Album "Select" button → pill + glow** (Finding 1.1). XML: swap `circle_glass` → a pill fill
   (`chrome_bar` or a new `pill_glass.xml`); keep the dark glow at `AlbumDetailActivity.kt:122`;
   change light-mode `Glass.circle(true)` → `Glass.capsule(height/2f, true)` at `:135`. Smallest,
   highest-impact change.
2. **Album viewer "Hide/Show" button → pill + glow** (Finding 1.2). Same drawable swap; viewer is
   dark-only.

**P1 — consistency hardening**
3. **Shared pill-button helper** so this can't recur. Add a `glassPill(view, light)` (fill +
   pill `GlassEdgeDrawable` glow, themed) next to the existing `glow` lambda, and use it for
   Select, Hide/Show, and the Settings/AirPlay `closePill`. Prevents the next oval.
4. **Unify the Album viewer chrome with the Library viewer** (Finding 1.3): give it the
   `Glass.capsule` `viewerActions` toolbar with icon buttons (info + eye), matching
   `activity_gallery.xml`.

**P2 — cleanup (not user-visible or very subtle)**
5. Settings ghost buttons: stock `Button` → styled `TextView` (Finding 4.1).
6. Adopt or delete the orphaned `chrome_bar` / `chrome_circle` / `tab_selected` drawables (tie this
   to P0: adopting `chrome_bar` is the cleanest fill for the pill fixes).

---

**Recommendation on a shared pill-button helper: yes.** The two Album bugs are the same mistake
(an oval drawable on a text view) and the correct pill treatment already exists in three forms
(`closePill`'s `Glass.glow`, the `tabbar_capsule` + `GlassEdgeDrawable` pills, `Glass.capsule`). A
single themed `glassPill()` helper would collapse those into one call site and stop the pattern
from drifting again.
