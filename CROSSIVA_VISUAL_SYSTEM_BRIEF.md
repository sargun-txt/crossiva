# Crossiva Visual System Brief

**Purpose:** the visual and design grammar every Stitch or Figma exploration must follow *before* any screen is generated.
**Not** an audit and **not** a screen specification.

**Authority:**

| Topic | Source of truth |
|---|---|
| Product structure, screens, states, copy, security claims | `CROSSIVA_PRODUCT_UX_SPEC.md` |
| Visual grammar, tokens, materials, motion, Signal Field, theme architecture | **This document** |

This brief **supersedes** spec §12.2 (colour values) and §12.3 (typeface candidates), and updates Decision D9 (§8.5 below). Everything else in the spec stands.

**Lineage:** evolves the design language of [sargundeep-site](https://sargun-txt.github.io/sargundeep-site/) without copying its layout. Facts taken from the site's shipped CSS:
- Tokens `--bg #0b0a08`, `--paper #f3ede1`, `--ink`, `--ink-dim`, `--ink-faint`, `--line`, `--accent #ff5a1f`, `--accent-dim`, with a `data-theme="paper"` switch.
- Space Grotesk, JetBrains Mono, Source Serif 4.
- Mono uppercase labels with tracking 0.04 to 0.15em.
- Hairline-bordered capsule controls whose border and text take the accent on hover.
- Small radii (6 to 8 px).
- A fixed fractal-noise grain overlay at 3.5% opacity, overlay blend.
- The phrase "Signals becoming systems".

No code, assets or source files were changed while writing this brief.

---

## 1. Core design principles

1. **Signal over surface.** The only expressive object is the **Signal Field** (§13). Everything around it is quiet, flat and exact.
2. **Hierarchy is ink, not boxes.** Order comes from three ink levels, hairlines and spacing. A container is the last resort.
3. **Glass is for touching, not for reading.** Translucent material belongs to controls and chrome that float over content (§6). Content never sits in glass cards.
4. **Status is grammar, not decoration.** Every connection state has one fixed visual sentence: geometry first, words second, colour third (§12).
5. **Palette-independent quality.** The design must look finished in pure graphite. A theme adds atmosphere; it never rescues a layout (§15, §19).
6. **Native first, branded second.** Android behaves like an excellent Material app and Mac like an excellent menu-bar utility. The brand lives in tokens, the Signal Field, typography voices and copy, not in custom chrome.
7. **Calm in the background.** Ambient motion is slow, rare and pauses when unseen. Nothing loops for attention.
8. **Honest by construction.** No visual element may imply a security property the product doesn't have (§14).

---

## 2. Permanent Crossiva visual DNA

These survive every theme, platform and season:

| DNA element | Definition |
|---|---|
| **Three-voice typography** | *Label voice* (mono, uppercase, tracked) for metadata and section labels · *UI voice* (platform grotesk) for everything functional · *Editorial voice* (serif) for rare moments of identity |
| **Ink ladder** | Exactly three text levels: `ink`, `ink-dim`, `ink-faint`. Inherited from the site's `--ink / --ink-dim / --ink-faint` |
| **Hairline structure** | 1-physical-pixel rules and outlines define structure. Fills are tonal steps, never shadows |
| **The circle means signal** | Circles and arcs are reserved for the Signal Field, status beads and the brand mark. Content is rectangular. Capsules belong only to platform controls |
| **Signal Field** | The radial, misty, precise brand primitive (§13) |
| **Single accent** | One theme accent, used sparingly for focus, selection, primary emphasis and progress. Never for status |
| **Grain** | Fine fractal noise at ≤ 4% on atmospheric canvases only, the site's signature texture |
| **Arrow affordance** | "→" in label voice marks forward navigation links (as on the site), not on buttons |
| **Precision ticks** | Fine tick marks on Signal Field rings: the "instrument" detail |

---

## 3. Theme-variable properties

A theme may change **only** these:

| Property | Token group | Bounds |
|---|---|---|
| Accent hue/chroma | `accent.*` | Must pass §15.4 validation |
| Atmospheric colours | `atmos.a/b/c` | 2–3 hues; chroma capped (§15.4) |
| Mist field | `field.mist.*` (derived from atmos) | Opacity and luminance caps near QR (§13.6) |
| Glass tint | `glass.tint` | ≤ 10% alpha over system material |
| Glow | `field.glow` | ≤ 20% alpha; only inside the Signal Field |
| Editorial accent | `editorial.*` (serif colour, editorial rule colour) | Contrast AA on canvas |
| Neutral temperature | `neutral.*` ramp temperature (cool / neutral / warm) | Must keep the ink-ladder contrast ratios in §5 |
| Grain opacity | `grain.opacity` | 0–4% |

Everything else is fixed (§15.2).

---

## 4. Semantic token architecture

Three tiers. Screens and components reference **only tier 2 or tier 3**. Themes edit **only tier 1** plus the tier-2 aliases explicitly marked *theme-mappable*.

```
Tier 1 — PRIMITIVES (theme-owned)         Tier 2 — SEMANTIC ROLES (system-owned)         Tier 3 — COMPONENT (system-owned)
neutral.0 … neutral.1000  ─────────────►  canvas, surface.1-3, line.hairline/strong ──►  popover.bg, row.hover, sheet.bg …
                                           ink, ink.dim, ink.faint, ink.inverse
accent.base / .dim / .on  ─────────────►  accent, accent.dim, on.accent  (theme-mappable) ► button.primary.*, focus.ring, progress.fill
atmos.a / .b / .c         ─────────────►  field.mist.1-3, field.glow     (theme-mappable) ► signalField.*
editorial.ink / .rule     ─────────────►  editorial.text, editorial.rule (theme-mappable) ► onboarding.display, empty.title
glass.tintPrimitive       ─────────────►  glass.tint, glass.edge         (theme-mappable) ► control.glass.*
status.* (FIXED SET, not theme-owned) ──►  status.ok/away/attention/error/inactive + .container ► statusBead.*, attention.card.*
```

### 4.1 Naming

`{tier}.{role}.{variant}.{state}`, for example `surface.2`, `ink.dim`, `status.away.container`, `button.primary.bg.pressed`. Appearance (light/dark) is resolved by the token system. Components never branch on appearance.

### 4.2 Semantic role catalogue (tier 2)

| Group | Tokens |
|---|---|
| Canvas & surfaces | `canvas` · `surface.1` (grouped lists, sheets) · `surface.2` (hover/selected, inset) · `surface.3` (pressed, reduce-transparency glass fallback) |
| Lines | `line.hairline` · `line.strong` (focus-adjacent, dividers in dense tables) |
| Ink | `ink` · `ink.dim` · `ink.faint` · `ink.inverse` · `ink.disabled` |
| Accent | `accent` · `accent.dim` · `on.accent` · `focus.ring` |
| Status (fixed) | `status.ok` · `status.away` · `status.attention` · `status.error` · `status.inactive` · each with `.container` and `.on` |
| Field | `field.core` · `field.ring` · `field.tick` · `field.mist.1-3` · `field.glow` · `field.qrPlate` (fixed) · `field.qrModule` (fixed) |
| Glass | `glass.tint` · `glass.edge` · `glass.fallback` (= `surface.3`) |
| Editorial | `editorial.text` · `editorial.rule` |
| Texture | `grain.opacity` |
| Scrim | `scrim.camera` (fixed 60% black over camera feed outside aperture) |

### 4.3 Delivery

One source tokens file (W3C Design Tokens / DTCG JSON), exported to Compose (`CrossivaTokens` → `ColorScheme` + extended scheme) and Swift (asset catalogue colours + a `Tokens` namespace). Design-side: Figma variables with modes `Graphite / Spectral / Editorial` × `Light / Dark`.

---

## 5. Neutral master theme: **Graphite**

The master theme is achromatic by design. **Accent = ink.** If a frame doesn't work in Graphite, it doesn't work.

### 5.1 Graphite: dark (primary for exploration; menu-bar utility default feel)

| Token | Value | Notes |
|---|---|---|
| `canvas` | `#0D0E0F` | Neutral near-black (site uses warm `#0b0a08`; master is neutral) |
| `surface.1` | `#151617` | |
| `surface.2` | `#1C1D1F` | |
| `surface.3` | `#242528` | |
| `line.hairline` | `#2B2C2F` | |
| `line.strong` | `#3B3C40` | |
| `ink` | `#ECECEA` | ≈ 15.9:1 on canvas |
| `ink.dim` | `#A3A4A6` | ≈ 7.7:1 |
| `ink.faint` | `#808184` | ≈ 4.9:1 (still AA for small text) |
| `accent` | `#ECECEA` (= ink) | Monochrome master |
| `accent.dim` | `#5A5B5F` | |
| `on.accent` | `#0D0E0F` | |
| `atmos.a / b / c` | `#8C96A3` / `#A39E96` / `#6C7682` | Cool grey / warm grey / slate |
| `field.glow` | `#FFFFFF` @ 12% | |
| `glass.tint` | `#FFFFFF` @ 4% | |
| `editorial.text` | `#ECECEA` | |
| `grain.opacity` | 3.5% | Site parity |

### 5.2 Graphite: light

| Token | Value |
|---|---|
| `canvas` | `#F4F4F2` |
| `surface.1` | `#FFFFFF` |
| `surface.2` | `#ECECEA` |
| `surface.3` | `#E2E2DF` |
| `line.hairline` | `#DADAD6` |
| `line.strong` | `#C3C3BE` |
| `ink` | `#161718` |
| `ink.dim` | `#505256` |
| `ink.faint` | `#6A6C71` (≈ 4.7:1 on canvas) |
| `accent` | `#161718` (= ink) |
| `atmos.a / b / c` | `#9AA3AE` / `#B3ADA3` / `#7F8995` |
| `field.glow` | `#FFFFFF` @ 40% |
| `glass.tint` | `#000000` @ 3% |
| `grain.opacity` | 2.5% |

### 5.3 Fixed status palette (every theme)

| Token | Dark | Light | Shape (always paired) |
|---|---|---|---|
| `status.ok` (connected nearby) | `#45C49E` | `#0B7457` | Filled bead |
| `status.away` (via cloud) | `#86A6F2` | `#2C51B0` | Hollow bead |
| `status.attention` | `#F0A63A` | `#8A5100` | Triangle |
| `status.error` | `#F2807A` | `#B0261E` | Bead with bar / "!" |
| `status.inactive` | = `ink.faint` | = `ink.faint` | Hollow neutral bead |
| *busy* (checking, connecting) | = `ink.dim` + motion | same | Arc spinner |

All values are proposals. **Contrast must be machine-validated** (AA 4.5:1 text, 3:1 non-text) before handoff is locked.

---

## 6. Liquid Glass usage rules

**Definition:** a translucent, refracting material for **interaction and chrome** that floats above content.

### 6.1 Allowed

| Platform | Where glass is allowed |
|---|---|
| macOS 26+ | System-provided Liquid Glass only: popover chrome (system), Settings/Activity window toolbars, standard buttons and toggles using system glass styles, the **Code toast** HUD panel, the status-item drop highlight |
| macOS 14.6–15 | Same places, using system `NSVisualEffectView` materials. The app target is macOS 14.6, so **every glass design must degrade to standard vibrancy** with no custom-painted glass |
| Android (minSdk 31) | Two places only: (1) floating controls over the **camera feed** in the scanner (close, torch, help); (2) a **floating bottom action bar** (Send) when content scrolls beneath it. Implemented with `RenderEffect` blur + `glass.tint`; solid `surface.3` fallback on low-end devices and when "Remove animations"/battery saver is on (**VERIFY IMPLEMENTATION** performance) |

### 6.2 Rules

1. **Never** for content containers: rows, cards, Now slot, Activity, attention cards, settings groups, the Signal Field core.
2. **One glass layer at a time.** No glass on glass.
3. Glass only over moving or varied content (camera, scrolling lists, desktop). Glass over a flat canvas is decoration and is forbidden.
4. Text on glass must meet AA against the worst-case backdrop. If it can't, the material is wrong.
5. `glass.tint` ≤ 10% alpha. No colourful gradients inside glass. Edge highlight is a single 1 px `glass.edge`.
6. **Reduce Transparency** / Increase Contrast → `glass.fallback` (solid `surface.3`) + `line.strong` border.
7. Don't paint custom Liquid Glass on Mac. Adopt the system material so it updates with the OS.

---

## 7. Surface hierarchy

| Level | Name | Token | Used for | Depth cue |
|---|---|---|---|---|
| L0 | Canvas | `canvas` | App/window/popover background | — |
| L0a | Atmosphere | Signal Field | Only around the field's footprint | Mist + grain |
| L1 | Content | none (sits on canvas) | Lists, text, headers | Hairlines + spacing |
| L2 | Grouped | `surface.1` | Settings groups, sheets, dialogs | Tone step + hairline |
| L3 | Interactive state | `surface.2` / `surface.3` | Hover, selected, pressed | Tone step |
| L4 | Material | Glass (§6) | Floating controls/chrome | System material |
| L5 | System overlays | Platform | Menus, alerts, notifications | Platform |

**Rules:**
- No drop shadows on L1–L3. Platform shadows are allowed only on L4/L5 as provided by the OS.
- Max **two** tonal steps visible in any region.
- Cards are not a default. A card (L2 with hairline) is allowed only when a group needs an action boundary (attention item, approval request).

---

## 8. Typography system

### 8.1 Voices

| Voice | Role | Android | macOS | Style |
|---|---|---|---|---|
| **Label** | Section labels, route chip, metadata, sizes, speeds, timestamps, status words in compact spaces | JetBrains Mono (OFL) | SF Mono | Uppercase for section labels (tracking +0.06em); sentence case + tabular for numbers |
| **UI** | Everything functional | Roboto Flex (system-aligned); Space Grotesk for screen titles and device name only | SF Pro (system) everywhere | Platform type scale |
| **Editorial** | Onboarding headlines, empty states, "Forgotten" / "Paired" completion, About | Source Serif 4 (OFL) | Source Serif 4 (onboarding window and empty states only) | Regular/italic, never bold; never in lists or controls |

Space Grotesk isn't used on Mac. Mac identity comes from the label and editorial voices plus the Signal Field, so SF Pro stays native.

### 8.2 Scale

| Role | Android (sp / line) | macOS (pt / line) | Voice |
|---|---|---|---|
| Display (editorial) | 36 / 40 | 28 / 32 | Editorial |
| Title L (device name, Home) | 28 / 34 Space Grotesk Medium | 17 / 22 SF Pro Semibold (popover header) | UI |
| Title M (screen titles) | 22 / 28 Space Grotesk Medium | 15 / 20 Semibold | UI |
| Body | 16 / 24 | 13 / 18 | UI |
| Body small / secondary | 14 / 20 | 12 / 16 | UI |
| Label (section) | 11 / 16 mono, +0.06em, uppercase | 10 / 14 mono, +0.06em, uppercase | Label |
| Meta (time, size, speed) | 12 / 16 mono, tabular | 11 / 14 mono, tabular | Label |
| Code (OTP reveal) | 24 mono, +0.2em | 20 mono, +0.2em | Label |

### 8.3 Rules

- Max **two weights** per screen (Regular + Medium/Semibold).
- No text shadows. No gradient text. No outlined text.
- Ink ladder only. Never use `ink.faint` for essential information.
- Honour Dynamic Type / font scale up to 200%. Layouts reflow; nothing is absolutely positioned.

### 8.4 Hierarchy formula (every screen)

Label (mono, faint) → Title (UI, ink) → Body (ink.dim) → Meta (mono, faint). Editorial appears at most once per screen and only on the screens listed in §8.1.

### 8.5 Updated Decision D9

**Space Grotesk** (Android titles only), **JetBrains Mono / SF Mono** (label voice), **Source Serif 4** (editorial), **Roboto Flex / SF Pro** (UI). All OFL or system. Bundled-font licences go into Acknowledgements.

---

## 9. Iconography

| Aspect | Rule |
|---|---|
| Base sets | macOS: **SF Symbols**, weight matched to text (Regular/Medium). Android: **Material Symbols Outlined**, weight 300, grade 0, optical size matched |
| Custom brand glyphs | Only: Signal mark (app/menu bar), device glyphs (phone, laptop, desktop), route glyphs (nearby, cloud), pair mark |
| Construction | 24-unit grid; 1.5 px stroke (Mac) / 1.5 dp (Android) at 24; geometry built from circles and straight segments; squared terminals; 2-unit corner rounding on rectangles |
| Fill | Outline by default; filled = selected/active only |
| Colour | Icons use ink tokens. Status icons use status tokens. Accent only for a selected nav/filter |
| Menu bar glyph | 18×18 pt template image derived from the Signal Field: **core dot + one ring**. State variants mirror field states (§12) |
| Forbidden | Emoji, Lottie icons, 3D icons, duotone gradients, clipboard metaphor for the brand, padlock/shield clichés as decoration |

---

## 10. Spacing & geometry

| Token | Value | Use |
|---|---|---|
| `space.1` | 4 | Icon-to-label micro gaps |
| `space.2` | 8 | Inline gaps |
| `space.3` | 12 | Row internal padding (Mac) |
| `space.4` | 16 | Screen gutters (Android), row padding (Android), popover gutters (Mac) |
| `space.6` | 24 | Section gaps |
| `space.8` | 32 | Major separation / onboarding blocks |
| `space.12` | 48 | Onboarding vertical rhythm |
| `space.16` | 64 | Signal Field breathing room (hero) |

| Geometry | Android | macOS |
|---|---|---|
| Radius: small (chips, inputs) | 8 dp | 6 pt |
| Radius: medium (cards, grouped) | 12 dp | 10 pt |
| Radius: large (sheets) | 28 dp top (M3 standard) | system |
| Controls | M3 shapes | system shapes (capsules on macOS 26 are native and allowed) |
| Hairline | 1 px | 1 px |
| Min touch / click target | 48 × 48 dp | 24 pt height rows, 28 pt controls |
| Popover width | — | 340 pt |
| Row height | 56–72 dp | 32–44 pt |

**Geometry grammar:** circle = signal · rectangle = content · capsule = platform control. Never mix (e.g., no circular content cards, no rectangular status beads).

---

## 11. Motion system

### 11.1 Tokens

| Token | Duration | Curve | Use |
|---|---|---|---|
| `motion.micro` | 90 ms | standard ease-out | Hover, press, toggle |
| `motion.short` | 160 ms | standard | Row insert/remove, chip change |
| `motion.medium` | 240 ms | emphasized decel | Sheet, Now-slot appear, popover content change |
| `motion.field` | 400–600 ms | critically damped spring (damping ≥ 0.9) | Signal Field state morphs |
| `motion.ambient` | 12–20 s cycle | sine, linear phase | Mist drift (only in states that allow it) |
| `motion.breath` | 6 s cycle | sine | Connected mist breath (opacity ±6%, no scale on content) |
| `motion.sweep` | 2.4 s / rev | linear | Searching arc |

### 11.2 Rules

1. Motion explains a change. No idle loops except `ambient`/`breath`/`sweep` inside the Signal Field.
2. No bounce, overshoot, parallax, or staggered list entrances on navigation.
3. **Pause all ambient motion** when the window/popover is hidden, on battery saver / Low Power Mode, and under Reduce Motion.
4. **Reduce Motion:** Signal Field states become static compositions; transitions become 120 ms cross-fades; determinate progress still updates.
5. Progress is always determinate when bytes are known.
6. Haptics (Android): success of pairing and file completion only.

---

## 12. Connection-state visual grammar

One visual sentence per state from spec §2.3. **Geometry** is primary, **label** secondary, **colour** tertiary. The same grammar renders at three scales: hero field (onboarding, Device), header field (Home header / popover header, 40–56 pt), and glyph (menu bar 18 pt, status bead 8 pt).

| State | Ring geometry | Mist | Motion | Bead / colour | Menu bar glyph | Label (spec copy) |
|---|---|---|---|---|---|---|
| Unpaired | Single faint ring, no ticks | None | None | Hollow `inactive` | Outline core + faint ring | "No Mac paired" / "Set up Crossiva" |
| Pairing in progress | Ring + ticks | Neutral 20% | Sweep | busy (ink.dim) | Outline core + arc | Stage copy |
| Paired, checking | Closed ring 60% opacity | Neutral 20% | Short sweep, ≤ 3 s | busy | Glyph @ 60% | "Checking…" |
| Discovering | Ring with ticks; 60° arc sweeping | Atmos 30% | `sweep` | busy | Rotating arc segment (Reduce Motion: static arc) | "Looking for {device}…" |
| Connecting | Two arcs converging toward closure | Atmos 50% | `field` morph | busy | Two arcs | "Connecting…" |
| **Connected nearby** | **Closed ring, ticks aligned** | Atmos 100% | `breath` | Filled `ok` bead at 12 o'clock | Solid core + closed ring | "Connected nearby" |
| Reachable via cloud | Closed ring drawn as **double hairline** | Atmos shifted outward, 60% | `breath` slower | Hollow `away` bead | Core + ring with outer second hairline | "Away · via cloud" |
| Transferring | Closed ring + **determinate progress arc** (accent) from 12 o'clock; chevron on ring points outward (sending) or inward (receiving) | Atmos 100%, steady | Progress only | Bead unchanged | Ring becomes progress arc | "Sending {name} · 42%" |
| Interrupted | Ring with **30° gap** at failure point | Desaturate to 40%, hold | None | `attention` triangle | Ring with gap | "Connection dropped" |
| Reconnecting | Gap ring + slow sweep | 40% | Sweep at 0.5× | busy | Gap ring + arc | "Reconnecting…" |
| Paired, unreachable (offline) | **Dashed** ring | Drained to neutral 15% | None | Hollow `inactive` | Dashed ring | "{Device} isn't reachable" |
| Permission-limited | Unchanged connection ring | Unchanged | — | `attention` triangle beside label | Glyph + dot | Attention copy |
| Auth / pairing failure | Ring **split into two halves that don't meet** | None | None | `error` bead | Split ring + dot | "Pair again to keep syncing" |
| Paused | Closed ring at 50% | Frozen at 30% | None | Hollow `inactive` | Core with pause bars | "Paused" |
| Transfer failed (overlay) | Progress arc stops, end cap becomes `error` | No change | None | Row-level `error` | Brief dot | "{File} wasn't sent" |

**Grammar rules:**
- The **bead** carries status colour. Rings, ticks and mist never carry status hues.
- Busy states use ink and motion, never colour.
- Every state is legible in monochrome: geometry differs for every row of the table.

---

## 13. Crossiva Signal Field

### 13.1 Concept

A circular instrument seen through mist. Precise geometry (rings, ticks, arcs) sits over a soft atmospheric field. It expresses *the state of the link between two devices*. It's the visual descendant of the site's "Signals becoming systems": raw signal (mist) organised into structure (rings).

**Inspiration boundary:** the *feeling* of watch-style visual pairing (a calm, luminous, circular moment of two devices recognising each other). It **must not** reproduce Apple's particle-cloud artwork, its colours, or any data-encoding behaviour.

### 13.2 Anatomy (inside → out)

| Layer | Name | Description | Theme-variable? |
|---|---|---|---|
| 0 | **Core** | Circle holding content: device glyph, pair mark, progress %, or the **QR plate** (§13.6). Flat `canvas` or `surface.1` | No |
| 1 | **Inner ring** | 1 px `field.ring`; carries the status bead at 12 o'clock | No (geometry) |
| 2 | **Tick ring** | 60 ticks (every 6°), 4 px long, `field.tick` @ 40%; every 5th tick 7 px | No |
| 3 | **Signal arc** | State arc: sweep, converging arcs, progress, gap, dash | Progress arc colour = `accent` |
| 4 | **Mist** | 2–3 soft radial lobes (`field.mist.1-3`) in an annulus outside the tick ring, Gaussian falloff, slow drift | **Yes** |
| 5 | **Glow** | Very low-alpha bloom just outside the inner ring in connected/transferring states | **Yes** (`field.glow`) |
| 6 | **Grain** | Fractal noise, `grain.opacity`, overlay blend, clipped to field bounds | Opacity only |

### 13.3 Proportions

Relative to field diameter `D`:
- Core = 0.46 D
- Inner ring = 0.50 D
- Tick ring = 0.56–0.60 D
- Mist annulus = 0.55–1.00 D
- The field bleeds softly to canvas by 1.15 D (no hard edge).

### 13.4 Sizes

| Size | D | Layers shown | Use |
|---|---|---|---|
| Hero | 280–360 pt/dp | All | Onboarding, pairing, Device screen, Forgotten |
| Header | 40–56 | Core, inner ring, bead, arc; mist reduced 50%; no ticks | Home header, popover header |
| Glyph | 18–24 | Core + ring + arc only, monochrome | Menu bar, notifications, app icon basis |

### 13.5 Behaviour rules

- **Precise, not psychedelic:**
  - max 3 mist lobes
  - no hue cycling
  - no rainbow
  - no particles
  - no fluid sim
  - chroma capped (§15.4)
  - mist never crosses into the core
- Mist movement is translation and opacity only, ≤ 4% of D per ambient cycle.
- The Field never appears more than once per screen. It's never used as a background behind lists or text.
- Header-size fields are static except for state morphs and progress.

### 13.6 QR integration (scan-reliability rules)

The current code is generated at error-correction level **L** (≈ 7% recovery) by CoreImage, scaled ×10, and scanned on Android by ML Kit restricted to QR format. Level L leaves almost no tolerance, so:

1. The QR sits on a **QR plate**: a solid rounded-square inside the core. Fixed tokens `field.qrPlate = #FFFFFF` and `field.qrModule = #000000` in **every** theme and appearance. Always dark modules on light, never inverted, never tinted.
2. **Quiet zone ≥ 4 modules** of plate colour on all sides, plus a further **2-module** buffer before any field layer.
3. **Nothing over the plate:** no mist, grain, glow, glass, gradients, logo, rounded/dotted module styling or animation.
4. Render modules with nearest-neighbour scaling; no smoothing, no blur.
5. Size: plate ≥ 240 pt on Mac (module ≥ ~3 pt at expected versions). Core diameter grows to fit the plate; the field scales around it.
6. Field luminance in the 0.46–0.60 D band around the plate stays **below 35% of plate luminance**. Mist lobes may not flash or pulse while the code is visible (protects camera auto-exposure). Only slow drift (`motion.ambient`) is allowed.
7. When the code is visible, the tick ring and bead remain, but the signal arc stops sweeping.
8. "Hide code" replaces the plate with the pair mark. The field doesn't change state.
9. Validation: test scan with ML Kit at 0.3 m and 1 m, at 45° and in a dim room, in all three themes, both appearances, before sign-off.

---

## 14. Pairing visual

### 14.1 Two separate layers

| Layer | What it is | Owner | May change in design? |
|---|---|---|---|
| **Decorative Signal Field / pairing animation** | Atmosphere, rings, state motion, completion moment | Design | Yes, within this brief |
| **Machine-readable pairing payload** | The QR code exactly as produced by the current implementation | Engineering | **No.** The format, encoding, error-correction level and contents aren't redesigned in this phase |

**Rules:**
- The Signal Field encodes **nothing**. It must not contain dot lattices, rings of dashes or patterns that look scannable, and it must not suggest that the animation itself is the code.
- The completion moment ("Paired with {device}"): the two arcs close into a full ring, the bead turns `ok`, the mist blooms once (`motion.field`) and settles to `breath`. Same moment on both devices; timing does not need to sync.

### 14.2 Security-claim prohibitions

The current QR contains the pairing secret, is wrapped with a fixed app-wide key, and Android also accepts unencrypted QR payloads (spec §8.2). Until engineering changes that, designs, captions, alt text, onboarding copy, marketing and placeholder text **must not** say or imply:

- "Secure QR", "secure code", "encrypted QR", "encrypted pairing"
- "Your secret never leaves your device" / "secret never exposed"
- "Military-grade", "unhackable", "zero-knowledge", "end-to-end verified pairing"
- Padlock or shield icons on or beside the QR

Allowed copy (from the spec):
- "Scan this code with {Phone}."
- "Only scan this with your own phone."
- "The code appears once your phone is nearby."
- "Hide code"

Any new security wording follows spec §8.3 and carries **SECURITY CLAIM — VERIFY BEFORE USE**.

---

## 15. Theme architecture

### 15.1 Changeable without redesign

`accent` (+dim/on) · `atmos.a/b/c` → mist field · `field.glow` · `glass.tint` · `editorial.text/rule` · neutral ramp temperature · `grain.opacity`.

### 15.2 Fixed (changing any of these is a redesign)

- Information hierarchy and the ink ladder (roles and contrast floors)
- Status semantics, status palette, bead shapes
- Spacing scale, geometry, radii, component dimensions
- Material behaviour (glass placement and fallbacks)
- Signal Field anatomy, proportions, state grammar
- Motion tokens and logic
- QR plate/module colours
- Accessibility and contrast requirements

### 15.3 Theme package (one file per theme)

```
theme/
  id, name, version
  neutral: { temperature, ramp[0..1000] }   // generates canvas/surfaces/lines/ink per appearance
  accent: { light, dark, onLight, onDark, dimLight, dimDark }
  atmos:  { a, b, c } × { light, dark }
  glow, glassTint, editorial, grainOpacity
```

The status palette and QR plate aren't part of a theme package and can't be overridden.

### 15.4 Validation gates (automated, every theme)

1. Ink ladder: `ink` ≥ 12:1, `ink.dim` ≥ 7:1, `ink.faint` ≥ 4.5:1 on `canvas` and `surface.1`.
2. `accent` ≥ 3:1 against canvas (non-text) and `on.accent` ≥ 4.5:1 on accent.
3. **Accent vs status separation:** ΔE2000 ≥ 15 from every `status.*` colour in the same appearance. If it fails, the theme is rejected; status never moves.
4. Atmos chroma ≤ 45 (OKLCH C ≤ 0.12) dark, ≤ 0.10 light; mist max opacity 55%.
5. QR band luminance rule (§13.6 #6) holds.
6. `glass.tint` ≤ 10% alpha; text-on-glass AA over a worst-case backdrop sample.
7. Six-frame theme test passes (§19).

### 15.5 Theme cadence

Themes can follow SinghEverything site seasons. Crossiva ships a **curated set**, defaulting to Graphite. Whether users can choose themes is a product decision outside this brief.

---

## 16. Platform differentiation

| Aspect | Shared (the family resemblance) | Android (native) | macOS (native) |
|---|---|---|---|
| Brand primitive | Signal Field, Signal mark, state grammar | Hero field in onboarding/Device; header field on Home | Hero field in onboarding window; header field in popover; glyph in menu bar |
| Tokens | Same semantic roles, themes, status palette | Mapped into M3 `ColorScheme` + extended roles | Mapped into asset colours; system accent kept for standard controls |
| Typography | Label voice (mono), editorial voice (serif), ink ladder | Roboto Flex UI + Space Grotesk titles | SF Pro UI, SF Mono labels |
| Navigation | — | Top app bar, sheets, predictive back | Popover, windows, Settings scene, menus, keyboard shortcuts |
| Material | Glass only for floating interaction | Scanner controls, floating action bar | System Liquid Glass / vibrancy chrome |
| Controls | — | M3 buttons, switches, chips | System buttons, toggles, segmented controls |
| Density | Same hierarchy | Touch density (56–72 dp rows) | Pointer density (32–44 pt rows), hover actions + context menus |
| Feedback | Same state grammar and copy | Haptics, notifications with actions | Menu bar glyph changes, Code toast, notifications |

**Never shared:** layouts, navigation chrome, control shapes, title styles, sheet vs window decisions.

---

## 17. Anti-patterns (Stitch/Figma must not generate)

1. Glass cards for content; frosted panels stacked on frosted panels; glass over flat colour.
2. Floating-card soup: every element in its own rounded card with a shadow.
3. Gradient SaaS dashboards, KPI tiles, "Speed / Health / Uptime" stats, charts.
4. Purple/blue/pink gradient heroes, neon cyber glows, circuit-board or padlock imagery, matrix code.
5. Mesh-gradient full-screen backgrounds (the inherited Crossiva periwinkle mesh included).
6. Big gradient hero cards with feature chips; walls of pills.
7. Psychedelic Signal Field: particles, rainbow hue cycles, fluid simulations, more than 3 mist lobes, mist behind text.
8. Anything decorating, tinting, inverting, rounding or overlaying the QR.
9. Apple marketing layouts, Apple Watch pairing artwork, or SF-style 3D device renders.
10. Crossiva layouts in new colours: twin mode cards, numbered QR steps, typewriter headline, stepwise permission card, 2×2 toggle grid, floating pill tab bar, 590×590 bento dashboard.
11. Status communicated by colour alone; accent used as a status colour.
12. Text shadows, gradient text, all-caps body text, more than two weights.
13. Emoji, Lottie-style mascots, 3D icons, illustrations of people.
14. Security theatre: shields, padlocks, shimmering "encrypted" badges, "secure QR" captions.
15. Android screens that look like iOS, or Mac windows that look like Android.
16. AI-SaaS tropes: sparkles, "✨", glowing orbs unrelated to state, bento grids, glassmorphic sidebars.

---

## 18. First exploration board (exactly six frames)

For **visual-language validation** only. Real content from the spec copy deck. No lorem ipsum.

| # | Frame | Size | Must show | Validates |
|---|---|---|---|---|
| **1** | **Mac popover: connected idle** | 340 × ~420 pt, over a real desktop wallpaper crop + menu bar | Menu bar glyph (connected); header field (56 pt) + "Pixel 8" + "Connected nearby" + route chip; label-voice section "RECENT"; 5 activity rows (text, masked code, image, file, failed with Retry); Send Files… + Pause; footer | Ink ladder, label voice, header field, glass chrome restraint, row density |
| **2** | **Android Home: connected nearby** | 412 × 915 dp | Top app bar; Space Grotesk device name; header field + status; Send action; RECENT label + 5 rows; no cards except none needed | Native M3 feel with brand voices; hierarchy without boxes |
| **3** | **Mac pairing** | Onboarding window 520 × 600 pt | Hero Signal Field (≈ 320 pt) with QR plate in core; editorial headline "Scan this with your phone"; "Only scan this with your own phone."; Hide code; Back / bottom bar | Field + QR coexistence, scan-safety rules, editorial voice |
| **4** | **Android pairing scanner** | 412 × 915 dp | Camera feed with `scrim.camera`; square aperture; Signal Field rendered as the reticle *outside* the aperture; glass controls (close, torch, help); "Scan the code on MacBook Air" | Glass rule (camera only), field as reticle, legibility over camera |
| **5** | **Active transfer** | Two panels: Mac popover Now row + menu bar progress glyph; Android Home Now slot + notification | "Sending design-review.mov · 42% · 312 / 740 MB · 86 MB/s", Cancel; receive variant on the other device | Progress arc grammar, mono meta, determinate progress |
| **6** | **Offline / reconnecting** | Two panels: Android Home (unreachable, dashed ring) and Mac popover (reconnecting, gap ring + sweep) | "MacBook Air isn't reachable · last seen 12 min ago" + Try again + Troubleshoot →; Mac "Reconnecting…" | State grammar legibility without alarm; monochrome distinguishability |

---

## 19. Theme test

All six frames must be produced in **three themes** without changing layout, components, spacing, type, or field geometry. Only theme tokens change.

| Theme | Character | Neutral temp | Accent (dark / light) | Atmos a / b / c (dark) | Editorial |
|---|---|---|---|---|---|
| **Graphite** (master) | Neutral instrument | Neutral | ink / ink | `#8C96A3` `#A39E96` `#6C7682` | ink |
| **Spectral** | Cool, luminous, technical | Cool (blue-grey) | `#A6DCEB` / `#1E6A86` | ice `#9CC6F0`, aqua `#8ED9D2`, lilac-grey `#ABA6C9` (low chroma) | `#C9D8E6` |
| **Editorial** | Warm, paper-and-ink (site lineage) | Warm (`#0B0A08` canvas dark / `#F3EDE1` paper light) | `#FF5A1F` / `#B83A0E` (site accent family) | ember `#E07A4F`, ochre `#C2A06A`, umber `#7E6450` | Source Serif 4 in `#ECE6D8` / `#1C1A14` |

**Coverage:**
- All 6 frames × 3 themes in **dark**.
- Frames 1, 2 and 5 × 3 themes in **light**.
- Frame 3 in light for Graphite (QR plate check).
- Total: **28 frames**.

**Pass criteria:**
1. Every theme passes the §15.4 gates (Spectral accent vs `status.away`, and Editorial accent vs `status.attention` / `status.error`, need explicit ΔE checks).
2. A reviewer can name the connection state of frames 1, 2 and 6 in greyscale.
3. Nothing in Graphite looks unfinished.
4. QR scans in every theme (frame 3).
5. No frame needed a layout, component or spacing change to look right.

---

## 20. Stitch-ready constraints

Paste into every Stitch prompt:

```
CROSSIVA CONSTRAINTS
- Native utility: Android = Material 3 patterns; macOS = menu bar popover / standard windows. No cross-platform look.
- Flat canvas. Hierarchy from three ink levels (ink / ink-dim / ink-faint), hairlines and spacing. No drop shadows on content.
- Content is never inside glass. Glass/translucency only for floating controls and chrome over moving content.
- No gradients except the Signal Field mist. No mesh backgrounds, no neon, no purple SaaS gradients.
- One Signal Field per screen max: circular, misty, precise rings + fine ticks; never behind text; never particles.
- Status = geometry + label + colour bead. Accent is never a status colour. Busy states use ink + motion.
- Status colours fixed: ok #45C49E, away #86A6F2, attention #F0A63A, error #F2807A (dark).
- Type voices: mono uppercase tracked labels; platform grotesk UI (SF Pro / Roboto Flex, Space Grotesk titles on Android only); serif only for onboarding headlines and empty states. Max two weights.
- Geometry: circle = signal, rectangle = content, capsule = platform control. Radii 6–12 (sheets per platform).
- Spacing on a 4-pt grid: 4 / 8 / 12 / 16 / 24 / 32 / 48 / 64.
- QR: pure black on white plate, 4-module quiet zone + 2-module buffer, nothing on or over it, never tinted or inverted.
- Never write "secure QR", "encrypted pairing", "secret never exposed", or show padlocks/shields.
- No cards-for-everything, no KPI/stat tiles, no feature-chip walls, no emoji, no 3D icons, no Lottie mascots.
- Use real Crossiva copy: "Connected nearby", "Away · via cloud", "Checking…", "{Device} isn't reachable", "Pair again to keep syncing".
- Theme via tokens only; the layout must work in neutral graphite first.
```

---

*No source code, assets, navigation or security logic were modified. Nothing was committed. The only file added is `CROSSIVA_VISUAL_SYSTEM_BRIEF.md`.*
