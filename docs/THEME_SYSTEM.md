# Fast Ecosystem Unified Cinematic Theme System

This document defines the shared visual design contract for **Fast TV**, **FastDownloader**, and **FastDesktop**.

All three apps use an **Anti-DSE Pure Black (`#000000`)** design specifically engineered for Mini LED, OLED, and HDR displays—eliminating flat dark-gray-blue backgrounds that trigger Mini LED Dirty Screen Effect (DSE) and harsh white text blooming.

---

## 1. Core Principles

1. **Pure Black Canvas (`#000000`):** The root background is always `#000000` across every theme. Never wrap empty states or navigation rails in giant flat gray rectangles. Use subtle `1dp` divider lines instead.
2. **Independent Ambient Glow Toggle:** Users can toggle **Ambient Glow** (`ON`/`OFF`, default `ON`) independently of the chosen theme. When `OFF`, the root canvas is 100% pure `#000000` with zero gradients.
3. **4-Stop Smooth Corner Glow (~35–42% radius):** When `ON`, render a radial gradient anchored near the top-start/top-right corner using the 4 stops below (`0.00`, `0.35`, `0.68`, `1.00`) fading cleanly to `#000000`.
4. **Anti-Blooming Typography:** Primary text uses `#E6E6EA` (never pure `#FFFFFF`) to minimize Mini LED halo/blooming on dark backgrounds.
5. **Separated Resting vs. Focus Button Contrast (WCAG >= 4.5:1):** Resting primary/active buttons use `buttonFill` / `onButtonFill` (warm gold, cobalt blue, amber, or deep crimson — avoiding harsh white blocks on Mini LED at rest). Focused buttons, pills, and navigation tabs use `focusFill` / `onFocusFill`, with text and icons bound explicitly to `LocalContentColor` (never hardcoded `Color.White` or `textPrimary`). Typography styles MUST leave `color` unspecified so `LocalContentColor` flows cleanly inside TV `Surface` components.

---

## 2. Selectable Theme Palettes

| Token | `NOIR` (Default — تيتانيوم سينمائي) | `EMBER` (كهرمان دافئ) | `COBALT` (ياقوت ليلي) | `VELVET` (مخملي قرمزي) |
| --- | --- | --- | --- | --- |
| `background` | `#000000` | `#000000` | `#000000` | `#000000` |
| `surface` | `#09090B` | `#0C0907` | `#070A10` | `#0B0708` |
| `elevatedCard` | `#0D0D10` | `#120D0A` | `#0B101A` | `#120B0D` |
| `cardFocused` | `#17171B` | `#1B130E` | `#121A29` | `#1D1114` |
| `borderSubtle` | `#1F1F24` | `#261C14` | `#162033` | `#29151B` |
| `buttonFill` | `#D4A359` | `#E08E2B` | `#2563EB` | `#B82233` |
| `onButtonFill` | `#050505` | `#050505` | `#F8FAFC` | `#F8FAFC` |
| `focusFill` | `#F0F0F2` | `#F5A623` | `#EDF2F7` | `#C92A3B` |
| `onFocusFill` | `#050505` | `#050505` | `#050505` | `#F8FAFC` |
| `accent` | `#D4A359` (Warm Champagne Gold) | `#E08E2B` | `#4F8BFF` | `#D93848` |
| `textMuted` | `#8A8F98` | `#B5A89A` | `#8A8F98` | `#8A8F98` |

### Ambient Glow Stops (4 Smooth Radial Stops)

| Theme ID | Stop `0.00` | Stop `0.35` | Stop `0.68` | Stop `1.00` |
| --- | --- | --- | --- | --- |
| `NOIR` | `#1C1B19` | `#0E0D0C` | `#050505` | `#000000` |
| `EMBER` | `#2B1605` | `#160B02` | `#080401` | `#000000` |
| `COBALT` | `#0A1F47` | `#051026` | `#020612` | `#000000` |
| `VELVET` | `#2E0813` | `#17040A` | `#090104` | `#000000` |

---

## 3. Shared Anti-Blooming & Functional Tokens

These tokens remain consistent across all 4 themes:

| Token | Hex | Usage |
| --- | --- | --- |
| `textPrimary` | `#E6E6EA` | Headlines, body copy, file names |
| `textMuted` | `#8A8F98` (`#B5A89A` in `EMBER`) | Secondary metadata, hints, paths |
| `success` | `#2EB886` | Linked subtitles, hash matches, healthy storage, FastLink online |
| `warning` | `#D99B26` | HI/SDH tags, low-space caution, paused/retry states |
| `danger` | `#D94848` | Delete actions, errors, critical storage |

---

## 4. Implementation Checklist for Companion Apps

- **FastDownloader (Android):** Match `ThemeId` enum values (`NOIR`, `EMBER`, `COBALT`, `VELVET`) and persist `themeId` + `ambientGlowEnabled`. Use `#000000` root with optional top-corner radial glow.
- **FastDesktop (Windows / Rust + UI):** Expose the exact same 4 theme IDs and Ambient Glow toggle, using `1px` `borderSubtle` dividers, `buttonFill`/`onButtonFill` on resting primary/active buttons, and `focusFill`/`onFocusFill` on focused keyboard/mouse-focus buttons.
