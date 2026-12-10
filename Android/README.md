# Scout — Android

Phone port of Scout.

## Quick start

1. Follow **[docs/SETUP.md](docs/SETUP.md)** (Android Studio + SDK + Studio JBR).
2. Open the `Android/` folder in Android Studio.
3. Run the `app` configuration.

## Contracts

| Doc | Role |
| --- | --- |
| [Product spec](../docs/SPEC.md) | Behaviour, timings, radar policy, battery principles |
| [Sharing contract](../docs/SHARING.md) | Optional OAuth sign-in & direct tag/photo upload to an Atlas inbox |
| [Atlas server spec](../docs/ATLAS-SERVER.md) | Backend requirements for ride/draft ingest |
| [Customization](../docs/CUSTOMIZATION.md) | Help JSON, instance URL, fork setup |
| [Data format](../docs/DATA-FORMAT.md) | On-disk channels & parser rules |
| [Technical platform spec](docs/TECHNICAL.md) | Android stack, modules, sensors, FIT, phases |
| [Setup](docs/SETUP.md) | Install Android Studio, SDK, run on device/emulator |
| [Permissions](docs/PERMISSIONS.md) | What the system permission dialogs mean |
| [Play Data safety](docs/PLAY-DATA-SAFETY.md) | Google Play Console Data safety form answers |
| [Testing](docs/TESTING.md) | Unit, FIT, device, field, and battery test plan |
| [Roadmap](docs/ROADMAP.md) | Post–P6 ideas (ride recovery, sharing, …) |
| [Legal overlay](help/README.md#files) | Safety / policy JSON template (`legal.example.json` → `legal.json`) |
| [Help content](help/README.md) | In-app help JSON template (`help.example.json` → `help.json`) |
| `.env.example` | Instance URL & OAuth client ID template (overrides: `.env.dev.local` for debug/release, `.env.staging.local` for the `staging` variant — both gitignored) |

## Layout

| Module | Role |
| --- | --- |
| `domain/` | Pure Kotlin: codes, queue, undo tallies, pickers, radar decode / vehicle mirror |
| `fit/` | Original FIT encoder (SPEC sample fields only) |
| `app/` | Compose UI, GPS, BLE/ANT+ radar, FGS, settings |

## Versioning

`versionName` / `versionCode` live in `app/build.gradle.kts`; release notes in
[CHANGELOG.md](CHANGELOG.md). On each Play (or sideload) release, tag the commit
**`android/vX.Y.Z`** to match `versionName` (see root
[README — Release tags](../README.md#release-tags)).

## License

[MIT](../LICENSE) © BikeCoders.

## Status

- [x] Shared product + data specs
- [x] Android technical + setup docs
- [x] P0/P1 — ride session, tag grid/pickers, FGS, domain tests
- [x] P2 — GPS + FIT writer
- [x] P3 — BLE radar
- [x] P4 — ANT+ + battery hygiene / measure checklist
- [x] P5 — settings / export polish
- [x] P6 — battery pass (demand-driven loop, streaming FIT writer), brand design system, light/dark
- [x] Photos (in-ride & standalone with GPS + compass bearing, title, short note) + optional OAuth 2.0 PKCE sign-in and direct draft/photo upload to Scout inbox (`Send list` + `Set the end` map) + side-by-side `staging` build variant
