# Cloudy Photos

An Apple-Photos-style digital picture frame for Android, built to run 24/7 as the
device's home screen. It shows photos and videos from iCloud **Shared Albums**
(and any local folders) as a full-screen slideshow with Ken Burns pans, crossfades,
a clock, weather, and "Memories" cards.

Built for a cheap Android photo-frame device as a gift, replacing the stock frame app.

## Features

- Full-screen slideshow of iCloud Shared Album photos **and** videos (muted autoplay)
- Full-resolution images cached to disk (up to 1 GB) for smooth, offline-tolerant playback
- Ken Burns, crossfade, dissolve, and slide transitions
- "Liquid glass" chrome (clock, weather, library + album browser, quick controls)
- Light / dark theming for the Settings screen
- Resilient by design: a brief Wi-Fi outage never swaps your photos for stock images,
  a single bad photo or video can never stall or crash the slideshow
- **Automatic update prompts** from this repo's GitHub Releases (see below)

## Privacy

The recipient's iCloud Shared Album links are **never** stored in this repository —
they live only in the device's local settings. Nothing personal is committed here.

## Shipping an update

The frame checks this repo's **latest GitHub Release** once a day. To push an update
to any frame running the app:

1. Bump `versionName` in `app/build.gradle.kts` (e.g. `1.0` → `1.1`).
2. Build a release APK.
3. Publish a GitHub Release whose **tag** is the new version (e.g. `v1.1`) and
   attach the `.apk` as a release asset.

The frame will detect the newer version, download the APK, and prompt the user to
install it. (Silent install isn't possible without device-owner privileges, so the
user taps "Install" once.)

## Building

```
./gradlew :app:assembleDebug
```

Requires the Android SDK (set `sdk.dir` in `local.properties`).
