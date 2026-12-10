# Scout — Google Play Data safety form

Use this when filling in **Play Console → App content → Data safety**.
This document is written for any Scout build or fork; replace `<your-instance>`
with your own Atlas host (for the official Cycling Commons build,
`https://cyclingcommons.org`).

Scout records **locally first** — no mandatory account, no ads, no analytics SDKs,
and no network in the recording path. Riders may **optionally** sign in to the
configured Atlas instance and send selected tags, surface stretches, and photos to
their private Scout inbox over HTTPS. The full FIT file and GPS route are **never**
uploaded automatically or via direct send.

| Related doc | Role |
| --- | --- |
| [PERMISSIONS.md](PERMISSIONS.md) | What each Android permission is for |
| [TECHNICAL.md](TECHNICAL.md) §9–10 | FIT payload, declared permissions |
| [LEGAL.md](LEGAL.md) | In-app safety / policy copy (`legal.json`) |
| [SHARING.md](../../docs/SHARING.md) | Optional sign-in and draft/photo upload contract |
| [SPEC.md](../../docs/SPEC.md) §2.4 | Product privacy principles |

**Privacy policy URL (store listing + form):** `https://<your-instance>/privacy`
(official build: `https://cyclingcommons.org/privacy`)

---

## Quick answers

| Question | Scout answer |
| --- | --- |
| Does your app collect or share user data? | **Yes — collects** (locally on device, and optionally sent to the configured Atlas instance when the rider taps **Send**). **Does not share** with third parties, advertisers, or analytics providers. |
| Is all data encrypted in transit? | **Yes** — all optional sign-in and draft/photo uploads use HTTPS (TLS). |
| Can users request data deletion? | **Yes** — delete rides/photos locally in-app, uninstall to remove all local data, sign out / revoke app access, and delete account/inbox drafts on `<your-instance>` (provide your instance's account-deletion URL in Play Console). |
| Independent security review? | **No** (unless you opt in separately). |
| Families / Designed for children? | **No** — general cycling app; not directed at children. |
| Account required? | **No** — recording, tagging, photos, and local export work without an account. |

---

## Data types to declare

Play groups answers into **Collected**, **Shared**, and **Processed ephemerally**.
For Scout, recording data stays on the device; only the items a rider explicitly
chooses to **Send** leave the phone to the configured Atlas instance. Nothing is
**shared** with ad networks, data brokers, or analytics SDKs.

### 1. Location — **Collected**

| Field | Answer |
| --- | --- |
| Collected? | **Yes** |
| Shared? | **No** |
| Required or optional? | **Required** for recording rides with usable tag coordinates (optional for standalone photos) |
| Purpose | **App functionality** |
| Ephemeral? | **No** — written into local FIT/photo sidecars, and tag/stretch/photo coordinates are sent when the rider taps **Send** |

**What:** GPS latitude/longitude (and speed when available) while a ride is
**RUNNING**, plus a one-shot GPS fix when taking a standalone photo. When sending
to an Atlas inbox, only individual tag coordinates, bounded surface stretch lines,
and photo coordinates are transmitted — never the full ride trace.

**What is NOT collected:** background “all the time” location, geofencing, or
location for ads/analytics.

---

### 2. Photos / videos — **Collected** (optional, rider-initiated)

| Field | Answer |
| --- | --- |
| Collected? | **Yes** (only if the rider takes or picks a photo) |
| Shared? | **No** |
| Required or optional? | **Optional** |
| Purpose | **App functionality** |

**What:** JPEGs the rider takes or picks (during or outside a ride), stored in
app-private storage with optional title, short note, GPS fix, and compass bearing.
Uploaded to the configured Atlas instance only when the rider explicitly taps
**Send** (server strips EXIF).

**What is NOT collected:** the camera roll as a whole, contacts, or unrelated
files. Gallery picks use the Android system photo picker (one-shot access).

---

### 3. Personal info — **Collected** (optional sign-in only)

| Field | Answer |
| --- | --- |
| Subtypes | **User IDs** and **Name** (display name returned by `GET /v1/me`) |
| Collected? | **Yes** (only if the rider signs in to the configured Atlas instance) |
| Shared? | **No** |
| Required or optional? | **Optional** |
| Purpose | **Account management** / **App functionality** |

**What:** OAuth 2.0 PKCE sign-in stores encrypted tokens (Android Keystore) plus
the account's `id` and `display_name` so Scout can show who is signed in and send
drafts to their private inbox. Scout does not request or store the rider's email.

---

### 4. Files and docs — **Collected** (on device)

| Field | Answer |
| --- | --- |
| Collected? | **Yes** (stored on device in `files/rides/` and `files/photos/`) |
| Shared? | **No** (unless user explicitly uses system Share) |
| Purpose | **App functionality** |

**What:** FIT ride files and companion photo/metadata sidecars stored in
app-private storage until the rider deletes them.

---

### 5. App activity — **Collected** (in-app ride tags only)

| Field | Answer |
| --- | --- |
| Collected? | **Yes** |
| Shared? | **No** |
| Purpose | **App functionality** |

**What:** Tag taps, surface stretches, and optional rear-radar observations
recorded into local FIT files (and raw tag/stretch drafts when the rider taps
**Send**). Not behavioral analytics or page-view tracking.

---

### 6. Device or other IDs — **Collected** (optional radar pairing)

| Field | Answer |
| --- | --- |
| Collected? | **Yes** (only if user pairs a BLE radar) |
| Shared? | **No** |
| Required or optional? | **Optional** |
| Purpose | **App functionality** |

**What:** Bluetooth MAC address (and advertised name) of the rider's saved rear
radar, stored locally so Scout can reconnect on the next ride.

**What is NOT collected:** advertising ID, IMEI, or analytics device IDs.

---

## Data types you can skip

Declare **No** for these unless your fork adds them:

| Category | Why skip |
| --- | --- |
| Email address / phone / physical address | Not requested by Scout (`GET /v1/me` returns `id` and `display_name` only) |
| Financial info | No payments in app |
| Health & fitness (HR/calories) | Scout does not read HR or body sensors |
| Messages / Audio / Calendar / Contacts | None |
| Web browsing / Search history / Installed apps | None |
| Diagnostics / crash logs to developer | No crash or analytics SDK |
| Advertising ID | None |

---

## Security practices

| Practice | Scout |
| --- | --- |
| Data encrypted in transit | **Yes** — HTTPS (TLS) for discovery, OAuth, and draft/photo uploads |
| Data encrypted at rest | OAuth tokens encrypted with **Android Keystore (AES-256-GCM)**; ride/photo files in app-private storage under Android full-disk encryption |
| Users can request deletion | **Yes** — in-app delete + uninstall + OAuth sign-out/revoke + account deletion URL on `<your-instance>` |
| `android:allowBackup` | **`false`** — rides, photos, and tokens are not auto-backed up to Google |

---

## Store listing alignment

Keep your Play listing consistent with this form and [PERMISSIONS.md](PERMISSIONS.md):

- **Privacy policy:** `https://<your-instance>/privacy` (must explicitly name your Scout app, explain optional sign-in and tag/photo uploads, retention periods, and deletion).
- **Account deletion URL:** point to your instance's account/data deletion page.
- **App access:** explain that recording works without sign-in; optionally include a demo test account so Play reviewers can verify the Sign-in → Send flow.
- **Foreground service (`FOREGROUND_SERVICE_LOCATION`):** provide a short (~15 s) screen recording showing ride recording starting and the ongoing recording notification.
- **Fork note:** if your fork disables direct upload (no server configured), you can omit **Personal info** and mark uploads as local-only.
