---
type: concept
title: PSD Fork Customizations
description: Catalog of the PSD401-specific additions to the upstream android-airplay-server (PsdName, PsdLaunch, PsdPairing, PsdBoot, PsdConnectionLog, the native log filter and UxPlay patches), with their invariants and the exact points where they hook into upstream code.
tags: [psd, fork, upstream-merge, customizations, airplay, uxplay, invariants]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-28T08:15:07.903Z
sources:
  - id: openwiki-source-8037e2358a2c4f9b2c722a11
    resource: repo://AGENTS.md
  - id: openwiki-source-3bfcb28142050978edf94754
    resource: repo://app/build.gradle.kts
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-305ad1582a97556feaa531f7
    resource: repo://app/src/main/cpp/native_bridge.cpp
  - id: openwiki-source-f68bd42673ba9d0ec9b5b2fb
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/BootReceiver.kt
  - id: openwiki-source-3fafc4af518522c9a38704fe
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/Prefs.kt
  - id: openwiki-source-07d1a6859ea75a19ecb1e2d5
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdBoot.kt
  - id: openwiki-source-a236b21eab3ea9aed82d3036
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdConnectionLog.kt
  - id: openwiki-source-ebcd97fdaaeed97f7388f65b
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdLaunch.kt
  - id: openwiki-source-b2dd8112f422f395c84fb298
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdName.kt
  - id: openwiki-source-4659dc79e245f633a28dc00d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdPairing.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-7f34b534370bd9ac4dbeb2d4
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/MainScreen.kt
  - id: openwiki-source-fd9d626c5142293edd33cc58
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdBootTest.kt
  - id: openwiki-source-9c8d02d0b855a49efefe3493
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdPairingTest.kt
  - id: openwiki-source-23775c3de52f3ab95a13cb8b
    resource: repo://README.md
generated: { by: "openwiki/0.7.2", at: "2026-12-28T08:15:07.903Z" }
---

# PSD Fork Customizations

This repository is PSD401's fork of [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server). It is a Kotlin Android app over the UxPlay C library through JNI, run on Promethean ActivPanel classroom panels. Everything PSD-specific is meant to be a small, separable layer on top of upstream, so that merging upstream `main` into a branch off the fork's `main` stays cheap. The README's Systems section records this fork in the district's PSD Atlas under the name `psd-airplay-receiver`; see [Systems registration](#systems-registration).

## Upstream sync rules

The sync procedure is set by `AGENTS.md`:

- Sync by merging upstream `jqssun/android-airplay-server` `main` into a branch off the fork's `main`, then open a PR. Never rebase or force-push `main`.
- Keep PSD changes small and in their own `Psd*` files so merges stay clean.
- Never edit or commit inside a submodule under `app/src/main/cpp/third_party/`. UxPlay changes go in numbered patches instead (see the next section).
- Work through PRs to `main`; `psd-ci`, `security-scan` and `claude-review` run on every PR.

## Design rule: separate files, thin hooks

The repo's contributor rules (`AGENTS.md`) say to keep PSD changes small and in their own files where possible. The code follows that shape:

- **Logic lives in new `Psd*` files** in package `io.github.jqssun.airplay`. Each one is a plain `object` or class with no Android service dependencies in its core decision function, so it is unit-testable on the JVM (there is one `Psd*Test` per file under `app/src/test/`).
- **Upstream files get only one-line call sites**, usually tagged with a `// PSD:` or `/* PSD: */` comment. A merge conflict then touches a few lines, not a rewrite.
- **New files start with a 2-line `ABOUTME` comment**; upstream files keep their own headers.
- **UxPlay itself is never edited in place.** It is a submodule under `app/src/main/cpp/third_party/`. Changes to it go in numbered `.patch` files under `app/src/main/cpp/patches/UxPlay/`. The Gradle task `applyUxplayPatches` in `app/build.gradle.kts` reverts every file the patches touch, then applies the patches in sorted order with `git apply --unidiff-zero`, and every `configureCMake*` task depends on it. The patch files are excluded from this wiki by `.openwikiignore`. See [UxPlay Patches and Upstream Sync](../operations/uxplay-patches-and-upstream-sync.md) for that workflow.
- **A failing test comes first** for each feature or fix, and the repo is public, so no secrets, internal IPs, hostnames or panel serials go into code or commits.

## Catalog

| Addition | Responsibility | Upstream hook |
| --- | --- | --- |
| `PsdName` | Chooses the advertised AirPlay name from OS-level values so imaged panels need no taps. | `AirPlayService._startServer` and `MainScreen` |
| `PsdLaunch` | Decides when the receiver screen is brought to the front. | `AirPlayService` connection, PIN, video, audio and mirror callbacks |
| `PsdPairing` | Opt-in switch that drops AirPlay feature bit 27 (legacy pairing). | `AirPlayService._startServer` |
| `PsdBoot` | Guards boot autostart when the native library cannot link. | `BootReceiver.onReceive` |
| `PsdConnectionLog` | Turns filtered UxPlay log lines into one `psd-airplay` summary line per sender connection. | `AirPlayService` callback overrides, plus native filter code in `android_raop_callbacks.c` and `native_bridge.cpp` |

### PsdName: naming

`PsdName.resolve` returns the first usable value of: the name typed in the app, the `persist.psd.room_name` property, the `Settings.Global` value `psd_room_name`, `PSD-<serial>`, `PSD-<wlan0 MAC as 12 hex digits>`, then the upstream default.

Invariants that matter when changing it:

- A typed name equal to the upstream default counts as *not typed*, because upstream stores no "unset" marker.
- Blank values are skipped, and a serial of `unknown` (any case) is skipped.
- The MAC fallback uses the whole address so no two panels share a fallback name. Malformed, all-zero and the Android placeholder `02:00:00:00:00:00` addresses are rejected.
- Every lookup is wrapped so a failure falls through to the next step. The properties are read through a `getprop` subprocess, and SELinux still decides what the app may see.

Hooks: `AirPlayService._startServer` passes the result of `PsdName.resolve(this, prefs[Prefs.SERVER_NAME], Prefs.SERVER_NAME.def)` into `NativeBridge.nativeInit` as the name, and `MainScreen` calls the same function so the UI shows the name actually advertised. Details are in [AirPlay Device Naming](device-naming.md).

### PsdLaunch: bring-to-front rule

`PsdLaunch` is a small state machine with one flag, `launched`. `shouldLaunch(event, enabled)` is `@Synchronized` because callbacks arrive on native threads.

- `CONNECTED` never launches. It fires for every TCP connection to the port, including port probes and a sender's `/info` fetch.
- `PIN`, `MIRROR`, `VIDEO` and `AUDIO` launch when `enabled` is true and nothing has launched yet in this connected period, and set the flag.
- `ALL_DISCONNECTED` clears the flag, so the next period can launch once again.
- `enabled` is the upstream `launch_on_connect` preference (default `true`). When it is off the flag is not set.

Hooks: `AirPlayService._launchFor(event)` calls `shouldLaunch` and, on true, `launchMainActivity()`, which posts a `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_REORDER_TO_FRONT` start of `MainActivity` to the main looper. Call sites are `onConnectionInit` (CONNECTED), `onConnectionDestroy` when the connection count reaches zero (ALL_DISCONNECTED), `onDisplayPin` (PIN), `onVideoPlay` (VIDEO), `onAudioFormat` (AUDIO) and the mirror path (MIRROR).

### PsdPairing: legacy pairing bit

`PsdPairing.advertiseLegacyPairing(prop, requirePin)` is true unless the property `persist.psd401.airplay.legacy_pairing` trims to exactly `0`. Unset, empty or any other value keeps upstream's advertisement. When a PIN is required the bit always stays on, because PIN pairing needs `pair-setup-pin` and `pair-verify`, and UxPlay does the same with `-pin`.

Hook: in `_startServer`, after the mirror and audio features are set, `AirPlayService` calls `NativeBridge.nativeSetFeature(nativeHandle, PsdPairing.LEGACY_PAIRING_BIT, false)` only when the function returns false, and logs `Advertising without legacy pairing`. With the property unset no call is made, so the advertised feature set is unchanged from upstream. The property is read through `PsdName.prop`, the shared `getprop` helper.

The switch is documented in the README as **experimental**:

- Bit 27 is the "supports legacy pairing" feature, mask `0x08000000`. With the bit off, a sender skips `/pair-setup` and `/pair-verify` and connects faster, as Promethean's stock receiver does.
- To try it on a rooted panel, run `adb shell su 0 setprop persist.psd401.airplay.legacy_pairing 0` and restart the receiver. Unset or any other value keeps the upstream feature set.
- "Require PIN" keeps the bit on, because PIN entry needs pairing.
- It is **off by default** until an iPhone and an iPad each pass 10 clean mirror cycles with it on.

See [Legacy Pairing Switch](legacy-pairing-switch.md) for the full behaviour.

### PsdBoot: boot guard

`PsdBoot.nativeLoads()` tries `System.loadLibrary("airplay_native")` and returns false on `UnsatisfiedLinkError`. The loader is a parameter so tests can inject their own.

Hook: `BootReceiver.onReceive` runs it after the `BOOT_AUTO_START` preference check and before `startForegroundService`. On a freshly imaged panel the copy of the app in the system image receives `BOOT_COMPLETED` before the first-boot script installs the `/data` copy, and the image copy's library does not link from `/system`. The guard logs a warning under tag `PsdBoot` and skips the start instead of crashing. See [Boot Autostart](../workflows/boot-autostart.md).

### PsdConnectionLog: diagnostics under a FERPA constraint

`PsdConnectionLog` is a pure class: callers pass a monotonic clock, and each method returns the lines to log under the tag `psd-airplay`. It emits one `conn …` summary when a connection is removed, plus `fail …` lines for errors, timeouts, busy rejections and resets. The central invariant is that **a device name never reaches any log**, because iPad names often contain a student's name. It is enforced in layers across native and Kotlin code:

1. `native_bridge.cpp` sets UxPlay to debug level so each request can be timed, but its `_log_callback` sends only `LOGGER_ERR` and worse to logcat, so debug dumps stay out of logcat.
2. `android_callbacks_forward_log` in `android_raop_callbacks.c` passes to Kotlin only error-level lines, a fixed list of line prefixes, and `raop_ntp receive … timeout` lines. It keeps only the first line, replaces non-printable or non-ASCII bytes with `?`, and caps the line at 255 characters.
3. `_report_client_request` (the SETUP callback) discards the device id and name and forwards only the sanitised model. It does not touch `admit`.
4. `PsdConnectionLog` writes only constant text, a known-error prefix list (any other error becomes `uxplay error`), a heavily cleaned recv-error string, and `model` and `agent` values that match identifier regexes. The peer IP is the only per-sender value written.

Hooks in `AirPlayService`: `onNativeLog` feeds lines in, `onClientModel` stores the model, `onConnectionReset` emits a reset failure, and `onVideoData` calls `onVideoFrame` while `wantsVideoFrame` is set. The `RaopCallbackHandler` interface carries the two extra callbacks. The full format and enforcement rules are in [Connection Logging and FERPA Privacy](connection-logging-and-privacy.md).

## Hook map

```mermaid
flowchart LR
    subgraph PSD files
        N[PsdName]
        L[PsdLaunch]
        P[PsdPairing]
        B[PsdBoot]
        C[PsdConnectionLog]
    end
    BR[BootReceiver] --> B
    AS[AirPlayService] --> N
    AS --> L
    AS --> P
    AS --> C
    MS[MainScreen] --> N
    P --> N
    NB[native log filter] --> C
    UX[UxPlay patches] -.applied before CMake.-> NB
```

Caption: PSD logic sits in leaf files. Upstream classes call into them from a few lines each. `PsdPairing` borrows `PsdName.prop` for property reads.

## Where PSD code leaks outside `Psd*` files

Some additions cannot live in a new file, so they are the spots most likely to conflict during an upstream merge:

- **`AirPlayService.kt`** has the densest set of hooks: the `_connLog` field and `_connLogEmit`, the `PsdName` call, the `PsdPairing` block, `_psdLaunch` with `_launchFor`, and the `_launchFor` calls in connection, PIN, video, audio and mirror callbacks.
- **`BootReceiver.kt`** has the `PsdBoot` check.
- **`MainScreen.kt`** shows the resolved name.
- **`native_bridge.cpp`** has the `LOGCAT_LEVEL` definition and the forward call in `_log_callback`. **`android_raop_callbacks.c` and `.h`** have the prefix list, `android_callbacks_forward_log`, and the model-only `_report_client_request`. These are comment-tagged `PSD:`.
- **`RaopCallbackHandler.kt`** declares `onNativeLog` and `onClientModel`.
- **`app/build.gradle.kts`** has the `applyUxplayPatches` task and its `configureCMake*` dependency.
- **CI and docs**: `.github/workflows/apk.yml` runs only by hand because PSD holds no signing secrets, and `psd-ci`, `security-scan` and `claude-review` run on every PR with their `uses:` pinned to full commit SHAs.

## Safe change checklist

- Add new behaviour as a new `Psd*` file with an `ABOUTME` header and a JVM test, then wire it with a one-line call.
- Never edit inside `app/src/main/cpp/third_party/`. Add or renumber a patch under `app/src/main/cpp/patches/UxPlay/` instead.
- Treat any new forwarded log prefix, known-error message or logged field as a privacy decision. Add a test that injects a recognisable name and asserts it never appears in output.
- Keep the license as GPL-3.0 and do not add MIT headers.
- Run `./gradlew testDebugUnitTest` (no native build or submodules needed). A full `assembleDebug` needs `git submodule update --init --depth 1` and builds UxPlay, OpenSSL and FFmpeg for every ABI.

## Tests

Each addition has a JVM test class under `app/src/test/kotlin/io/github/jqssun/airplay/`: `PsdNameTest` (resolution order, blanks, MAC validation, `wlan0` file read), `PsdLaunchTest` (once per connected period), `PsdPairingTest` (only `0` drops the bit, PIN keeps it, mask value `0x08000000`), `PsdBootTest` (load success and `UnsatisfiedLinkError`), and `PsdConnectionLogTest` (summary and fail lines, plus the no-device-name checks).

## Systems registration

The README's Systems section says the district's PSD Atlas, its system map, holds the record for what this repo runs. The entry is `psd-airplay-receiver`, for this app. The README links to that record rather than repeating it here, so the page does not reproduce the internal reference.
