---
type: operations guide
title: Build and Native Toolchain
description: How the Android app and its native UxPlay, OpenSSL, FFmpeg and libplist code are built with Gradle and CMake, including ABI selection, build types (debug, release, sanitize), signing, submodules and installing the APK on classroom panels.
tags: [build, gradle, cmake, ndk, native, submodules, signing, abi, install]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-79b37831c9c81206da1d88ec
    resource: repo://.github/dependabot.yml
  - id: openwiki-source-f0c272c805cc690300fcaea4
    resource: repo://.github/workflows/apk.yml
  - id: openwiki-source-e63bde7e93caef957f70314b
    resource: repo://.github/workflows/psd-ci.yml
  - id: openwiki-source-ea70eb6c045047448e446296
    resource: repo://.gitignore
  - id: openwiki-source-ed77bc20b48d193bace3dde6
    resource: repo://.gitmodules
  - id: openwiki-source-8037e2358a2c4f9b2c722a11
    resource: repo://AGENTS.md
  - id: openwiki-source-3bfcb28142050978edf94754
    resource: repo://app/build.gradle.kts
  - id: openwiki-source-2562ca1e2f74fddacc539e40
    resource: repo://app/src/main/cpp/cmake/BuildFFmpeg.cmake
  - id: openwiki-source-e56a277b86883b90414c033d
    resource: repo://app/src/main/cpp/cmake/PatchOpenSSL.cmake
  - id: openwiki-source-cbe9c00f8c2e9240f90071bb
    resource: repo://app/src/main/cpp/cmake/scrub_mkbuildinf.cmake
  - id: openwiki-source-2292d00bcf70f3ad86b30688
    resource: repo://app/src/main/cpp/CMakeLists.txt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Build and Native Toolchain

The app is a Kotlin/Compose Android application (`app/build.gradle.kts`) that links one JNI shared library, `airplay_native`, built by CMake from the UxPlay C sources plus PSD's bridge code. Gradle drives everything: it applies the UxPlay patches, configures CMake per ABI, and packages the result. Unit tests need none of the native build (see [Unit Tests and CI](../testing/unit-tests-and-ci.md)). The patch workflow itself is covered in [UxPlay Patches and Upstream Sync](./uxplay-patches-and-upstream-sync.md).

## Prerequisites

- JDK 21 (AGP 9.4.1 and Gradle 9; CI uses 21 too). Source and target compatibility are Java 17.
- Android SDK with `compileSdk`/`targetSdk` 37, `minSdk` 23, and NDK `27.0.12077973` (`ndkVersion`). CMake 3.22.1 or newer.
- Submodules checked out: `git submodule update --init --depth 1`.
- `make` on the host: FFmpeg is built through its own `configure`/`make`, not through CMake targets.

## Gradle configuration

| Aspect | Behavior |
| --- | --- |
| Application id | `io.github.jqssun.airplay.psd` (PSD's fork id; the namespace stays upstream's `io.github.jqssun.airplay`). |
| Versioning | `versionCode`/`versionName` are hard-coded in `defaultConfig`. The release workflow reads `versionName` from the file with `sed` to name the tag. |
| Native CMake args | `-DANDROID_STL=c++_shared` and `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON` (16 KB page-size compatible libraries). |
| Dependencies | Oboe comes through a prefab AAR (`buildFeatures.prefab = true`), consumed by CMake `find_package(oboe REQUIRED CONFIG)`. Hilt is processed by KSP. |
| Dependency metadata | `dependenciesInfo` is excluded from APK and bundle. |

### ABIs and `-Pabis`

`allAbis` is read from the Gradle property `abis`, comma-separated, defaulting to upstream's list `arm64-v8a, armeabi-v7a, x86_64`. It feeds `ndk.abiFilters` of the `debug` and `release` build types.

```bash
# panel-only APK (the panels are arm64)
./gradlew assembleDebug -Pabis=arm64-v8a
```

Use `-Pabis=arm64-v8a` for local and panel work: the default builds OpenSSL and FFmpeg three times, which is slow on a first build. `BuildFFmpeg.cmake` also handles `x86` but it is not in the default list; any other ABI aborts with `FATAL_ERROR`.

### Build types

- **debug** — default ABIs, debuggable, no minification.
- **release** — `isMinifyEnabled = true` with `proguard-android-optimize.txt` plus `proguard-rules.pro`; uses the `release` signing config when one exists.
- **sanitize** — copies `debug` (`initWith`, falls back to `debug` for dependencies), **forces `arm64-v8a` only** (clearing any `-Pabis` value) and passes `-DSANITIZE=ON` to CMake. It is for hunting memory and UB bugs in native code on an arm64 device.

### Signing

The `release` signing config is only created when `local.properties` (at the repo root) has a `storeFile` key; it then reads `storePassword`, `keyAlias` and `keyPassword` from the same file. Without it, release builds are produced unsigned and the build still configures. `local.properties` and `*.jks` are git-ignored; **never commit signing keys or `local.properties`** (the repo is public). The upstream `apk.yml` workflow reconstructs `upload.jks` and `local.properties` from the `STORE` and `LOCAL` secrets and deletes them after the build; in this fork it is `workflow_dispatch` only because PSD holds no such secrets. Debug APKs need no signing setup.

## Native build graph

<!-- openwiki: mermaid parse failed and this diagram was converted to a text fence so it does not break rendering. Fix the diagram source and restore the mermaid fence. Parser error: Heuristic: an unescaped angle bracket inside a label breaks rendering; rephrase the label. -->
```text
flowchart TD
    G[Gradle configureCMake*] -->|dependsOn| P[applyUxplayPatches]
    P --> C[CMakeLists.txt]
    C --> O[openssl-cmake -> crypto]
    C --> F[BuildFFmpeg.cmake -> ffmpeg_ep]
    C --> L[libplist static]
    C --> U[llhttp, playfair static]
    C --> A[airplay_native.so]
    O --> A
    F --> A
    L --> A
    U --> A
    OB[Oboe prefab] --> A
```

### Patch step

Every Gradle task whose name starts with `configureCMake` depends on `applyUxplayPatches`. That task, run from `third_party/UxPlay`, collects the files touched by all `src/main/cpp/patches/UxPlay/*.patch` (via `git apply --numstat`), runs `git checkout --` on them to reset to the pinned submodule state, then applies every patch in sorted order with `git apply --unidiff-zero`. It is therefore idempotent, and patch order is the numeric filename prefix. A failing `git` command raises a build error with its output. Consequences: the submodule worktree is dirty after a build (never commit inside it), and a new patch must apply cleanly on top of the earlier ones.

### CMakeLists.txt

- Flags: C17/C++17, and `-ffile-prefix-map` for source, build and NDK dirs so output paths are reproducible.
- **OpenSSL** 3.4.4 is built from source through `third_party/openssl-cmake` (`BUILD_OPENSSL`, `CROSS_ANDROID`), with `-D__ANDROID_API__` derived from `ANDROID_PLATFORM`. `cmake/` is prepended to `CMAKE_MODULE_PATH`, so `PatchOpenSSL.cmake` supplies an `OPENSSL_PATCH_COMMAND` that runs `scrub_mkbuildinf.cmake` on OpenSSL's `util/mkbuildinf.pl`. The scrub strips `-ffile-prefix-map=…` from the compiler flags OpenSSL embeds in its build info, keeping binaries reproducible. The final library links the `crypto` target.
- **Sanitizers**: with `-DSANITIZE=ON`, `-fsanitize=undefined -fno-sanitize=vptr` and `-fno-omit-frame-pointer` are added globally, plus `-fsanitize=hwaddress` only when `ANDROID_ABI` is `arm64-v8a`. OpenSSL is deliberately left uninstrumented.
- **FFmpeg** is included from `BuildFFmpeg.cmake` (below).
- **libplist** is compiled as a static library from an explicit source list of the submodule (version define `2.6.0`), and `PLIST_210` is defined for UxPlay.
- **llhttp** and **playfair** are static libraries from sources embedded in UxPlay's `lib/`.
- `airplay_native` (shared) combines the explicit UxPlay core source list (`raop*`, `httpd`, `dnssd`, `pairing`, `fairplay`, …) with the PSD bridge: `android_dnssd_shim.c` (stands in for the mDNS backend of `dnssd.c`), `android_raop_callbacks.c`, `native_bridge.cpp` (JNI) and `audio_engine.cpp` (Oboe output). It links `llhttp`, `playfair`, `crypto`, `plist`, `oboe::oboe`, `ffmpeg::avcodec`, `mediandk`, `m`, `log`, `android`, and uses `-Wl,--build-id=none` for reproducibility.
- Adding a UxPlay source file upstream does **not** automatically compile it: the lists are explicit, so a UxPlay sync that adds files needs a CMake edit.

### BuildFFmpeg.cmake

FFmpeg is cross-compiled as a minimal static build via `ExternalProject_Add(ffmpeg_ep)` from the `third_party/ffmpeg` submodule (no download step). `configure` is called with the NDK's per-API clang wrappers (`<triple><API>-clang`), `--disable-all`, `--disable-network`, `--disable-autodetect`, `--enable-avcodec` and only the **ALAC and AAC decoders**, `--enable-pic --disable-asm --disable-x86asm`. It installs into `${CMAKE_BINARY_DIR}/ffmpeg` and exposes imported targets `ffmpeg::avutil` and `ffmpeg::avcodec` (the latter links the former); `airplay_native` depends on `ffmpeg_ep`. Under `SANITIZE`, the same sanitizer flags are passed through `--extra-cflags`/`--extra-ldflags`. Supported ABIs are `arm64-v8a`, `armeabi-v7a`, `x86_64` and `x86`. Needing another codec means editing the `--enable-decoder` list.

## Submodules

`.gitmodules` pins four shallow submodules under `app/src/main/cpp/third_party/`:

| Path | Upstream |
| --- | --- |
| `UxPlay` | `FDH2/UxPlay` |
| `libplist` | `libimobiledevice/libplist` |
| `openssl-cmake` | `viaduck/openssl-cmake` |
| `ffmpeg` | `FFmpeg/FFmpeg` |

Dependabot (`gitsubmodule` ecosystem, weekly, with the gradle and github-actions ecosystems) proposes bumps. Never edit files in these directories; PSD changes to UxPlay go through numbered patches in `app/src/main/cpp/patches/UxPlay/` (currently `0001`–`0008`). A missing or uninitialised submodule shows up as CMake configure failures.

## Common commands

```bash
git submodule update --init --depth 1
./gradlew testDebugUnitTest                        # JVM tests only, no native build
./gradlew assembleDebug -Pabis=arm64-v8a           # panel-only debug APK
./gradlew assembleSanitize                         # HWASan+UBSan, arm64 only
./gradlew assembleRelease                          # needs local.properties for a signed APK
```

## Installing on panels

The target panels (Promethean ActivPanel, Android 11, HiSilicon SoC) have no USB device port, so install over network adb:

```bash
adb connect <panel>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Use an arm64 build for them (`-Pabis=arm64-v8a`). A `sanitize` build must also run on an arm64 device that supports HWASan.

## CI relationship

The PR check `psd-ci.yml` runs only `./gradlew testDebugUnitTest --no-daemon` on JDK 21 with `submodules: recursive`. It does not run `assembleDebug`, so a native build break (CMake, patch or submodule change) is not caught by PR CI; build locally with `assembleDebug` after touching `third_party/`, `patches/` or `CMakeLists.txt`. `apk.yml` (manual) builds `assembleRelease bundleRelease` with `SOURCE_DATE_EPOCH` set from the last commit and no Gradle cache, then publishes the APK and AAB.
