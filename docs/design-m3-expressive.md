# VMable: design notes (Material 3 Expressive)

Updated on 2026-12-27 for version 0.1.11 and the new icon. Sources read on 2026-11-29: m3.material.io (Expressive blog, motion physics, corner-radius scale,
navigation rail guidelines, breakpoints) and developer.android.com (Compose Material3 1.5.0 notes/API).

## Rules for this app (Material 3 Expressive ONLY)
- Theme: `MaterialExpressiveTheme` (material3 1.5.0). Dynamic color on API 31+, light + dark.
- Motion: `MotionScheme.expressive()` app-wide. Spatial specs (bounds/offset/corner/rotation) =
  `motionScheme.*SpatialSpec()`; color/alpha = `*EffectsSpec()`. Fast = small (buttons/switches),
  default = partial-screen (rail, sheets), slow = full-screen.
- Shape scale (dp): none 0, xs 4, s 8, m 12, l 16, l-increased 20, xl 28, xl-increased 32, xxl 48, full.
  Nested shapes use optical roundness: inner = outer − padding. No wild shapes on text-dense containers;
  `MaterialShapes` only for decorative/hero elements (e.g., VM status badge), sparingly.
- Typography: baseline scale + `*Emphasized` styles for headlines, key numbers, primary actions.
- Color: contrast between primary/secondary/tertiary roles to rank actions; on-X content on X.
- Containment: group related controls into containers; brightest surface for the most important content.
- Hero moments: max 1–2. Ours is one: Ubuntu on the first page, with its state as a `MaterialShapes` badge, its start button,
  and the loading indicator while it starts or stops.

## Layout (OPPO Pad 3 Pro: 3000×2120 px, ~304 dpi → landscape ≈ 1580×1115 dp = Large breakpoint)
- Breakpoints: compact <600, medium 600–839, expanded 840–1199, large 1200–1599, xl ≥1600 dp.
- Destinations: Ubuntu, Apps, Customize, Storage, Performance, Settings, VMs. Everything about emulated machines is behind the last one,
  in tabs (Machines, ISO library, USB, Settings).
- Navigation: `WideNavigationRail` on medium+ (collapsed 3–7 items, menu on top, items center-aligned on tablets, short
  labels, never truncate/shrink labels); expanded by default only from 1600 dp. Navigation bar in compact windows (phones,
  split screen), with five items: Customize and Performance are reached from the first page there. Never rail + bar together.
- Panes: 2 panes at expanded/large, 1 at compact/medium. The first page is a "supporting pane" layout (the figures beside it,
  360 dp wide); Settings and Machines are list-detail; Apps, Customize and Storage are a "feed" (staggered grid of cards).
- Desktop screen = immersive single pane without navigation; a small button opens a floating toolbar.
- Its cast button is a plain icon button like the others, with the filled icon while a second screen is connected, and is left out where
  Android has no page for casting ([cast button](https://developers.google.com/cast/docs/design_checklist/cast-button)).
- Language is a page of Settings, and has a shortcut on the first page: a segmented list with radio buttons (one choice), the trailing icon says
  that a language is downloaded first.
- Keep text 40–60 chars per line; large touch targets (≥48dp).

## Components in use
WideNavigationRail, NavigationBar, PrimaryTabRow, ButtonGroup, SplitButtonLayout, MediumExtendedFloatingActionButton,
HorizontalFloatingToolbar (on the desktop), VerticalFloatingToolbar (the camera's zoom on tablets), LinearWavyProgressIndicator, LoadingIndicator, ContainedLoadingIndicator,
MaterialShapes (badges), MediumFlexibleTopAppBar (log page), NavigableListDetailPaneScaffold, LazyVerticalStaggeredGrid.

## App icon
- Shape: a V of two round strokes that overlap, and a dot. The long stroke is the desktop, the short one the device, the dot the finger that
  touches it.
- An adaptive icon of 108 dp with three layers: a flat background, the drawing inside the middle 66 dp, and a one-colour version for
  themed icons. No shadow, outline or mask of our own; the launcher cuts the shape.
- Two overlapping parts at most, simple geometry, nothing skewed. No parts of the logos of Ubuntu, Windows or Android.
- The notification icon is the same drawing in one colour. Source for other uses: `docs/images/icon.svg`.
- Read for it: [adaptive icons](https://developer.android.com/develop/ui/views/launch/icon_design_adaptive),
  [Google Play's icon rules](https://developer.android.com/distribute/google-play/resources/icon-design-specifications),
  [product icons](https://m2.material.io/design/iconography/product-icons.html).
