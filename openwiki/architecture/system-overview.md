---
type: architecture overview
title: System Overview
description: Top-level map of the PSD AirPlay receiver. It covers the Kotlin Android layer, the JNI bridge, the native UxPlay/RAOP library, the video and audio renderers, the foreground AirPlayService, and how this fork relates to upstream jqssun/android-airplay-server.
tags: [overview, architecture, airplay, uxplay, jni, foreground-service, android, psd-fork]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-8037e2358a2c4f9b2c722a11
    resource: repo://AGENTS.md
  - id: openwiki-source-3bfcb28142050978edf94754
    resource: repo://app/build.gradle.kts
  - id: openwiki-source-186e96b8d6739f3745947903
    resource: repo://app/src/main/AndroidManifest.xml
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-2562ca1e2f74fddacc539e40
    resource: repo://app/src/main/cpp/cmake/BuildFFmpeg.cmake
  - id: openwiki-source-2292d00bcf70f3ad86b30688
    resource: repo://app/src/main/cpp/CMakeLists.txt
  - id: openwiki-source-8b30ba60bbf25c283bd6279c
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/AirPlayApp.kt
  - id: openwiki-source-f68bd42673ba9d0ec9b5b2fb
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/BootReceiver.kt
  - id: openwiki-source-5d530a3f0a96eb5ea713b620
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/MainActivity.kt
  - id: openwiki-source-07d1a6859ea75a19ecb1e2d5
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdBoot.kt
  - id: openwiki-source-ebcd97fdaaeed97f7388f65b
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdLaunch.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-fd9d626c5142293edd33cc58
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdBootTest.kt
  - id: openwiki-source-3e13d3a628e5857854d97826
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdLaunchTest.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# System Overview

This repository is PSD401's fork of [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server). It is an Android app that makes a device act as an AirPlay and RAOP receiver. A Kotlin app layer sits on top of the C library UxPlay, reached through JNI. PSD runs it on Promethean ActivPanel classroom panels so a teacher can mirror an iPad or Mac to the panel.

**Panel target.** Android 11 (API 30) on a HiSilicon Hi3751v811 SoC with a 4K display. Input is **touch only**: fingers, with no pen and no remote. The app still carries upstream's Android TV support, with a `LEANBACK_LAUNCHER` category and `leanback`, `touchscreen` and `faketouch` all declared `required="false"`. The panel is the deployment target, not a build constraint. The build has `minSdk = 23`.

## Layers at a glance

```mermaid
flowchart TD
    Sender["Apple sender: iPhone, iPad or Mac"]
    subgraph Android["Kotlin Android app: io.github.jqssun.airplay"]
        Boot["BootReceiver and SettingsReceiver"]
        Act["MainActivity and Compose UI"]
        VM["MainViewModel"]
        Svc["AirPlayService: foreground LifecycleService"]
        Disc["NsdServiceManager or UsbMdnsAdvertiser"]
        VR["VideoRenderer: MediaCodec to VideoPipeline and EglCore"]
        AVP["AirPlayVideoPlayer: Media3 ExoPlayer"]
        AR["AudioRenderer: thin control wrapper"]
        NB["NativeBridge: external funs"]
        CBH["RaopCallbackHandler"]
    end
    subgraph Native["libairplay_native.so"]
        JNI["native_bridge.cpp and android_raop_callbacks.c"]
        Shim["android_dnssd_shim.c"]
        Ux["UxPlay: RAOP, FairPlay, pairing, mirror RTP, httpd, HLS"]
        Eng["audio_engine: decoders, Oboe output"]
    end
    Sender -- "mDNS discovery" --> Disc
    Sender -- "RAOP, HTTP, HLS over TCP and UDP" --> Ux
    Boot --> Svc
    Act --> VM
    VM -- "LocalBinder" --> Svc
    Svc --> NB
    NB --> JNI
    JNI --> Ux
    Ux --> Shim
    Ux --> Eng
    JNI -- "callbacks on native threads" --> CBH
    CBH --> Svc
    Svc --> VR
    Svc --> AVP
    Svc --> AR
    AR --> Eng
    Svc --> Disc
```

Caption: Components of the receiver and the direction of calls. Service control flows down through JNI. Protocol events flow back up as callbacks on native threads. Discovery is done in Kotlin, not in native code.

## Responsibilities

| Layer | Where | Responsibility |
|---|---|---|
| App shell | `AirPlayApp` (`@HiltAndroidApp`), `MainActivity` (`@AndroidEntryPoint`), Compose screens, `MainViewModel` | Dependency injection root, permissions, UI, settings screens. `MainActivity` binds to the service with `BIND_AUTO_CREATE` and polls `viewModel.updateFromService()` every 200 ms while started. |
| Service | `service/AirPlayService.kt` | The center of the app. Owns the native handle, mDNS advertisement, the renderers and every `StateFlow` the UI observes. Implements `RaopCallbackHandler` and `LogListener`. |
| JNI bridge | `bridge/NativeBridge.kt`, `cpp/native_bridge.cpp`, `cpp/android_raop_callbacks.c` | `NativeBridge` is the only Kotlin object with `external fun`s. The C side forwards RAOP hooks back to Kotlin. |
| Native protocol stack | `cpp/third_party/UxPlay/lib` | RAOP/AirPlay protocol, FairPlay (`playfair`, `fairplay_v2`), pairing and SRP, the mirror RTP path, the embedded HTTP server (`httpd`, `llhttp`) and HLS support (`airplay_video.c`). |
| Native audio | `cpp/audio_engine.*` | Decodes and plays audio packets (ALAC via FFmpeg, MediaCodec decoder path via NDK `AMediaCodec`) to Oboe. |
| Renderers | `renderer/` | Mirroring video, AirPlay Video (HLS) playback and the Kotlin control side of audio. |
| Discovery | `discovery/` | Registers the `_raop._tcp` and `_airplay._tcp` services. |

Detail lives on the related pages: [AirPlayService Lifecycle and State](airplay-service-lifecycle.md), [JNI Bridge and RAOP Callbacks](native-bridge-and-callbacks.md), [Video and Audio Rendering](rendering-pipelines.md), [Native Audio Engine](native-audio-engine.md) and [PSD Fork Customizations](../concepts/psd-fork-customizations.md).

## Kotlin Android layer

`AirPlayApp` is an empty `Application` subclass that exists to host Hilt. Everything else starts from the manifest, which declares four entrypoints:

- **`MainActivity`** is exported, handles both `LAUNCHER` and `LEANBACK_LAUNCHER`, supports picture-in-picture and uses `launchMode="singleTop"`.
- **`AirPlayService`** is not exported and has `foregroundServiceType="connectedDevice|mediaPlayback"`.
- **`BootReceiver`** handles `BOOT_COMPLETED` and `QUICKBOOT_POWERON`.
- **`SettingsReceiver`** accepts `SET_SETTING` and `LIST_SETTINGS` broadcasts. It is exported but guarded by `android.permission.DUMP`, so only adb or privileged callers can change settings. This is the route for configuring a panel that has no usable UI.

The manifest requests network and multicast permissions, `WAKE_LOCK`, `POST_NOTIFICATIONS` and `SYSTEM_ALERT_WINDOW`. It also requests `READ_PRIVILEGED_PHONE_STATE`, which is a PSD addition for the serial-based default name. The app sets `usesCleartextTraffic="true"`, because AirPlay Video URLs point at the receiver's own plain-HTTP native server.

## Native stack and build

`app/src/main/cpp/CMakeLists.txt` builds a single shared library, `airplay_native`. It links these pieces:

- the UxPlay C sources, compiled in directly,
- `llhttp` and `playfair` as static libraries,
- `libplist` built from a submodule,
- OpenSSL 3.4.4, built from source through `openssl-cmake`,
- Oboe from a prefab AAR,
- a minimal static FFmpeg (`avcodec`, with the ALAC and AAC decoders),
- NDK `mediandk`, `log` and `android`.

The bridge sources are `android_dnssd_shim.c`, `android_raop_callbacks.c`, `native_bridge.cpp` and `audio_engine.cpp`. An opt-in `-DSANITIZE=ON` build adds UBSan, plus HWASan on arm64. It backs the Gradle `sanitize` build type, which is arm64-only.

UxPlay's own `dnssd.c` is compiled, but its backend is replaced by `android_dnssd_shim.c`. That shim only builds TXT-record tables and service names. Kotlin registers them, through `NsdManager` or through `UsbMdnsAdvertiser` when the `USB_ONLY` preference is set. See [JNI Bridge and RAOP Callbacks](native-bridge-and-callbacks.md).

Build facts that affect changes:

- The submodules under `cpp/third_party/` must be initialized before a full build.
- The ABI list defaults to `arm64-v8a`, `armeabi-v7a` and `x86_64`. `-Pabis=...` overrides it, so `-Pabis=arm64-v8a` builds a panel-only APK. Check `allAbis` in `app/build.gradle.kts` before changing what ships.
- The application id is `io.github.jqssun.airplay.psd`. Kotlin packages and the JNI symbol names remain `io.github.jqssun.airplay`.

## Control flow: from sender to screen

1. **Start.** The UI (through `MainViewModel`) or `BootReceiver` asks `AirPlayService` to start the server. `_startServer` checks the local-network permission, resolves the advertised name, takes a partial wake lock and a multicast lock, and calls `nativeInit`. It then pushes configuration (codecs, H.265, HLS, feature bits, display size and plist values) and calls `nativeStart`. Finally it registers the TXT records and service names it read back from native code. On any failure `_failStart` releases everything and moves to `ERROR`. See [AirPlayService Lifecycle and State](airplay-service-lifecycle.md).
2. **Discovery.** A sender finds the `_airplay._tcp` service, and `_raop._tcp` when audio is advertised. It connects to the port that `nativeStart` bound.
3. **Protocol.** Native RAOP threads handle pairing, FairPlay and the stream setup. They invoke the `RaopCallbackHandler` methods on `AirPlayService`. Every one of these callbacks arrives on a native thread, so the service posts main-thread work itself.
4. **Rendering.** Three paths hang off those callbacks:
   - **Mirroring.** `onVideoData` feeds `VideoRenderer`, which decodes with `MediaCodec` into a persistent `VideoPipeline` surface. The UI's `SurfaceView` is only a display target.
   - **AirPlay Video.** `onVideoPlay` hands an HLS URL, served by the native httpd, to `AirPlayVideoPlayer` (Media3 `ExoPlayer`). The player reports position back through `nativeUpdatePlaybackInfo` so the sender's `/playback-info` polls get real answers.
   - **Audio.** Encoded packets go from the RAOP callback straight into `audio_engine_decode` on the native side. Kotlin's `AudioRenderer` only sets formats, gain and configuration.
5. **Stop.** `_shutdown` detaches the audio engine, calls `nativeStop` then `nativeDestroy`, and releases the advertiser, wake lock and renderers. It then resets every session `StateFlow`. A stop or restart also runs on preference changes flagged `restart`, debounced by 500 ms.

See [Video and Audio Rendering](rendering-pipelines.md) for the three renderers.

## Foreground service and process model

`AirPlayService` is a `LifecycleService`. The app keeps it alive in two ways:

- `MainActivity` binds to it in-process through `LocalBinder`.
- A foreground start promotes it. The service calls `ServiceCompat.startForeground` with `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE` and an ongoing media-style notification that shows the PIN, or the track and transport buttons during audio sessions. The manifest also permits `mediaPlayback`.

`onStartCommand` handles `ACTION_START_SERVER`, which `BootReceiver` sends through `startForegroundService`. It promotes the service first, because Android requires that quickly, then starts the server. It returns `START_NOT_STICKY`, so a killed service does not restart on its own. If the start does not reach `RUNNING`, the service calls `stopSelf`. `MainActivity.onStop` stops an idle server only when `RUN_IN_BACKGROUND` is off and no sender is connected. It never stops mid-session.

Because the native handle is a raw pointer held by the service, the service is the single place that creates and destroys it. `nativeHandle` is zeroed after destroy, and `AudioRenderer.detachEngine()` runs before destroy, so nothing uses a freed engine.

## Relationship to upstream

The fork is documented in `AGENTS.md` and the README's "PSD401 fork" section.

- **Remotes and sync.** Upstream is `jqssun/android-airplay-server` and the fork is `psd401/psd-airplay-receiver`, both on `main`. Syncing means merging upstream `main` into a branch and opening a PR, never rebasing or force-pushing `main`.
- **Small, separate PSD changes.** PSD code is kept in its own files so upstream merges stay clean. It appears as `Psd*` Kotlin files, among them:
  - `PsdName`: the `PSD-<serial>` default name.
  - `PsdLaunch`: when to bring the screen to the front.
  - `PsdConnectionLog`: the one-line `psd-airplay` logcat summary per connection.
  - `PsdPairing`: the optional legacy-pairing feature-bit opt-out.
  - `PsdBoot`: a guard so a boot start is skipped when `libairplay_native` cannot link.
  
  `AirPlayService` has a few `PSD:` hook sites that call them. See [PSD Fork Customizations](../concepts/psd-fork-customizations.md).
- **UxPlay patches, never edits.** UxPlay is a submodule. Changes go in numbered patch files under `cpp/patches/UxPlay/`. The Gradle task `applyUxplayPatches` reverts the touched files and applies the patches in order. Every `configureCMake*` task depends on it, so the patches are applied before native configuration.
- **License and CI.** The license stays GPL-3.0. Upstream's signing and release workflow runs only by manual dispatch. PSD's unit-test CI is `./gradlew testDebugUnitTest`, which needs neither the native build nor the submodules.

## Invariants and failure modes

- **Native callbacks never run on the main thread.** Do not touch UI-bound state from them without posting. A slow `onVideoData` stalls the RAOP receive thread.
- **Advertised features are fixed at `nativeStart`.** Codec, H.265, HLS and feature-bit changes only reach the TXT records after a restart, which is why such preferences are flagged `restart`.
- **Failed start is recoverable.** The state becomes `ERROR`, resources are released, and a later `_startServer` can retry. A missing local-network permission is the common cause.
- **The native library may be unlinkable at boot.** On the panel image, the boot copy can receive `BOOT_COMPLETED` before the `/data` copy exists. `PsdBoot.nativeLoads()` turns that into a skipped start instead of an `UnsatisfiedLinkError` crash.
- **Auto-launch is a policy, not a side effect of connecting.** `PsdLaunch` ignores a bare TCP connection. It brings the activity forward once per connected period, on a PIN or on the first mirror, video or audio stream, and only if `launch_on_connect` is on.

## Tests

Unit tests under `app/src/test` cover the PSD additions: `PsdBootTest`, `PsdConnectionLogTest`, `PsdLaunchTest`, `PsdNameTest` and `PsdPairingTest`. They run on the JVM through `./gradlew testDebugUnitTest`, with no native build. The native stack, renderers and service have no unit coverage in this tree. They are exercised on a device or panel, over network adb.
