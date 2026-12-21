---
type: operations guide
title: Debugging and Configuring on Panels
description: How to install the PSD build on a Promethean panel over network adb, read the psd-airplay logcat tag, change settings with SettingsReceiver broadcasts, set the PSD system properties, and what the panel hardware rules out.
tags: [adb, logcat, psd-airplay, panels, settingsreceiver, system-properties, operations, troubleshooting]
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
  - id: openwiki-source-305ad1582a97556feaa531f7
    resource: repo://app/src/main/cpp/native_bridge.cpp
  - id: openwiki-source-a236b21eab3ea9aed82d3036
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdConnectionLog.kt
  - id: openwiki-source-b2dd8112f422f395c84fb298
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdName.kt
  - id: openwiki-source-4659dc79e245f633a28dc00d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdPairing.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-f11e9fa8371b9e28ddceaeee
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/SettingsReceiver.kt
  - id: openwiki-source-23775c3de52f3ab95a13cb8b
    resource: repo://README.md
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Debugging and Configuring on Panels

PSD runs this fork on Promethean ActivPanel AP7-B75 classroom panels. These run Android 11 (API 30) on a HiSilicon Hi3751v811 SoC with a 4K touch display. The panels take finger input only, with no pen or remote. A panel has no USB device port, so every workflow here goes over the network or through the app's own interfaces. This page covers how to get a build onto a panel, how to see what it is doing, and how to change its behavior without touching the screen.

Keep one rule in mind throughout: the repository is public, so notes, commits and issue text must not contain real panel IPs, hostnames, serial numbers or sender device names. Examples below use placeholders such as `<panel>`.

## Installing over network adb

The panel cannot be reached by a USB cable, so connect with adb over TCP and install the debug APK:

```bash
adb connect <panel>:5555
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

The APK comes from `./gradlew assembleDebug`, which also builds the native UxPlay, OpenSSL and FFmpeg code and is slow on a first build. See [Build and Native Toolchain](build-and-native-toolchain.md) for the full build, including submodules and the ABI list. `./gradlew testDebugUnitTest` runs only the JVM unit tests and needs neither the native build nor submodules.

Since a panel only needs `arm64-v8a`, the `abis` Gradle property (`-Pabis=arm64-v8a`) builds a panel-only APK. Without it, the debug and release builds ship `arm64-v8a`, `armeabi-v7a` and `x86_64`. The `sanitize` build type is arm64-only and adds HWASan and UBSan to the native code.

## Reading logs: the `psd-airplay` tag

Every sender connection produces exactly one summary line, written when the connection ends, plus one `fail` line per failure as it happens. Both go to logcat under the tag `psd-airplay` at info level:

```bash
adb logcat -s psd-airplay
```

`AirPlayService` owns a `PsdConnectionLog` and writes each line it returns with `Log.i`. The log exists to tell network slowness from receiver faults. A summary line carries the client IP, the sender's model and agent, whether pairing happened, the time of each connection step, and why the connection ended:

```
conn client=192.0.2.10 model=iPad8,1 agent=AirPlay/695.5.1 pairing=yes first_req_ms=15 info_ms=0 pair_setup_ms=120 pair_verify_ms=480 fp_setup_ms=900 setup_ms=1500 record_ms=1600 video_ms=2300 reqs=12 max_gap_ms=52685 ntp_timeouts=0 errors=0 connected_s=60.1 end=teardown
```

How to read it when triaging:

| Field | What it suggests |
| --- | --- |
| `first_req_ms` | Time from socket accept to the first request. A large value points at the network or the sender, not at the receiver's handlers. |
| `*_ms` steps (`info`, `pair_setup`, `pair_verify`, `fp_setup`, `setup`, `record`) and `video_ms` | Measured from the first request, so a slow step can be separated from slow connection setup. `-` means the step never happened. |
| `pairing=no` and missing pair steps | The sender skipped pairing, as expected when [legacy pairing is switched off](../concepts/legacy-pairing-switch.md). |
| `max_gap_ms`, `ntp_timeouts` | Long idle gaps and NTP timeouts on the streaming connection point to network trouble. |
| `end=` | `teardown` or `closed` is normal. `error`, `timeout`, `reset`, `rejected-busy` (a second sender hit the single-sender limit), `server-stop`, `server-disconnect`, `unknown` and `evicted` explain abnormal ends. |

A `fail client=<ip> at_ms=<ms> reason="..."` line is emitted immediately for receive errors, dead-connection timeouts, busy rejections, connection resets and other UxPlay error lines. Unknown error text is replaced by the constant `uxplay error`. The full format, the tracking rules and the privacy design are in [Connection Logging and FERPA Privacy](../concepts/connection-logging-and-privacy.md).

Other tags worth knowing when `psd-airplay` is not enough:

- `AirPlayService` logs service events under its own tag, including `Advertising without legacy pairing (persist.psd401.airplay.legacy_pairing=0)` when the property is active.
- The native layer logs under `AirPlayNative`, but only at error level. Debug-level UxPlay output is deliberately kept out of logcat because it contains headers and plists that carry the sender's device name.

Do not add a way to log a device name while debugging. If a new diagnostic is needed, follow the rules in the logging page: only whitelisted native lines, constant messages or regex-validated identifiers.

## Changing settings over adb

A panel installed by IT has no one at the screen, so settings can be changed with broadcasts to `SettingsReceiver`. It is exported but protected by `android.permission.DUMP`, so `adb shell` can use it and ordinary installed apps cannot. It handles two actions:

| Action | Extras | Reply |
| --- | --- | --- |
| `io.github.jqssun.airplay.SET_SETTING` | string extras `key` and `value` | `RESULT_OK` with `key=value`, or `RESULT_CANCELED` with `unknown key: ...` or `invalid value for ...` |
| `io.github.jqssun.airplay.LIST_SETTINGS` | none | `RESULT_OK` with JSON mapping each key to its `value` and `default` |

Values are always text (`--es`). The receiver looks the key up in the typed `Prefs.all` registry and calls the pref's own parser and range check, so an invalid write changes nothing and reports the failure. Writes go to the same `settings` SharedPreferences file as the settings screen. A key flagged as restart-required then restarts a running server after a 500 ms debounce, and that drops any active session. Details are in [Settings and Prefs](../concepts/settings-and-prefs.md).

```bash
# inside adb shell
am broadcast -n <package>/io.github.jqssun.airplay.SettingsReceiver \
  -a io.github.jqssun.airplay.SET_SETTING --es key "server_name" --es value "Speaker"
am broadcast -n <package>/io.github.jqssun.airplay.SettingsReceiver \
  -a io.github.jqssun.airplay.LIST_SETTINGS
```

Two things need care on this fork:

- **Package name.** The README's example uses `io.github.jqssun.airplay/.SettingsReceiver`, copied from upstream. This build sets `applicationId` to `io.github.jqssun.airplay.psd` while the code namespace stays `io.github.jqssun.airplay`. The installed package is therefore the `.psd` one, and the receiver class keeps the namespace name. The shorthand `.SettingsReceiver` would expand against the installed package, so spell out the full class name as above. Confirm the installed package with `pm list packages | grep airplay` if a broadcast reports nothing delivered.
- **Start the app first.** The README launches `MainActivity` once (`am start -n <package>/io.github.jqssun.airplay.MainActivity`) before `LIST_SETTINGS`, so run it at least once after install.

The reply appears in the `am broadcast` output as the result code and data. The `--es` values are strings only, so booleans are `true` or `false` and integers are decimal.

## System properties

The PSD build reads two OS-level properties through a `getprop` subprocess (`PsdName.prop`). It returns nothing on any failure, so an unreadable property behaves as unset. SELinux still decides what the app may read. Neither property is a `SharedPreferences` setting, so `LIST_SETTINGS` does not show them.

| Property | Effect | Notes |
| --- | --- | --- |
| `persist.psd401.airplay.legacy_pairing` | Only the trimmed value `0` makes the receiver advertise without AirPlay feature bit 27 (mask `0x08000000`). Senders then skip `/pair-setup` and `/pair-verify` and connect faster. | Read when the server starts, so restart the receiver after changing it. "Require PIN" keeps the bit on regardless. Off by default, and experimental. |
| `persist.psd.room_name` | Second choice in the advertised-name order. | Used when no name was typed in the app. See [Device Naming](../concepts/device-naming.md). |

On a rooted panel, set the pairing property with:

```bash
adb shell su 0 setprop persist.psd401.airplay.legacy_pairing 0
```

Then restart the receiver. The `persist.` prefix keeps the value across reboots. Unset it, or set any other value, to go back to the default. Check the result in two places: the `Advertising without legacy pairing ...` service log line, and `pairing=no` on later `psd-airplay` summaries.

The advertised name also falls back, in order, to the `psd_room_name` value in `Settings.Global`, then `PSD-<serial>`, then `PSD-<wlan0 MAC without colons>`, and finally the default. The serial lookup needs `READ_PRIVILEGED_PHONE_STATE`, which the manifest declares for this purpose. This lets imaged panels get unique names with no taps. When two panels show the same name to senders, check these sources in that order.

## Putting it together: a debugging session

1. `adb connect <panel>:5555`, then `adb install -r` the debug APK if you need a new build.
2. `adb logcat -s psd-airplay` in one terminal, and reproduce the problem from an iPad or Mac.
3. Read the `conn` line when the sender disconnects. Check `end=`, `errors`, the step times and `ntp_timeouts`.
4. Run `LIST_SETTINGS` to see what the receiver is actually configured with, including each value's default.
5. Change one setting or property at a time. Restart-flagged settings restart the server on their own. For `legacy_pairing`, restart the receiver by hand.

## Hardware and platform constraints

- **No USB device port.** Use network adb. Do not expect to sideload with a cable.
- **Touch only.** Input is fingers: no pen and no remote. Settings must be reachable by finger or over adb.
- **Android 11, API 30.** The app's `minSdk` is 23 and `targetSdk` is 37, so panel behavior is decided by the OS and its SELinux policy. App access to serial numbers, MAC addresses and system properties is limited by it.
- **ABIs.** Decide which ABIs ship by reading `allAbis` and `abiFilters` in `app/build.gradle.kts` before changing them. Do not change the list from assumptions about the panel.
- **No upstream release signing.** Upstream's release workflow signs and publishes with secrets PSD does not hold, so here it runs only by hand (`workflow_dispatch`). The documented install route is the debug APK over adb.

## Related pages

- [Connection Logging and FERPA Privacy](../concepts/connection-logging-and-privacy.md): the log format and the no-device-names rule.
- [Legacy Pairing Feature Bit 27](../concepts/legacy-pairing-switch.md): how the pairing property reaches the native feature mask.
- [Settings and Prefs](../concepts/settings-and-prefs.md): the registry behind `SettingsReceiver`.
- [Device Naming](../concepts/device-naming.md): how the advertised name is resolved.
- [Build and Native Toolchain](build-and-native-toolchain.md): producing the APK.
