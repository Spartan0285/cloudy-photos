# AirPlay on the Cloudy Photos frame — research & v-next foundation

Forward-looking research for a **future** version. Nothing here is wired into the shipping
app. The companion stubs live in `app/src/main/java/com/adam/photoframe/airplay/` and compile
against the **existing** SDK/deps only (no new Gradle dependencies, no manifest changes).

**Context that matters for licensing:** this is a *private, single-device gift*, sideloaded onto
one rooted Android 13 frame, never distributed on any store. That removes Play Store policy
pressure and makes GPL/LGPL code and reverse-engineered protocol work *usable in practice* — but
every option's license is still recorded below so the decision is informed, not blind.

---

## TL;DR verdict

| Capability | Verdict | Why |
|---|---|---|
| **Receiver — PHOTOS** — iPhone → frame (AirPlay a still) | **BUILT, pure-Kotlin, no NDK.** See [§9](#9-what-shipped-the-pure-kotlin-photo-receiver). Infrastructure proven end-to-end on the frame; the one open question (does *modern* iOS still use the simple path?) is a device test. | The photo API is the *legacy AirPlay-1* path — a raw-JPEG `PUT /photo`, historically unauthenticated. It is **not** what UxPlay/RPiPlay implement (those are mirroring). No FairPlay, no H.264, no crypto needed. |
| **Receiver — MIRRORING/VIDEO** — iPhone → frame | **Hard, deferred** on this rooted frame, via a native C/C++ port (UxPlay/RPiPlay lineage). The hardest piece and least certain. | Protocol is proprietary & encrypted; needs FairPlay handshake + bundled reverse-engineered keys + an H.264 decode path. Real work = NDK + GStreamer-equivalent, not a weekend. |
| **Sender** — frame → Apple TV (cast the slideshow) | **Partially feasible, photos-first.** Photo/still casting over the legacy HTTP `/photo` API is the realistic target; `/play` video and mirroring are much harder. | The legacy AirPlay HTTP API for photos is simple (an HTTP PUT). Modern Apple TVs increasingly require AirPlay 2 pairing (SRP/HKDF/Curve25519), which raises the bar. |

Recommendation for v-next is in [§6](#6-recommendation-for-v-next).

---

## 1. How AirPlay works (the parts that gate an implementation)

AirPlay is really several protocols sharing one brand. Discovery is open; everything after the
handshake is proprietary and, on modern devices, encrypted.

### 1.1 Discovery (the easy, fully-open part)
Devices advertise over **mDNS / Bonjour (DNS-SD)**. The relevant service types:

- `_airplay._tcp` — AirPlay video/photo/mirroring service (the HTTP server).
- `_raop._tcp` — "Remote Audio Output Protocol", the audio service (name is the MAC-ish id).
- `_airplay._tcp` TXT records carry a **`features`/`flags` bitfield** advertising which
  capabilities a device supports (photo support is one bit; FairPlay-protected video is another)
  plus `model`, `srcvers`, `pi`/`pk` (pairing public key), `deviceid`, etc.

**On Android this needs no Bonjour library.** `android.net.nsd.NsdManager` (API 16+) does both
discovery (`discoverServices`) and advertising (`registerService`) of these service types. That is
exactly what the stubs use. (Caveat: `NsdManager`'s TXT-record support is limited/awkward on older
APIs; for rich TXT parsing a real build often drops to a raw mDNS lib like jmDNS — documented in
§7, not added.)

### 1.2 Transport & control
- The AirPlay device runs an **HTTP/1.1 server**. The sender issues requests like `POST /play`,
  `PUT /photo`, `GET /playback-info`, `POST /rate`, `POST /stop`.
- A **reverse channel** is opened with `POST /reverse` + `Upgrade: PTTH/1.0` ("HTTP backwards"),
  letting the server push events (playback status, volume) back to the client.
- Audio (RAOP) uses RTSP + RTP, with ALAC/AAC and its own encryption.

### 1.3 Pairing & encryption (the wall)
This is what makes AirPlay hard, and it has gotten *harder* over time:

- **Legacy AirPlay (1) photo/video** over the HTTP API was, historically, largely unauthenticated
  on the LAN — a plain `PUT /photo` with JPEG bytes would display an image. This is why "beam a
  photo to Apple TV" was an easy early hack. Still works against some targets; increasingly gated.
- **FairPlay DRM**: protected video and mirroring negotiate FairPlay keys. Open-source receivers
  ship a reverse-engineered **PlayFair** module with extracted/synthesized keys to satisfy the
  handshake. This is the legally grey, GPL-encumbered piece.
- **AirPlay 2 pairing** (modern Apple TV / HomePod): a pair-setup/pair-verify handshake built on
  **SRP-6a**, **Ed25519/Curve25519 (X25519)**, **HKDF**, and **ChaCha20-Poly1305** — the same
  crypto family as HomeKit. Mirroring frames are then AES-encrypted. Reimplementing this is a
  substantial, fiddly effort; it is the reason a "pure photos PUT" sender may fail on a 2nd/3rd-gen+
  Apple TV that insists on pairing.

### 1.4 Mirroring specifics
Screen mirroring sends an **H.264 elementary stream** plus timing/sync data over the encrypted
channel. A receiver must (a) complete the FairPlay/AirPlay-2 handshake, (b) decrypt, and (c) feed
NAL units into a decoder. On Android that decoder is **`MediaCodec`** (hardware H.264 is available
on the frame's SoC). Decode is the *tractable* half; the handshake/decrypt is the hard half. The
exact framing of mirroring was never fully documented — it's reverse-engineered and version-fragile.

---

## 2. Receiver options (iPhone → frame)

The frame would advertise `_airplay._tcp` and run the server. There is **no maintained, pure-Java
Android receiver library** — every serious receiver is C/C++ and would be an NDK port.

| Project | Lang | What it does | License | Fit / notes |
|---|---|---|---|---|
| **UxPlay** (`FDH2/UxPlay`) | C/C++ (GStreamer) | AirPlay **2** mirroring + audio receiver for Linux/macOS/BSD. Actively maintained; the de-facto reference today. | **GPL-3.0** | Best-maintained lineage. Depends on GStreamer — on Android you'd replace the GStreamer sink with `MediaCodec`/`AudioTrack`, a real porting job. GPL is fine for a private gift. |
| **RPiPlay** (`FD-/RPiPlay`) | C/C++ (OpenMAX) | AirPlay **mirroring** receiver for Raspberry Pi; UxPlay's ancestor. | Repo **GPL-3.0**; `lib/` mirroring code **LGPL-2.1+**; bundled **`lib/playfair` is GPL** (reverse-engineered FairPlay). | Cleaner `lib/` split than UxPlay. Pi/OpenMAX-specific video path must be rewritten for Android. |
| **dsafa22 AirplayServer (Android)** | C/C++ + Java/JNI | Was an AirPlay-2 **mirroring server for Android** built on shairplay — the closest thing to a drop-in. | (was) GPL-ish | **Repo appears gone.** Forks survive inside RPiPlay/UxPlay history. Can't verify current state/license — treat as archaeology, not a dependency. |
| **android-airplay-server** (`jqssun/...`, F-Droid `io.github.jqssun.airplay`) | Kotlin/Java wrapper over **C UxPlay lib** | A packaged Android receiver app (on F-Droid). | GPL (inherits UxPlay) | **Most valuable reference**: proof an Android receiver works, and a map of how to bridge UxPlay through JNI + `MediaCodec`. Not a library to import; read it. |
| **shairport-sync** | C | Audio-only (RAOP) AirPlay receiver, very mature. | various (mostly permissive/GPL mix) | Only if "AirPlay music to the frame's speakers" becomes a goal. No video. |

**Receiver bottom line:** the credible path is "port the UxPlay/RPiPlay C core to Android NDK,
swap the video/audio sink to `MediaCodec`/`AudioTrack`, ship the PlayFair keys". Discovery and
decode are easy on this hardware; the FairPlay/AirPlay-2 handshake and version drift are the risk.
Root doesn't change much here (no special perms needed to run a userspace HTTP/mDNS server), but it
helps if a low port or privileged socket is ever wanted.

---

## 3. Sender options (frame → Apple TV)

The frame would discover `_airplay._tcp` targets and push stills/video to them.

| Project | Lang | What it does | License | Fit / notes |
|---|---|---|---|---|
| **open-airplay** (`jamesdlow/open-airplay`) | Java (+ others) | Client libs for the AirPlay protocol; photo/video client. Uses **JmDNS** for Bonjour. | Apache-2.0 (per repo) | Dated but **the cleanest Java sender reference**. Shows the HTTP `/photo` + `/play` calls. Good to transcribe into Kotlin; don't expect AirPlay-2 pairing. |
| **DroidPlay** (`tutikka/DroidPlay`) | Java (Android) | Android AirPlay **client**: discovers Apple TV/AirServer, **beams photos** and video. | (check repo) | A working Android sender app — read its discovery + `PUT /photo` flow. Full app, not a lib. |
| **serezhka/java-airplay-lib** | Java | Build AirPlay-**2** *servers* (receiver side). | **MIT** | MIT crypto/pairing code (SRP, curve) is reusable even though the project targets the receiver — handy if sender-side AirPlay-2 pairing is attempted. |
| **AP4J** | Java | Java AirPlay video client (listed in open-airplay). | (check) | Older video-client reference. |
| Google **Cast** SDK | — | *Not AirPlay.* Casts to Chromecast, not Apple TV, and needs Play Services. | — | Out of scope — noted only to rule it out. |

**Sender bottom line:** a **photo/still sender** over the legacy HTTP `/photo` API is the realistic
first deliverable and maps naturally onto a photo frame ("show the current slide on the Apple TV").
Discovery via `NsdManager`, then an HTTP `PUT /photo` of the JPEG. The risk is modern Apple TVs that
demand AirPlay-2 pairing before accepting `/photo`; if the target Apple TV is older or set to
"Allow access: Anyone on the same network / Everyone", the simple path is likely to work.

---

## 4. Android-specific constraints & assets

- **Discovery is free**: `android.net.nsd.NsdManager` handles both browse and advertise for
  `_airplay._tcp` / `_raop._tcp`. No Bonjour dependency needed for basic discovery. (Rich/repeated
  TXT parsing is weak pre-API-33 — a real receiver that must *publish* a correct `features` TXT may
  need jmDNS; documented in §7.)
- **H.264 decode (receiver)**: `android.media.MediaCodec` + a `Surface`. The frame's SoC has
  hardware AVC — this is the comfortable part.
- **JPEG display (sender target / receiver)**: already solved in-app via Coil.
- **HTTP server/client**: a tiny embedded HTTP server (receiver) / `HttpURLConnection` or OkHttp
  (sender). No new dep strictly required for a client; the PUT is trivial.
- **Root is available** but **not required** for userspace mDNS + HTTP. Root only matters if a
  privileged port or raw socket is later needed.
- **targetSdk 30 / minSdk 24**: `NsdManager` works across this range. `MediaCodec` async mode is
  fine on API 24+.
- **No Google Play Services** — rules out the Cast SDK, irrelevant to AirPlay anyway.
- **Native build**: a receiver port means adding `externalNativeBuild` (CMake) + `.cpp` sources +
  ABI filters (the project already restricts to `armeabi-v7a`, `arm64-v8a`). That is a build-system
  change for later, documented in §7 — **not** done here.

---

## 5. The hard/uncertain bits (be honest about risk)

1. **FairPlay / AirPlay-2 pairing** is the dominant risk for both directions on *modern* Apple
   hardware. Legacy paths may "just work"; modern ones need a full HomeKit-style handshake.
2. **Mirroring receive** is the single hardest feature — handshake + decrypt + decode + A/V sync,
   all against an undocumented, version-drifting stream. Treat as a stretch goal, not a promise.
3. **Protocol version drift**: Apple changes srcvers across iOS/tvOS releases; reverse-engineered
   receivers routinely break and chase fixes.
4. **Legal/licensing**: PlayFair (FairPlay keys) is reverse-engineered and GPL-encumbered. For a
   private, non-distributed gift this is low practical risk, but it is noted, not waved away.

---

## 6. Recommendation for v-next

Ship in this order, smallest achievable first:

1. **Discovery UI (both directions)** — list AirPlay devices on the LAN with `NsdManager`. Zero
   protocol risk, immediately useful, and it's the shared foundation. *(The stubs already scaffold
   this.)*
2. **Sender: photo casting** — `PUT /photo` the current slide's JPEG to a chosen Apple TV. Works
   against legacy/permissive targets; degrade gracefully when pairing is demanded. Best
   effort/reward ratio for a *photo frame*.
3. **Sender: AirPlay-2 pairing** (optional) — add SRP/X25519/HKDF pairing (crib from
   `java-airplay-lib`, MIT) only if real Apple TVs reject the simple PUT.
4. **Receiver: audio-only** (optional) — shairport-style RAOP if "play music through the frame" is
   wanted.
5. **Receiver: photo/video + mirroring** (stretch) — NDK port of UxPlay/RPiPlay with a `MediaCodec`
   sink. Largest effort, least certain; schedule last.

Achievable with confidence: **discovery + photo sender**. Everything past pairing is "plan for it,
don't promise it."

---

## 7. What a *real* implementation would add (documented, NOT applied)

> None of the following is added by this change. Recorded so a future version knows the cost.

### 7.1 Permissions (`AndroidManifest.xml`)
Already present and sufficient for discovery + a LAN HTTP client/server:
`INTERNET`, `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`.

Would likely be **added** for a real build:
```xml
<!-- NsdManager multicast / to keep discovery alive reliably on some OEM builds -->
<uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE" />
<!-- API 33+: local network service discovery is a runtime-gated capability on newer Android;
     harmless/ignored on this targetSdk-30 build but needed if compileSdk/targetSdk are raised -->
<uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES"
    android:usesPermissionFlags="neverForLocation" />
<!-- A foreground receiver (embedded HTTP/mDNS server) should run as a foreground service -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<!-- Acquire a MulticastLock programmatically (no manifest entry) via WifiManager for mDNS. -->
```
A receiver service would also declare a `<service>` (foreground, type `mediaPlayback`/`connectedDevice`).

### 7.2 Gradle dependencies (none added here)
Only if/when needed:
- `org.jmdns:jmdns:3.5.x` — **Apache-2.0** — richer mDNS/TXT than `NsdManager` (receiver
  *advertising* a correct `features` TXT). *Not needed for basic discovery.*
- An embedded HTTP server for the receiver, e.g. `org.nanohttpd:nanohttpd:2.3.1` (**BSD-3**) or
  Ktor CIO server. The sender needs no server dep (`HttpURLConnection`/OkHttp PUT).
- `media3` is **already present** (`media3-exoplayer`, `media3-ui`) and covers client-side playback;
  raw mirror decode would use the platform `MediaCodec` (no dep).
- A crypto lib is **not** required — `javax.crypto` (ChaCha20-Poly1305 on API 28+), BouncyCastle, or
  hand-rolled SRP/X25519 cover AirPlay-2 pairing; `java-airplay-lib` (MIT) can be vendored.
- For a receiver NDK port: `externalNativeBuild { cmake { ... } }` + the UxPlay/RPiPlay C sources
  (GPL-3.0) — a native-build addition, not a Gradle artifact.

### 7.3 Build-system changes (receiver only)
`externalNativeBuild`/CMake, `.cpp` under `src/main/cpp`, keep existing ABI filters. Not applied.

---

## 7b. What shipped first: the photo sender (beta)

The **photo sender** from §6 step 2 is now built and wired (the first concrete AirPlay feature):

- `airplay/AirPlaySender.kt` — `HttpAirPlaySender`, a real legacy-HTTP-API sender over
  `HttpURLConnection` (no new dependency). `start()` probes `GET /server-info`; `sendPhoto()` does
  `PUT /photo` with the JPEG bytes and headers `Content-Type: image/jpeg`, `X-Apple-Session-ID`,
  `X-Apple-Transition`, `X-Apple-AssetKey`; `stop()` does `POST /stop`. 4 s connect / 8 s read
  timeouts. Returns a `CastResult` (OK / UNREACHABLE / NEEDS_PAIRING / FAILED).
- `airplay/AirPlayDiscovery.kt` — now also acquires a `WifiManager.MulticastLock` while browsing
  (released on `stop()`), because mDNS multicast is otherwise dropped on this frame's Wi‑Fi stack.
- `AndroidManifest.xml` — added `CHANGE_WIFI_MULTICAST_STATE` (for the MulticastLock) and registered
  the beta `AirPlayActivity`. `targetSdk` is 30, so `NEARBY_WIFI_DEVICES` is **not** needed. The
  sender needs no foreground service.
- `AirPlayActivity.kt` + a **Settings → AirPlay (beta)** row — an isolated device picker: live
  `NsdManager` discovery lists receivers; tapping one casts the current slide
  (`prefs.lastFrameId`'s cached JPEG, or a generated "Cloudy Photos" test card if the frame hasn't
  shown a photo yet). The shipping slideshow/library view code is untouched. The picker screen shows
  only device names + a status line, never the photo, so it is safe to view.

### The AirPlay‑2 pairing limitation (the known wall)
Modern Apple TVs / HomePods require an **AirPlay‑2 pairing handshake** (SRP‑6a / X25519 / HKDF /
ChaCha20‑Poly1305 — the HomeKit crypto family, §1.3) before they will accept `/photo`. A pairing‑
gated receiver rejects the unpaired `PUT /photo` (or even `GET /server-info`) with **HTTP 401/403**.
The sender detects that status and returns `CastResult.NEEDS_PAIRING`, and the UI surfaces a clear
"this receiver needs pairing, not supported yet" message (an iOS‑style alert) instead of failing
silently. Casting therefore works today only against **legacy Apple TVs** or receivers set to
**AirPlay → Allow Access → Anyone on the Same Network / Everyone**. Implementing pairing itself
(crib from the MIT `java-airplay-lib`) is the documented next step (§6 step 3) and is **not** done.

### The receiver — photos now built (see §9)
The earlier "receiver = NDK port of UxPlay" framing conflated two very different jobs. **Photos** turn
out to be the *easy, legacy* path and are now built in pure Kotlin — see [§9](#9-what-shipped-the-pure-kotlin-photo-receiver).
Only **mirroring/video** still needs the UxPlay/RPiPlay NDK port with a `MediaCodec` sink plus the
FairPlay/AirPlay‑2 handshake (§2/§5); that remains scheduled last.

## 8. Sources

- RPiPlay — https://github.com/FD-/RPiPlay
- UxPlay — https://github.com/FDH2/UxPlay
- android-airplay-server (F-Droid `io.github.jqssun.airplay`) — https://github.com/jqssun/android-airplay-server · https://f-droid.org/en/packages/io.github.jqssun.airplay/
- open-airplay (Java sender refs) — https://github.com/jamesdlow/open-airplay
- DroidPlay (Android client) — https://github.com/tutikka/DroidPlay
- java-airplay-lib (MIT, AirPlay-2 pairing crypto) — https://github.com/serezhka/java-airplay-lib
- Unofficial AirPlay Protocol Specification — https://openairplay.github.io/airplay-spec/print.html · photos: https://openairplay.github.io/airplay-spec/photos/http_requests.html
- AirPlay (Wikipedia, protocol/history) — https://en.wikipedia.org/wiki/AirPlay
- Android `NsdManager` — https://developer.android.com/reference/android/net/nsd/NsdManager

---

## 9. What shipped: the pure-Kotlin photo receiver

The **receiver** direction's *photo* path is now implemented and wired, **with no native code** — the
research above (§2/§5) over-estimated this by assuming the receiver had to be an NDK port of UxPlay.

### 9.1 The key correction
UxPlay/RPiPlay are **mirroring + audio** receivers; they do **not** implement `PUT /photo` (verified by
reading `raop_handlers.h` — the only image handling is cover-art inside `SET_PARAMETER`). AirPlaying a
*still* from the Photos app uses the old **AirPlay-1 photo HTTP API** (openairplay spec §5.1): a plain
`PUT /photo` whose body is the raw JPEG, headers `X-Apple-Session-ID` / `X-Apple-AssetKey` /
`X-Apple-Transition`, answered with `200` + `Content-Length: 0`. No FairPlay, no H.264, no pairing
crypto. So the credible photo-receiver is pure Kotlin on top of `NsdManager` + a tiny socket server.

### 9.2 What was built
- **`airplay/AirPlayPhotoReceiver.kt`** (new) — the concrete `AirPlayReceiver`:
  - mDNS advertise of `_airplay._tcp` on **port 7000** via `NsdManager.registerService`, holding a
    `WifiManager.MulticastLock` (this frame drops multicast otherwise — same reason as discovery).
  - A **legacy TXT record set** chosen to present an un-paired, photo-capable receiver so iOS picks the
    simple path: `features=0x2023` (Video|Photo|Slideshow|PhotoCaching, **no** FairPlay/AirPlay-2 bits),
    `model=AppleTV2,1`, `srcvers=130.14`, `pw=false`, `protovers=1.0`.
  - An embedded **raw-socket HTTP/1.1 server** (persistent-connection aware, binary-safe body reads)
    handling `GET /server-info` (XML plist), `GET /info` (bplist), `PUT /photo` → `onPhotoReceived`,
    `POST /stop` → `onSessionEnded`, `POST /reverse` (PTTH 101 upgrade), and benign acks for
    `/playback-info` `/play` `/rate` `OPTIONS`. **Every request is logged** (tag `AirPlayRx`).
  - `/pair-setup` `/pair-verify` `/fp-setup` `/auth-setup` are logged-loud + `403` — if iOS reaches
    for these it means that iOS version refuses the simple path (see §9.4).
  - **Crash-safe**: the app is the HOME launcher, so every socket/NSD call is wrapped; failures are
    logged + surfaced via `onError`, never thrown.
- **`airplay/AirPlayReceiver.kt`** — `create()` now returns `AirPlayPhotoReceiver` (the old
  `StubAirPlayReceiver` is kept only for reference); added an `onSessionEnded()` listener callback.
- **`SlideshowActivity.kt`** — starts the receiver in `onResume`, stops it in `onPause`/`onDestroy`; an
  incoming JPEG is decoded and shown **full-screen (fit-center, black bars) over the slideshow** on a
  programmatically-added overlay `ImageView`, held 2 min or until the next still / `POST /stop`, then
  faded out to reveal the slideshow. No layout XML changes; self-contained.

No new Gradle dependencies, no manifest changes (the existing `CHANGE_WIFI_MULTICAST_STATE` suffices;
`targetSdk 30` means `NEARBY_WIFI_DEVICES` is not required).

### 9.3 Verified on the frame (2026-12-23, device `192.168.68.140`)
Everything **except the real-iPhone handshake** is confirmed working end-to-end:
- `dns-sd -B _airplay._tcp` from a Mac on the LAN lists **"Cloudy Photos"** alongside the real Apple TVs.
- `dns-sd -L` shows the exact TXT above, reachable at `:7000`.
- `GET /server-info` → `200` with the legacy plist (logged).
- `curl -X PUT --data-binary @test.jpg …/photo` → `200`; logcat shows `PHOTO received` →
  `showing received photo`; a frame screenshot confirms the JPEG is **displayed full-screen**.

So the receive→display pipeline is proven. What a curl client can't prove is step 9.4.

### 9.4 The one open question — the on-device iPhone test
Whether a **modern iPhone** (a) shows "Cloudy Photos" in its AirPlay picker and (b) uses the simple
`PUT /photo` path vs. demanding AirPlay-2 pairing/FairPlay is **decided by iOS at runtime** and can only
be answered by sending a photo from a real device while watching `adb logcat -s AirPlayRx`:
- **Best case** — logs show `GET /server-info`/`/info` then `PUT /photo`: **done**, photos work as-is.
- **Pairing case** — logs show `/pair-setup` or `/fp-setup`: that iOS refuses the legacy path. Next step
  is to implement HAP pair-setup/pair-verify (server side) + PlayFair `fp-setup` — all doable in pure
  Kotlin (the sender already has the primitives in `AirPlay2Crypto.kt`: SRP/HKDF/X25519/Ed25519/
  ChaCha20-Poly1305; only a server-role SRP and the PlayFair static-key blob would be new). Still no NDK.

**Tuning knobs** (one place, top of `AirPlayPhotoReceiver.kt`): `FEATURES`, `MODEL`, `SRCVERS`. If the
frame doesn't appear in the picker or iOS demands pairing, these are the first things to experiment with
(e.g. a newer `model`/`srcvers`, or adding/removing feature bits).

### 9.5 Still out of scope (unchanged)
Screen **mirroring**, **video** (`/play` streaming), and the **FairPlay + H.264-decode** path — the
large native effort of §2/§5. Not started; no stubs beyond the loud-logged 403s above.

---

## 10. Device-test round 1 — two advertise bugs (fixed) + the visibility/pairing tension

First round of Adam's on-device testing surfaced two mDNS issues, both now fixed:

### 10.1 Bug — the frame listed itself as a cast target
The frame's **sender** cast picker showed "Cloudy Photos": `NsdManager` reports a device's *own*
`_airplay._tcp` advertisement back to its own discovery. **Fix** (`AirPlayDiscovery.kt`): skip any
resolved service whose TXT `deviceid` equals this frame's own receiver id
(`AirPlayPhotoReceiver.localDeviceId`, the single shared source of that id), with the receiver's
instance name (`AirPlayPhotoReceiver.SERVICE_NAME`) as a backstop for when `NsdManager` drops our TXT.

### 10.2 Bug — the iPhone picker didn't list the frame
Mac `dns-sd` saw the frame, but iOS's picker hid it. **Root cause:** the first-cut *legacy* record
(`features=0x2023`, no `pk`/`pi`, `srcvers=130.14`, `model=AppleTV2,1`) is enough for raw mDNS but
**modern iOS only lists AirPlay-2 receivers** — ones advertising a rich `features` value **plus `pk`
(a public key) and `pi` (a pairing UUID)**. **Fix** (`AirPlayPhotoReceiver.kt`): advertise UxPlay's
proven-listed record — `features=0x5A7FFFF7,0x1E`, `model=AppleTV3,2`, `srcvers=220.68` — and publish
`pk` (this receiver's own Ed25519 public key, stored in its own `airplay_rx` prefs, independent of the
sender's `AirPlayStore`) + `pi` (a stable UUID). `/info` was likewise enriched (pk, pi, 64-bit
features, `statusFlags=68`, name) so iOS doesn't bail after `GET /info`. Verified via `dns-sd -L` and
`GET /info`; the picker listing itself still needs Adam's iPhone to confirm.

### 10.3 The tension this exposes (the real crux)
These two requirements pull against each other:
- To **appear** in a modern iOS picker, the frame must advertise as an **AirPlay-2** device (pk/pi +
  rich features).
- But an AirPlay-2 advertisement very likely steers iOS to the **pair-setup / pair-verify / fp-setup**
  handshake *instead of* the legacy `PUT /photo` — the simple photo path may be reachable only by
  legacy devices that modern iOS no longer lists.

So the likely outcome of the next iPhone test is: **frame now appears**, Adam taps it, and `logcat`
shows iOS hitting `/pair-setup` (or `/fp-setup`) — which the receiver currently logs loudly and `403`s,
so it will connect-then-drop. That is the expected, informative result, not a regression.

**If so, the next phase (still pure Kotlin, no NDK) is to implement the receiver-side handshake:**
HAP **pair-setup** (SRP-6a *server* role) + **pair-verify** (X25519 + Ed25519) + PlayFair **fp-setup**,
then accept the photo inside the established session. The sender already has most primitives in
`AirPlay2Crypto.kt` (TLV8, HKDF-SHA512, X25519, Ed25519, ChaCha20-Poly1305) and `BPlist.kt`; only a
server-role SRP and the PlayFair static-key step would be new. `serezhka/java-airplay-lib` (MIT) is the
reference for the server side.

If instead `logcat` shows `GET /info` → `PUT /photo` (no pairing), we're already done — no further work.

### 10.4 Device-test round 2 — confirmed path (the frame now appears; pairing is the blocker)
Adam retested: **"Cloudy Photos" now appears** in the iPhone's AirPlay picker (visibility fixed).
Tapping it shows **"Unable to Connect — Try again later."** The `AirPlayRx` log is unambiguous:

```
<= GET  /info        ct=application/x-apple-binary-plist len=70
<= POST /pair-setup  ct=application/octet-stream        len=32   → 403 (ours) → iOS retried 3×, gave up
```

**What this tells us (good news):**
- iOS does `GET /info`, accepts our enriched bplist, and proceeds — so the advertisement + `/info` are
  correct.
- The pairing it wants is the **simple transient pairing**: `POST /pair-setup` with a **32-byte
  `application/octet-stream`** body — this is the Curve25519/Ed25519 flow (pyatv "legacy"/transient
  pairing; UxPlay `raop_handler_pairsetup`, the octet-stream variant). It is **NOT** the SRP-6a PIN
  flow (that uses `application/x-apple-binary-plist` bodies) and **NOT** FairPlay. iOS never reached
  `/fp-setup` — it's stuck on the *first, easiest* handshake step, which our 403 refuses.

## 11. Confirmed next phase — receiver-side pair-setup/pair-verify (pure Kotlin)

To get past "Unable to Connect", implement two endpoints (no NDK, no FairPlay, no SRP; all primitives
already in `AirPlay2Crypto.kt` / `BPlist.kt`):

1. **`POST /pair-setup`** (32-byte octet-stream): return this receiver's **32-byte Ed25519 public key**
   (`application/octet-stream`). We already generate + persist that keypair (it's the advertised `pk`).
   Essentially a one-liner response.
2. **`POST /pair-verify`** (octet-stream; first byte = step):
   - **Step 1** (`0x01,0x00,0x00,0x00` + client 32-byte X25519 pub): make an ephemeral X25519 keypair
     (`X25519Util`), ECDH shared secret, derive an AES-CTR key+IV from SHA-512 over the AirPlay
     "Pair-Verify-AES-Key"/"…-IV" labels + shared secret, **Ed25519-sign** (our X25519 pub ‖ client
     X25519 pub) with the long-term key, AES-CTR-encrypt that signature, and respond
     `our_x25519_pub(32) ‖ encrypted_sig(~64)`.
   - **Step 0** (`0x00,…` + encrypted client signature): continue the AES-CTR stream to decrypt, then
     **Ed25519-verify** the client's signature against its pub; respond `200` empty. Session verified.

Scope: ~100–150 lines + the two handlers; primitives (Ed25519/X25519/SHA-512/HKDF, ChaCha20-Poly1305)
exist; AES-CTR is `javax.crypto`. Reference: pyatv `auth/` or UxPlay `pairing.c`.

**The remaining unknown after pairing works:** once `/pair-verify` succeeds, iOS will re-probe and then
either (a) **`PUT /photo`** → *done, photos work*, or (b) demand **`/fp-setup`** (FairPlay/PlayFair — a
larger step needing the reverse-engineered static-key blob), or (c) go to `SETUP`/mirroring. Which one
is itself only answerable by implementing pairing and reading the next log. Recommended: build phase 1
(pairing), retest, and branch on what iOS asks for next.

### 11.1 Device-test round 3 — pairing WORKS; FairPlay is the next blocker
Phase 1 shipped, Adam retested. The log shows pairing **fully succeeds** and iOS then demands FairPlay:

```
GET  /info                                      → ok
POST /pair-setup   (32B)   → our Ed25519 pub    → ok
POST /pair-verify  step1 (68B) → signed+sealed  → ok
POST /pair-verify  step0 (68B) → client signature VERIFIED  → ok   (our crypto is correct)
POST /fp-setup     (16B)   → 403 (ours)         → iPhone: "Unable to Connect"
```

So it is **branch (b)**: pairing is done and correct; the blocker is now **FairPlay `/fp-setup`**, not a
handler bug. Two ways forward:

- **Option A (cheap experiment first):** FairPlay is requested because our advertised `features`
  (`0x5A7FFFF7,0x1E`) sets the FairPlay/auth bits (bit 2 VideoFairPlay 0x4, bit 12 FPSAPv2.5 0x1000,
  bit 14 Authentication4 0x4000). Try clearing those bits while keeping pk/pi + the AirPlay-2 bits that
  get it *listed*, and see whether iOS then skips `/fp-setup` and goes straight to `PUT /photo`. One-line
  change + an iPhone retest. Low cost; may or may not keep it visible/working.
- **Option B (robust):** implement **FairPlay `/fp-setup`** (PlayFair). It is a *deterministic* exchange,
  not real DRM — two messages: a 16-byte request → fixed 142-byte reply (keyed by `req[14]` mode, 4
  static blobs), then a 164-byte request → 32-byte reply (AES over the request + static keys). Pure
  Kotlin, no NDK; port the static tables + logic from RPiPlay/UxPlay `lib/playfair` (**GPL-3.0** — fine
  for this private, non-distributed gift, per §0). ~200–400 lines incl. the constant blobs. After it,
  a further unknown remains: whether iOS then sends `PUT /photo` (done) or a `SETUP` with an `ekey` to
  FairPlay-decrypt (the mirroring path). Recommend trying Option A first, then B if A fails.

### 11.2 Device-test round 4 — Option A worked for FairPlay, but photo hand-off still fails
Option A shipped (features trimmed to `0x5A7FAFF3,0x1E`). Result on-device:
- The frame **still appears** in the picker (trim didn't cost visibility). ✓
- iOS **no longer requests `/fp-setup`** — the FairPlay trim worked. ✓
- Pairing **fully succeeds**: `pair-setup` → `pair-verify` step1 → step0 **signature VERIFIED** (reused
  across taps; iOS caches the pairing and jumps straight to `pair-verify`). ✓
- **Then iOS gives up.** Connection-level logging (tag `AirPlayRx` `DIAG:`) shows iOS opens 2–4 TCP
  connections per attempt, runs `pair-verify` on one, and **closes every connection having sent zero
  further bytes** — no `GET /info`, no `PUT /photo`, no `/fp-setup`, and **no encrypted frames**. The
  iPhone shows "Unable to Connect".

**Verdict:** iOS reopens sockets but does **not** open an encrypted control channel or send anything
after a successful pair-verify — it aborts client-side. This is **not** one more endpoint to implement;
iOS has decided, post-authentication, that it will not proceed, based on state it already holds (the
cached plaintext `/info` and/or the fact that our raw-MFi pair-verify doesn't seed the HAP-style
encrypted session iOS expects from an AirPlay-2 device). Nothing we can respond to is sent.

## 12. Where the pure-Kotlin photo receiver lands (the ceiling)

**Working, verified on-device, pure Kotlin, no NDK:** mDNS discovery, iOS-picker **visibility**, and the
full **pairing** handshake (`pair-setup` + `pair-verify`, Curve25519/Ed25519/AES-CTR) — iOS
cryptographically accepts the frame. FairPlay is avoidable (feature-bit trim). The receive→display
pipeline itself works (proven by `curl PUT /photo` → full-screen on the frame, §9.3).

**The gap:** after pairing, modern iOS does not fall back to the legacy `PUT /photo`; it expects the
full AirPlay-2 **post-pairing session** (encrypted control channel seeded by the pairing, then an
AirPlay-2 `SETUP`/stream negotiation) exactly as a real Apple TV does it, and aborts when the frame
isn't that. Closing that gap is **not** incremental — it is a substantial reverse-engineering effort on
the hardest, most version-fragile part of AirPlay-2. The reference receivers (UxPlay/RPiPlay) are large
C projects and target **mirroring**, not the Photos-app still-photo path, so they aren't even a drop-in
map for photos. Realistically this is the **ceiling of the lightweight pure-Kotlin approach**.

**Options from here:**
- **Stop at the documented beta (recommended):** the receiver is shipped in v1.081 — it appears in the
  AirPlay picker and completes pairing. It can't finish a photo yet; that's a known beta limitation.
- **Low-confidence cheap experiment:** enrich `/info` with a real `displays`/`audioFormats` block (like
  a real Apple TV) in case iOS aborts on missing capabilities. Low expectation — iOS already paired on
  the minimal `/info` and doesn't re-request it — but it's a one-file change if worth a shot.
- **Full effort:** build out the AirPlay-2 encrypted control channel + session SETUP to match a real
  Apple TV. Large, uncertain, version-fragile; a real project, not a session's work.

## 13. Viability PROVEN on the frame — via PhairPlay (Apache-2.0)

Adam pointed to **PhairPlay** (github.com/mazer666/PhairPlay, Apache-2.0): an Android AirPlay-2
receiver, Kotlin + **native `libplayfair`** (RPiPlay-lineage FairPlay) + ALAC. We built its `firetv`
debug flavor for armeabi-v7a (the frame's ABI) and installed it alongside Cloudy Photos
(`com.phairplay.firetv` — separate package, no collision). Result **on the actual frame hardware**
(Allwinner A133, Android 13):
- Appears in the iOS picker as **"QUAD-CORE A133 b3 (AirPlay)"**; our own receiver cleanly steps aside
  (unregisters mDNS) when PhairPlay is foreground.
- **Photo: WORKS** — a still shared from the iOS Photos app displays full-screen on the frame. ✓
- **Video URL mode and screen MIRRORING also work.** ✓ (Mirroring decodes H.264 via the SoC decoder,
  which logs `fetchGraphicBlock ... status 11` under sustained load but still renders; a single-JPEG
  photo imposes no such load.)

**This resolves §12.** The gap *is* real — modern iOS requires FairPlay (`fp-setup` via native
`libplayfair`) + the full AirPlay-2 RTSP session — but an existing, **license-compatible** Android
implementation clears it on this exact hardware. Our pure-Kotlin receiver already had the easy 80%
(discovery, iOS visibility, HAP pairing); PhairPlay supplies the hard 20% (native FairPlay + session)
that iOS insists on before it will send anything.

### 13.1 Path to bring it into Cloudy Photos
Port PhairPlay's AirPlay receiver subsystem into `com.adam.photoframe`:
- **Native:** add `externalNativeBuild { cmake }` + the `playfair` C sources (`app/src/main/cpp/`) →
  `libplayfair.so` (armeabi-v7a at minimum; add other ABIs only if other hardware is targeted).
  Optionally the `alac` sources if we also want AirPlay audio.
- **Kotlin:** extract its RTSP server, HomeKit pairing, `fp-setup` handler, session SETUP, and the
  photo/video handlers; drop its Android-TV UI/`PhairPlayService` shell. Our existing
  `AirPlayPhotoReceiver`/`AirPlay2Crypto` pairing code may be reusable or may be replaced by theirs.
- **Wire output:** received photo → `SlideshowActivity.showReceivedPhoto()` (already built); video →
  the existing media3 player.
- **Licensing:** preserve the Apache-2.0 `NOTICE`. Caveat: bundled `playfair` is reverse-engineered
  FairPlay — fine for Adam's private, non-distributed gift frame (§0), but carries real
  distribution/licensing risk if Cloudy Photos were ever shipped publicly.

**Scope:** a genuine engineering project (NDK/CMake + protocol extraction + integration + testing),
best run as its own dedicated effort — but it is no longer R&D: the protocol is proven working on this
frame. Decide whether to port photos-only or the full photo+video+mirroring receiver.

## 14. The port — PhairPlay receiver brought into Cloudy Photos

Done on branch `claude/airplay-receiver-port-2a6632`. The full photo+video+mirroring receiver was
ported (not photos-only), because the native FairPlay + AirPlay-2 session is exactly the 20% iOS
insists on (§12/§13).

### 14.1 What landed
- **Native build.** `app/build.gradle.kts` gains `ndkVersion = 28.2.13676358`,
  `externalNativeBuild { cmake }`, and `compileSdk` 34→35 (PhairPlay sources target 35). ABIs stay
  `armeabi-v7a` + `arm64-v8a`. `cpp/` holds PhairPlay's `playfair/` + `fairplay_jni.c` →
  **libplayfair.so** and `alac/` + `alac_jni.cpp` → **libalac.so**; both verified packaged for both
  ABIs. Added dependency `com.googlecode.plist:dd-plist:1.28` (bplist); BouncyCastle was already present.
- **Ported subtree** under `app/src/main/java/com/phairplay/` — `airplay/` + `airplay/handshake/`
  (RTSP server :7000, HomeKit pairing, FairPlay fp-setup→JNI, AirPlay-2 SETUP, photo/video/mirror),
  `util/`, `dlna/GenaCallbackPolicy.kt`, and a trimmed `service/ProtocolState.kt`. Package names kept
  as `com.phairplay.*` so the native JNI symbols stay valid. Only `util/Logger.kt` was rewritten:
  Timber → `android.util.Log` under tag **`AirPlayRx`** (the frame's existing logcat tag). PhairPlay's
  UI / PhairPlayService / DLNA / Miracast / Cast / diagnostics code was **not** ported.
- **Bridge + lifecycle.** `airplay/AirPlayReceiverHost.kt` (new, `com.adam.photoframe.airplay`)
  constructs `com.phairplay.airplay.AirPlayReceiver` with display name **"Cloudy Photos"**, routes a
  received still to `SlideshowActivity.showReceivedPhoto()`, and provides a full-screen `TextureView`
  overlay as the decode Surface for screen-mirroring and AirPlay video-URL playback (kept attached so
  its SurfaceTexture exists before RECORD; brought to front for a video session, sent to back when it
  ends). `SlideshowActivity.startAirPlayReceiver()/stopAirPlayReceiver()` now drive this host instead
  of the old pure-Kotlin `AirPlayPhotoReceiver`, so **the frame advertises exactly once**. The old
  `AirPlayPhotoReceiver`/`AirPlay2Crypto` files are left in the tree (the sender's `AirPlayDiscovery`
  still references `AirPlayPhotoReceiver` statics for self-filtering) but are no longer started.
- **audioEnabled = false** initially (display is the priority; mirror/URL audio is a later flip).

### 14.2 Licensing
PhairPlay is Apache-2.0 — `LICENSE.txt` + `NOTICE.md` preserved under `app/src/main/java/com/phairplay/`.
`cpp/playfair/` is reverse-engineered FairPlay; acceptable only because this is Adam's private,
non-distributed gift frame (§0). **Do not publish/distribute the app.**
