# Changelog — Scout (iPhone)

Semantic versioning; `MARKETING_VERSION` in `Scout.xcodeproj` is the source of
truth. Tag releases **`iphone/vX.Y.Z`** (see root [README](../README.md#release-tags)).

## 1.4.18 — 2026-12-10

- Feature parity with Android `v1.4.18`:
  - **To send / Sent split**: **Rides & photos** and **Ride photos / Standalone photos** now group items into **To send** and **Sent** sections, hiding Share and Edit buttons on already-sent rides and photos and removing the green *"Sent to inbox"* link from sent rows.
  - **Delete all sent**: bulk delete sent standalone photos from **Rides & photos** or **Standalone photos** (with confirmation; copies in the iPhone Photos library stay untouched).
  - **Ride-level sharing**: ride photos share together with their ride via a single **Share ride** button rather than individually; the Share icon in the top bar highlights only while unsent rides or photos remain.
  - **Save taken photos to gallery**: optional setting (on by default) saves a copy of camera photos taken in Scout directly to the iPhone Photos library (`PHPhotoLibrary` add-only, preserving EXIF GPS, compass bearing, and `DateTimeOriginal`).

## 1.4.13 — 2026-12-10

- **Scenery → NICE ROAD** (FIT `poi_detail = 7`): renamed phone tile label from `ROAD`
  to `NICE ROAD` (Garmin keeps `ROAD`).

## 1.4.12 — 2026-12-10

- **Scenery → ROAD** (FIT `poi_detail = 7`): new append-only scenery option for
  roads that are simply nice to ride, filling the 2×4 scenery picker grid.

## 1.4.11 — 2026-12-10

- Preserve original JPEG bytes verbatim (≤ 15 MB) so EXIF GPS, camera bearing, and
  `DateTimeOriginal` reach the server intact; embed missing EXIF on camera captures
  without re-encoding pixels.
- Picked gallery photos now strictly use their own EXIF GPS/bearing/timestamp and
  prompt the rider (**Use my current location**) before falling back to the phone's
  current position when a photo has no EXIF GPS.

## 1.4.10 — 2026-12-10

- Feature parity with Android `v1.4.10`:
  - **Standalone & in-ride photos**: take or pick a photo anytime (even outside a ride) with GPS, compass bearing (`CLLocationManager` heading + EXIF fallback, guarding against `(0, 0)`), title (max 120), short note (max 300), and live GPS fill while the details sheet is open.
  - **Direct Atlas inbox upload**: OAuth 2.0 PKCE (`S256` + `state` via `ASWebAuthenticationSession`), Keychain token storage, single-flight refresh-token rotation, optional staging Basic Auth + `X-Scout-Token` dual-header support, `POST /v1/photos` + `POST /v1/scout/drafts` with strict schema validation and idempotency keys. Never uploads the full FIT file or route.
  - **Local FIT reader & Send list**: extracts tags, surface stretches (thinned to ≤ 3000 pts), and matched photos locally; includes the interactive **Where did the surface end?** map picker for unfinished stretches and clear photo-licence confirmation guidance (`photo_consent_required`).
  - **UI & Settings**: single Share icon in the top bar (highlighted when rides or standalone photos are ready), **Rides & photos** browser with standalone photos, `"Sent to inbox"` badges, photo edit/delete/share, Account sign-in/out and Privacy/Terms links in Settings.

## 1.0.0 — 2026-09-19

- First iPhone release: ride session, tag grid/pickers, GPS, FIT writer, BLE radar
  (Varia-family + Magene L508-family), settings, photos, Scout zip bundle, share.
- No ANT+ — iPhone has no native ANT+ radio (SPEC §8.2: BLE when ANT+ is absent).
