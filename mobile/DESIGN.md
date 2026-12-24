# Wambridge Mobile Design

## Overview

Wambridge Mobile is a small network-audio controller for a physical speaker. It should feel like
a receiver control panel translated into a phone utility: status first, transport obvious, no
streaming-service theatre.

The canonical runtime visual tokens are Android resources under `app/src/main/res/values*` plus
the shared `MobileUi` helper (`app/src/main/java/io/github/trvny/wambridge/mobile/MobileUi.kt`).
This file documents their intent and must change with them when a durable decision changes.

**North Star:** quickly understand the speaker state and perform the next control action with one
hand.

**Avoid:** artwork-led music-player layouts, album-cover decoration, animated backgrounds, hidden
gestures, dense icon-only controls and migrating to Compose solely for appearance.

## Colors

Same resource names in `values` and `values-night`:

| Role | Resource | Light | Night |
| --- | --- | --- | --- |
| background | `wam_background` | `#F3F6F8` | `#10151B` |
| surface | `wam_surface` | `#FFFFFF` | `#171E26` |
| alternate surface | `wam_surface_alt` | `#E7EDF2` | `#232D38` |
| text | `wam_text` | `#15202B` | `#EAF0F6` |
| muted text | `wam_muted` | `#657382` | `#A9B4C2` |
| action blue | `wam_accent` | `#3568B8` | `#83AEFF` |
| on-accent text | `wam_on_accent` | `#FFFFFF` | `#0B2B50` |
| soft action surface | `wam_accent_soft` | `#DCE7F7` | `#213756` |
| border | `wam_border` | `#D2DAE3` | `#3A4654` |
| danger | `wam_danger` | `#B74452` | `#FF9DA8` |
| soft danger surface | `wam_danger_soft` | `#FAE9EC` | `#49242B` |
| connection/success green | `wam_success` | `#277A57` | `#71D1A2` |
| soft success surface | `wam_success_soft` | `#E5F3EB` | `#1D3B2E` |
| launcher background | `launcher_background` | `#000000` | `#000000` |

Blue means action/navigation. Green means healthy connection or successful state. Red means
error/destructive action. State must also be expressed in text, not color alone.

## Typography

Use Android system sans. Existing runtime sizes are intentional:

- page title: 30sp bold
- section title: 18sp bold
- field/control text: 14–15sp
- compact labels: 13sp bold

Do not bundle fonts into this utility app.

## Layout

Keep the existing single-column `ScrollView` model on phones. Primary actions should be large
enough for touch and grouped with the status or object they affect. Use clear section titles
instead of extra navigation layers.

If a future large-screen layout is justified, first reuse the existing controls and state model.
Do not fork a second UI tree only for tablets.

## Elevation & Depth

The app is flat by default. Cards separate with surface tone and a 1dp border. Buttons have no
static elevation. Use Android ripple for press feedback.

## Shapes

The existing `MobileUi` helper owns shape values:

- field/button/status: 14dp radius
- cards: 20dp radius

Do not turn every row into a pill. Hardware/control semantics should remain crisp.

## Components

`MobileUi` is the canonical owner for shared page, header, card, status, field and button
styling. Extend it instead of copying screen-local drawables or spacing constants.

- Primary button: action blue, high contrast.
- Secondary button: muted control surface.
- Quiet button: bordered surface.
- Danger button: red semantic surface.
- Status: short, readable and visually close to the controls it describes.
- Forms: keep native text editing behavior and explicit labels.

## Do's and Don'ts

Do keep the app lightweight, support native day/night resources, preserve visible status and make
touch targets forgiving.

Do not add Compose, a UI framework, animation library, blur or image pipeline for cosmetics.
Playback/network reliability and fast startup outrank decorative polish.
