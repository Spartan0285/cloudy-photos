# Attribution — ported AirPlay-2 receiver

Everything under `com.phairplay.*` in Cloudy Photos (this `app/src/main/java/com/phairplay/` tree)
and the native sources in `app/src/main/cpp/` are **ported from PhairPlay**:

- Project: **PhairPlay** — https://github.com/mazer666/PhairPlay
- License: **Apache License 2.0** (full text in `LICENSE.txt` beside this file)

## What was ported

The AirPlay-2 **receiver** subsystem only:

- `airplay/` + `airplay/handshake/` — RTSP server (port 7000), HomeKit pair-setup/pair-verify,
  FairPlay `fp-setup`, AirPlay-2 session SETUP, and the photo / video-URL / screen-mirror handlers.
- `util/` + `dlna/GenaCallbackPolicy.kt` — small support utilities the receiver depends on.
- `service/ProtocolState.kt` — a trimmed copy of PhairPlay's protocol-state enum (the rest of
  PhairPlay's TV service shell, UI, DLNA, Miracast and Cast code was **not** ported).
- `cpp/playfair/` + `cpp/fairplay_jni.c` → `libplayfair.so`, `cpp/alac/` + `cpp/alac_jni.cpp` →
  `libalac.so`.

PhairPlay's `Logger` was re-pointed from Timber onto `android.util.Log` (tag `AirPlayRx`);
otherwise the ported Kotlin is unmodified and keeps its original `com.phairplay` package names so
the JNI symbol names in the native bridges stay valid.

## Licensing caveat — `playfair` (reverse-engineered FairPlay)

`cpp/playfair/` is a reverse-engineered implementation of Apple's FairPlay key exchange
(RPiPlay / UxPlay lineage). PhairPlay ships it under Apache-2.0, but the underlying work is
reverse-engineered protocol/DRM code. It is used here only because modern iOS/macOS will not send
any media to a receiver until `fp-setup` completes.

**Cloudy Photos is Adam's private, single-device, non-distributed gift frame.** This caveat is the
reason it must stay that way: do **not** publish or distribute the app. See
`docs/airplay-research.md` §0 and §13.
