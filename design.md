---
name: "ShareLy — Design System"
description: "A bespoke, dark obsidian-emerald design system for ShareLy featuring custom inline SVG iconography, Syne display typography, and floating capsule navigation."
---

## Overview

**Android package:** `com.sharely.share`.

ShareLy is a cross-platform local-network file sharing app for Phone-to-PC, Android-to-Android, and Android-to-iOS transfers over a live Wi-Fi IP address and web portal. Rejecting generic Material card stacks, it uses a **Bespoke Obsidian-Emerald** dark studio aesthetic: deep pine surfaces (`#08100C` and `#0E1A14`), vibrant emerald-green (`#10B981` / `#00C875`) active telemetry, custom inline SVG iconography, floating capsule navigation, and custom modal popups.

## Colors

The theme is anchored in **fixed emerald green** on deep obsidian-pine surfaces. Every surface and foreground pair is tuned for crisp legibility without harsh pure-black halation.

```yaml
colors:
  accent: "#F59E0B"
  dark:
    primary: "#10B981"
    on-primary: "#022C22"
    primary-container: "#064E3B"
    on-primary-container: "#A7F3D0"
    secondary: "#F59E0B"
    on-secondary: "#271500"
    secondary-container: "#78350F"
    on-secondary-container: "#FDE68A"
    error: "#F87171"
    on-error: "#450A0A"
    error-container: "#7F1D1D"
    on-error-container: "#FECACA"
    background: "#08100C"
    on-background: "#ECFDF5"
    surface: "#08100C"
    surface-dim: "#050A07"
    surface-bright: "#182C22"
    surface-container-lowest: "#0C1611"
    surface-container-low: "#101E17"
    surface-container: "#14261D"
    surface-container-high: "#1B3226"
    surface-container-highest: "#233F30"
    on-surface: "#ECFDF5"
    surface-variant: "#182E23"
    on-surface-variant: "#94B5A4"
    outline: "#5D8270"
    outline-variant: "#223D2F"
    inverse-surface: "#ECFDF5"
    inverse-on-surface: "#08100C"
    inverse-primary: "#047857"
```

## Typography

ShareLy pairs **Syne** for wide, distinctive display headings, **Plus Jakarta Sans** for clean geometric UI copy, and **JetBrains Mono** for IP URLs, port numbers, and live transfer speeds (`tabular-nums`).

Icons use a custom 1.75px stroke: Vector Drawables in Android and inline SVG in the portal. The ShareLy emblem is raster artwork shared by the launcher, app header, onboarding, About, and portal favicon.

```yaml
typography:
  display-lg:
    fontFamily: "Syne"
    fontSize: 40px
    fontWeight: 700
    lineHeight: 44px
    letterSpacing: -0.5px
  display-lg-mobile:
    fontFamily: "Syne"
    fontSize: 28px
    fontWeight: 700
    lineHeight: 34px
    letterSpacing: -0.4px
  headline-lg:
    fontFamily: "Syne"
    fontSize: 34px
    fontWeight: 700
    lineHeight: 40px
    letterSpacing: -0.3px
  headline-lg-mobile:
    fontFamily: "Syne"
    fontSize: 22px
    fontWeight: 700
    lineHeight: 28px
    letterSpacing: -0.2px
  headline-md:
    fontFamily: "Syne"
    fontSize: 17px
    fontWeight: 600
    lineHeight: 22px
    letterSpacing: -0.1px
  title-md:
    fontFamily: "Plus Jakarta Sans"
    fontSize: 15px
    fontWeight: 600
    lineHeight: 20px
    letterSpacing: 0px
  body-md:
    fontFamily: "Plus Jakarta Sans"
    fontSize: 14px
    fontWeight: 400
    lineHeight: 21px
    letterSpacing: 0px
  body-sm:
    fontFamily: "Plus Jakarta Sans"
    fontSize: 12px
    fontWeight: 400
    lineHeight: 18px
    letterSpacing: 0.1px
  label-lg:
    fontFamily: "Plus Jakarta Sans"
    fontSize: 14px
    fontWeight: 600
    lineHeight: 18px
    letterSpacing: 0.1px
  label-sm:
    fontFamily: "Plus Jakarta Sans"
    fontSize: 12px
    fontWeight: 600
    lineHeight: 16px
    letterSpacing: 0.3px
  mono-md:
    fontFamily: "JetBrains Mono"
    fontSize: 15px
    fontWeight: 500
    lineHeight: 20px
    letterSpacing: -0.2px
  mono-sm:
    fontFamily: "JetBrains Mono"
    fontSize: 12px
    fontWeight: 500
    lineHeight: 16px
    letterSpacing: 0px
```

## Layout & Spacing

Mobile screens use a **390px-first Asymmetric Bento Grid** with `16px` (`page-margin`) horizontal padding and `12px` (`gutter-md`) gaps. A floating capsule navigation dock hovers above the bottom edge (`pb-28` on `<main>`).

The portal uses one column below 900px (540px maximum, 16px side padding) and two columns from 900px (1120px maximum). File metadata wraps within each row while badges and actions keep their size.

```yaml
spacing:
  gutter-xs: 4px
  gutter-sm: 8px
  gutter-md: 12px
  gutter-lg: 16px
  gutter-xl: 24px
  section: 32px
  page-margin: 16px
```

## Elevation & Depth

ShareLy uses a **Zero-Border Tonal Layering** model. Cards, sections, badges, and buttons NEVER use `1px` borders, strokes, or `divide-*` lines. Hierarchy and separation come exclusively from subtle tonal surface steps (`#08100C` -> `#101E17` -> `#14261D` -> `#1B3226`) and generous whitespace. Secondary details (PIN, port, connected browsers) are progressively disclosed in custom borderless popups rather than crowded onto the main canvas.

Only text inputs have a 1.5px/dp border. Picker search uses `#223D2F` at rest and `#10B981` on focus. About and Privacy Policy reuse the same tonal cards and are linked from Settings below Clear Transfer History.

## Shapes

Corners use generous, tactile geometry: `20px` (`xl`) for hero radar modules and custom popup sheets, `16px` (`lg`) for bento cards, `12px` (`md`) for interactive rows, and `9999px` (`full`) for the floating capsule dock, pills, and primary buttons.

```yaml
rounded:
  sm: 6px
  DEFAULT: 10px
  md: 12px
  lg: 16px
  xl: 20px
  full: 9999px
```

## Motion & Micro-interaction

Motion is crisp and responsive (`120ms` `ease-out` for switches, tabs, and copy feedback; `220ms` decelerating curve for custom popup sheets).

```yaml
motion:
  state-change:
    duration: 120ms
    delay: 0ms
    timingFunction: ease-out
  surface-enter:
    duration: 220ms
    delay: 0ms
    timingFunction: cubic-bezier(0.2, 0, 0, 1)
  surface-exit:
    duration: 140ms
    delay: 0ms
    timingFunction: cubic-bezier(0.3, 0, 1, 1)
```

## Voice & Content Strategy

- **Tone:** Direct, engineered, and reassuring (`"Web Portal Active"`, `"Zero Mobile Data"`).
- **Numbers & Units:** Always `tabular-nums` (`64.8 MB/s`, `1.84 GB`, `192.168.1.42:8080`).
