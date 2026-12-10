# Changelog — Scout (Android)

Semantic versioning; `versionName` in `app/build.gradle.kts` is the source of
truth. Tag releases **`android/vX.Y.Z`** (see root [README](../README.md#release-tags)).

## Unreleased
- **Scenery → NICE ROAD** (FIT `poi_detail = 7`): new append-only scenery option for
  roads that are simply nice to ride, filling the 2×4 scenery picker grid.
- Tap **No radar** (or **Connecting…**) while recording to start a new 45 s seek
  for the saved Varia — same as Garmin. Start still seeks once; a drop after
  TRACKING still auto-retries with backoff.
- **Photos** (during or outside a ride): take or pick a picture anytime, tagged
  with GPS position and compass bearing, with an editable title and short note.
  Original JPEGs (≤ 15 MB) are kept verbatim with EXIF metadata (GPS, direction,
  `DateTimeOriginal`) intact via `ACTION_OPEN_DOCUMENT` + `ACCESS_MEDIA_LOCATION`
  / `MediaStore.setRequireOriginal()`; picked photos without EXIF GPS prompt the
  rider before falling back to the phone's current location. Photos taken with
  Scout's camera also save a copy to `Pictures/Scout` in the phone gallery (toggle
  in Settings). **Rides & photos** and **Standalone photos** now split into
  **To send** and **Sent** sections with per-item and **Delete all sent** cleanup.
  In-ride photos export in the Scout ride bundle (`ride.fit` + `scout.json` +
  `photos.json` + `photos/`); standalone and individual photos export as a zip
  (`photos.json` + `photos/`).
- **Direct upload to Atlas Scout inbox** (optional, OAuth 2.0 PKCE): sign in from
  Settings or the Send screen, extract tags, surface stretches (thinned to ≤ 3000
  points, with an offline **Set the end** map for unterminated stretches), and
  photos without ever uploading the full FIT file or route. Includes clear
  photo-licence confirmation handling (`403 photo_consent_required`).
- **Side-by-side `staging` build variant**: installs alongside release builds with
  its own `.staging` applicationId, launcher label, and gitignored
  `.env.staging.local` (including optional staging HTTP Basic Auth + `X-Scout-Token`).
- **Privacy & Terms links** added directly under Settings → About.

## 1.3.0 — 2026-08-08
- **Resupply FIT encoding** unified: `poi_type` 9 + detail (WATER / FOOD /
  REPAIR), matching SCENERY and CLOSURE. Legacy types 3 / 7 / 8 still parse.
- Ride recovery persists resupply detail tallies.

## 1.2.0 — 2026-08-08
- Scenery picker label **ARCHITECT** (was ARCH); FIT code unchanged.
- Undo window unified to **3 s** for all tiles (was 6 s for two-tap tiles).

## 1.1.0 — 2026-08-08
- Tile label **NOTICE** (was BEWARE); FIT type code 1 stays `DANGER`.
- **NOTICE** and **SCENERY** detail pickers (two-tap, same flow as closure and
  surface); timeout commits `UNKNOWN`.
- Grid layout: **RESUPPLY** top-left, **NOTICE** middle-right (swapped with
  **RESUPPLY**).
- Ride recovery persists notice and scenery detail tallies.

## 1.0.2
- Analytics wording, splash/intro polish, and related fixes.

## 1.0.0
- First Android release: ride session, tag grid/pickers, GPS, FIT writer, BLE/ANT+
  radar, settings, export.
