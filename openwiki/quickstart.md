---
type: quickstart
title: Quickstart
description: Entry point for the PSD401 AirPlay receiver, a Kotlin Android app over UxPlay through JNI that runs on classroom panels. It covers how to build and test, the repo rules, and a task-to-page routing map.
tags: [quickstart, airplay, psd401, android, uxplay, routing]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-e63bde7e93caef957f70314b
    resource: repo://.github/workflows/psd-ci.yml
  - id: openwiki-source-8037e2358a2c4f9b2c722a11
    resource: repo://AGENTS.md
  - id: openwiki-source-3bfcb28142050978edf94754
    resource: repo://app/build.gradle.kts
  - id: openwiki-source-23775c3de52f3ab95a13cb8b
    resource: repo://README.md
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Quickstart

## What this is

`psd-airplay-receiver` is PSD401's fork of [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server). It is a Kotlin Android app (Jetpack Compose UI, Hilt, Media3) over the C [UxPlay](https://github.com/FDH2/UxPlay) AirPlay/RAOP library, reached through a JNI bridge. PSD runs it on Promethean ActivPanel AP7-B75 classroom panels, so teachers can mirror an iPad or Mac to the panel without extra hardware. The panels run Android 11 (API 30) on a HiSilicon Hi3751v811 SoC with a 4K touch display. Input is fingers only, with no pen and no remote. See [AGENTS.md](../AGENTS.md) and [README.md](../README.md).

Both remotes use `main`. The upstream is `jqssun/android-airplay-server` and the fork is `psd401/psd-airplay-receiver`. PSD code is kept small and in separate `Psd*` files, so upstream merges stay clean. The fork-specific features are catalogued in [PSD Fork Customizations](concepts/psd-fork-customizations.md).

The big picture is in [System Overview](architecture/system-overview.md). The short version: a sender (iOS or macOS) discovers the receiver over mDNS and talks RAOP/HLS to UxPlay. Native callbacks cross JNI into `RaopCallbackHandler`. A foreground `AirPlayService` owns the native handle and drives the video, audio and HLS renderers. The Compose UI observes the service's state through `MainViewModel`.

## Build and test

The toolchain is JDK 21 plus an Android SDK with the NDK named by `ndkVersion` in `app/build.gradle.kts` (currently `27.0.12077973`). The app's `applicationId` is `io.github.jqssun.airplay.psd`, `minSdk` is 23, and `compileSdk` and `targetSdk` are 37.

| Goal | Command | Notes |
| --- | --- | --- |
| Run JVM unit tests | `./gradlew testDebugUnitTest` | Compiles Kotlin only. No native build and no submodules are needed. This is what the `psd-ci` workflow runs. |
| Build the full debug APK | `git submodule update --init --depth 1`, then `./gradlew assembleDebug` | Builds UxPlay, OpenSSL, FFmpeg and libplist through CMake for every ABI. The first build is slow. |
| Build a panel-only APK | `./gradlew assembleDebug -Pabis=arm64-v8a` | The `abis` Gradle property overrides the default ABI list (`arm64-v8a`, `armeabi-v7a`, `x86_64`). |
| Install on a panel | `adb connect <panel>:5555`, then `adb install -r app/build/outputs/apk/debug/app-debug.apk` | A panel has no USB device port, so use network adb. |

A `sanitize` build type is also available: arm64 only, with HWASan and UBSan in the native code (`-DSANITIZE=ON`). Release signing is read from `local.properties` when `storeFile` is present. Details are in [Build and Native Toolchain](operations/build-and-native-toolchain.md).

Before CMake configures, the `applyUxplayPatches` Gradle task applies the numbered patches in `app/src/main/cpp/patches/UxPlay/` to the UxPlay submodule. Every `configureCMake*` task depends on it. See [UxPlay Patches and Upstream Sync](operations/uxplay-patches-and-upstream-sync.md).

## Repo rules

These come from `AGENTS.md`:

- **ABOUTME headers.** Every new code file starts with a 2-line `ABOUTME` comment. The `Psd*` Kotlin files and the workflow files follow this. Leave upstream files' headers as they are.
- **Failing test first.** Write a failing test before each feature or fix. The existing JVM tests cover the `Psd*` classes (see [Unit Tests and CI](testing/unit-tests-and-ci.md)).
- **Public repo.** Commit no secrets, signing keys, internal IPs, hostnames, panel serials or personal emails. `local.properties` and `*.jks` stay out of git. Device names must never be logged (see [Connection Logging and FERPA Privacy](concepts/connection-logging-and-privacy.md)).
- **License.** The license stays GPL-3.0, upstream's `LICENSE`. Don't relicense or add MIT headers.
- **Submodules.** Never edit or commit inside a submodule under `app/src/main/cpp/third_party/`. Change UxPlay through numbered patch files.
- **PR flow.** Work through PRs to `main`. Sync upstream by merging upstream `main` into a branch and opening a PR. Never rebase or force-push `main`. `psd-ci`, `security-scan` and `claude-review` run on every PR.
- **Pinned actions.** Every workflow `uses:` is pinned to a full commit SHA with a version comment. Upstream's `apk.yml` runs only by hand (`workflow_dispatch`) here, because it needs signing secrets PSD doesn't hold.

## Where to go for a task

| I want to… | Start here | Then |
| --- | --- | --- |
| Understand the whole app | [System Overview](architecture/system-overview.md) | [AirPlayService Lifecycle and State](architecture/airplay-service-lifecycle.md) |
| Change UI, a screen, gestures or TV focus | [UI Layer](architecture/ui-layer.md) | [AirPlayService Lifecycle and State](architecture/airplay-service-lifecycle.md) for the state the UI observes |
| Change video decoding or the mirroring surface | [Video and Audio Rendering](architecture/rendering-pipelines.md) | [HLS Video Playback and Download](workflows/hls-video-playback.md) for `/play` video |
| Change audio behaviour or latency | [Native Audio Engine](architecture/native-audio-engine.md) | [Video and Audio Rendering](architecture/rendering-pipelines.md) for the Kotlin side |
| Change native code or the UxPlay glue | [JNI Bridge and RAOP Callbacks](architecture/native-bridge-and-callbacks.md) | [UxPlay Patches and Upstream Sync](operations/uxplay-patches-and-upstream-sync.md) |
| Patch UxPlay or merge upstream | [UxPlay Patches and Upstream Sync](operations/uxplay-patches-and-upstream-sync.md) | [PSD Fork Customizations](concepts/psd-fork-customizations.md) |
| Add or change a setting | [Settings and Prefs](concepts/settings-and-prefs.md) | [UI Layer](architecture/ui-layer.md) for the settings screen |
| Change the advertised device name | [AirPlay Device Naming](concepts/device-naming.md) | [mDNS Discovery](integrations/discovery-mdns.md) |
| Change mDNS or USB tethering discovery | [mDNS Discovery](integrations/discovery-mdns.md) | [AirPlayService Lifecycle and State](architecture/airplay-service-lifecycle.md) |
| Change pairing, PIN or the feature-bit switch | [Legacy Pairing Feature Bit 27](concepts/legacy-pairing-switch.md) | [Sender Connection and Session Flow](workflows/sender-connection-and-session.md) |
| Understand what happens when a sender connects | [Sender Connection and Session Flow](workflows/sender-connection-and-session.md) | [JNI Bridge and RAOP Callbacks](architecture/native-bridge-and-callbacks.md) |
| Change boot-time start | [Boot Autostart](workflows/boot-autostart.md) | [PSD Fork Customizations](concepts/psd-fork-customizations.md) |
| Work on music metadata, cover art or remote control | [Music Metadata and DACP Remote Control](workflows/music-metadata-and-remote-control.md) | |
| Deploy to a panel or debug a connection | [Debugging and Configuring on Panels](operations/debugging-on-panels.md) | [Connection Logging and FERPA Privacy](concepts/connection-logging-and-privacy.md) |
| Build, change ABIs or the CMake setup | [Build and Native Toolchain](operations/build-and-native-toolchain.md) | |
| Add a test or understand CI | [Unit Tests and CI](testing/unit-tests-and-ci.md) | |

## Two quick operational facts

- **Debug a connection.** Each sender connection writes one summary line to logcat under the tag `psd-airplay`: client IP, model, the milliseconds each step took, and why it ended. Each failure gets its own line. Read them with `adb logcat -s psd-airplay`. See [Debugging and Configuring on Panels](operations/debugging-on-panels.md).
- **Configure over ADB.** `SettingsReceiver` is protected by `android.permission.DUMP`. Send `SET_SETTING` with `--es key` and `--es value`, or `LIST_SETTINGS` to dump the current values as JSON. Upstream's README example names the package `io.github.jqssun.airplay`, but this fork's `applicationId` ends in `.psd`. Check the installed package before copying the command. See [Settings and Prefs](concepts/settings-and-prefs.md).

## Source layout

Kotlin sources are under `app/src/main/kotlin/io/github/jqssun/airplay/`, in these packages:

- `bridge`: `NativeBridge`, `RaopCallbackHandler`
- `service`: `AirPlayService`
- `renderer`: video, audio and HLS player code
- `discovery`: NSD and USB mDNS
- `audio`: DMAP and DACP
- `ui`: Compose screens
- `viewmodel`: `MainViewModel`
- `download`: `VideoDownloader`

The top-level `Psd*.kt` files are the fork's additions. Native code is in `app/src/main/cpp` (`native_bridge.cpp`, `android_raop_callbacks.c`, `audio_engine.cpp`, `android_dnssd_shim.c`, `CMakeLists.txt`). Third-party sources sit in `app/src/main/cpp/third_party/` as shallow submodules: UxPlay, libplist, openssl-cmake and FFmpeg. JVM unit tests are in `app/src/test/kotlin/`.
