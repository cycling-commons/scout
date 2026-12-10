# Scout — Android permissions

What the system dialogs mean, what Scout uses them for, and what to choose.
Scout records **locally first** — no mandatory account, no analytics, and no
network in the recording path.

| Related doc | Role |
| --- | --- |
| [SETUP.md](SETUP.md) | Install / first run |
| [TESTING.md](TESTING.md) | Device smoke checklist |
| [TECHNICAL.md](TECHNICAL.md) | Declared permissions / FGS |
| [PLAY-DATA-SAFETY.md](PLAY-DATA-SAFETY.md) | Google Play Data safety answers |

Change later anytime: **Settings → Apps → Scout → Permissions**.

---

## 1. Location (precise vs approximate)

**Dialog wording (typical):** allow Scout to access this device’s location — often
with **Precise** / **Approximate**.

| Choice | What Android gives | For Scout |
| --- | --- | --- |
| **Precise** (`ACCESS_FINE_LOCATION`) | GNSS / fused fix, typically metres outdoors | **Required** for usable tag coordinates, FIT tracks, and geolocated photos |
| **Approximate** (`ACCESS_COARSE_LOCATION`) | Rough cell/Wi‑Fi position, often 100–500+ m | **Not enough** — tags and photos can land on the wrong street |

**Choose Precise.** Scout turns continuous GPS on only while a ride is **RUNNING**
(updates stop on Pause/Stop), and requests a single one-shot fix when you take a
standalone photo outside a ride.

Scout does **not** request “allow all the time” / background location — the
recording foreground service covers an active ride while the session is open.

---

## 2. Nearby devices (Bluetooth)

**Dialog wording (typical):** “Allow Scout to find, connect to, and determine
the relative position of nearby devices?”

That is Android 12+ packaging of **Bluetooth scan / connect**
(`BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`). Scout uses it only to:

- **Scan for** a bike radar on the pair screen  
- **Connect** to your saved radar while a ride is RUNNING  

It is **not** GPS, and Scout does **not** track other phones or people.

| Choice | Effect |
| --- | --- |
| **Allow** | BLE radar pairing and in-ride connection work |
| **Don’t allow** | Tagging + GPS still work; strip stays `no radar` until allowed |

ANT+ radar (when the phone / USB stick supports it) goes through ANT Radio
Service and does not require this permission.

---

## 3. Notifications

**Dialog wording (typical):** “Allow Scout to send you notifications?”

Android 13+ requires this for the **ongoing recording notification** while a
ride is open (foreground service), e.g. “Scout ride — Recording” / “Paused — tap
to open”.

Scout does **not** send marketing, promo, or push notifications.

| Choice | Effect |
| --- | --- |
| **Allow** | Normal recording + visible ride notification |
| **Don’t allow** | May limit background / FGS recording on newer Android — **allow for real rides** |

---

## 4. Camera (and compass bearing)

**Dialog wording (typical):** allow Scout to take pictures and record video.

Scout uses **Camera** only when you tap **Take photo** (during or outside a ride).
Choosing an existing picture uses Android's system document picker (`ACTION_OPEN_DOCUMENT`)
and does **not** need broad Photos/Media library access (`READ_MEDIA_IMAGES`).
Scout declares `ACCESS_MEDIA_LOCATION` so Android returns the picked photo's original
unredacted EXIF GPS coordinates and timestamp (via `MediaStore.setRequireOriginal()`)
when reading the file you chose.

While capturing a photo, Scout briefly reads the device's orientation/compass
sensors to record camera **bearing** (no runtime permission prompt required; sensor
updates stop immediately once captured).

| Choice | Effect |
| --- | --- |
| **Allow** | You can take photos directly from Scout |
| **Don’t allow** | Tagging still works; you can still **Choose from phone** |

Scout does not record video.

---

## 5. Internet / Network (no runtime prompt)

`INTERNET` and `ACCESS_NETWORK_STATE` are normal Android permissions (no pop-up).

- **Never used while recording** — the recording path is 100% offline.
- Used **only** when you explicitly sign in to the configured Atlas instance or
  tap **Send** to upload selected tags, surface stretches, and photos to your
  private Scout inbox over HTTPS.

---

## 6. Quick “what should I tap?”

First launch / first Start:

1. **Location → Precise** (“while using the app” is enough).  
2. **Nearby devices → Allow** if you use a BLE radar; otherwise optional.  
3. **Notifications → Allow**.  
4. **Camera → Allow** (asked only the first time you tap **Take photo**).

---

## 7. Privacy summary

| Data | Where it goes |
| --- | --- |
| GPS track + tags + optional radar samples | Local `.fit` under app `files/rides/` (never uploaded in full) |
| Ride photos + bearing, title & short note | Local sidecar next to that FIT (`files/rides/<stem>/`) |
| Standalone photos + bearing, title & short note | Local folder (`files/photos/`); photos taken in Scout also save a copy to `Pictures/Scout` (can be turned off in Settings) |
| Direct send (optional, per ride or photo) | Only selected tags, surface stretch lines, and photos to your private Scout inbox over HTTPS |
| Manual share | Only if **you** choose Share → Other apps / Downloads |
| OAuth tokens (optional sign-in) | Encrypted locally with Android Keystore; revoked and wiped on Sign out |
| Ads / analytics | None |
