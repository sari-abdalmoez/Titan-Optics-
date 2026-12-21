# Titan Optics v26.3.8 — Camera UI Refactor Report

## Scope
UI-layer changes based on the supplied v26.3.7 source archive. The Camera2 capture/session pipeline, HDR/Astro processing, camera engine, GL renderer, and preview geometry/transform code were not intentionally modified.

## Implemented
- Replaced the bottom `MORE` tab label with `PORTRAIT`, using the existing `Prefs.portraitMode` / `engine.photoPortrait` still-photo separation toggle.
- Kept `VIDEO`, `PHOTO`, `PORTRAIT` in that order in the bottom mode pill.
- Moved the six-dot tools-menu trigger to the left of the shutter and Smart Focus to the right; changed the menu icon to six dots.
- Replaced the Smart Focus `F` label with a stylized `ƒ` glyph while preserving its existing click/state binding.
- Changed the top Flash and Timer labels to compact icon-like glyph controls while retaining the existing `cycleFlash()` / `cycleTimer()` listeners and state updates.
- Added Astro and Settings entries to the existing expandable tools grid. Astro still calls the existing `enterAstroMode()` / `exitAstroMode()` flow.
- Added a dedicated visual Astro shutter state (star mark). The shutter still routes to the existing Astro capture path when `astroActive` is true.
- Removed the obsolete Filters item from the tools grid; the existing filter button was already hidden in this source.
- Left the existing video selector implementation and selection callbacks intact.

## Explicit limitations / not fabricated
- This source version has no HEIF photo output pipeline or photo-format preference. A HEIF toggle would be cosmetic and misleading, so no fake toggle was added.
- Photo resolution selection already uses the existing two-entry standard/full-resolution list where the camera advertises both. The exact labels depend on the real advertised output sizes; this UI pass does not invent 12.5MP or 50MP sizes unsupported by a device.
- Portrait is the existing still-photo segmentation effect, not a newly implemented depth-camera portrait engine.

## Preview preservation
The entire `activity_main.xml` subtree before the top-bar marker (including `preview_frame`, `TextureView`, overlays, and preview status/countdown views) was byte-compared against the supplied v26.3.7 archive and is unchanged. No preview dimensions, margins, aspect handling, rotation, mirroring, TextureView transform, or GL code were changed.

## Validation
- All 27 XML resource files parsed successfully with an XML parser.
- `activity_main.xml` parsed successfully after editing.
- Preview subtree byte comparison passed.
- A full Android Gradle build and device runtime test were not run: this archive does not include `gradlew` / the Gradle wrapper, and an Android SDK is not available in this environment. Therefore this is not claimed as a verified APK build.
