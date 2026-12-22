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
| **Receiver** — iPhone → frame (AirPlay photos/video) | **Hard but feasible** on this rooted frame, via a native C/C++ port (UxPlay/RPiPlay lineage). Mirroring is the hardest piece and the least certain. | Protocol is proprietary & encrypted; needs FairPlay handshake + bundled reverse-engineered keys + an H.264 decode path. Real work = NDK + GStreamer-equivalent, not a weekend. |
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

### Still the documented next step: the receiver
The **receiver** (iPhone → frame) remains the larger, later task: `airplay/AirPlayReceiver.kt` is
still the untouched `StubAirPlayReceiver`. It needs the NDK port of the UxPlay/RPiPlay C core with a
`MediaCodec` sink plus the FairPlay/AirPlay‑2 handshake (§2/§5) — a build‑system change, not a
Gradle artifact. Scheduled last, as before.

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
