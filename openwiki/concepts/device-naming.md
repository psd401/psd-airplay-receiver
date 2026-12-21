---
type: concept
title: AirPlay Device Naming
description: How PsdName picks the AirPlay name a panel advertises. The order is typed name, persist.psd.room_name, Settings.Global psd_room_name, PSD-<serial>, PSD-<wlan0 MAC>, then the upstream default. It also covers the rules for each step and the tests that pin them.
tags: [psd, naming, airplay, mdns, android-properties, wlan0]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-3fafc4af518522c9a38704fe
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/Prefs.kt
  - id: openwiki-source-b2dd8112f422f395c84fb298
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdName.kt
  - id: openwiki-source-4659dc79e245f633a28dc00d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdPairing.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-7f34b534370bd9ac4dbeb2d4
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/MainScreen.kt
  - id: openwiki-source-f52f21a4f1c101e185e35b58
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdNameTest.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# AirPlay Device Naming

`PsdName` (`app/src/main/kotlin/io/github/jqssun/airplay/PsdName.kt`) is a PSD-district addition. It chooses the name the receiver advertises over AirPlay from OS-level values. A fleet of imaged panels then gets distinct, meaningful names without anyone opening the app. See [PSD fork customizations](psd-fork-customizations.md) for the other PSD additions and [Settings and preferences](settings-and-prefs.md) for the `server_name` preference it reads.

## Resolution order

`PsdName.resolve(...)` returns the first usable value in this order:

1. **Typed name**: the `Prefs.SERVER_NAME` value (`server_name`) entered in the app.
2. **`persist.psd.room_name`**: a system property (`ROOM_PROP`), read with a `getprop` subprocess.
3. **`Settings.Global` `psd_room_name`**: `ROOM_SETTING`, read through the content resolver.
4. **`PSD-<serial>`**: the device serial.
5. **`PSD-<wlan0 MAC>`**: the Wi-Fi MAC as 12 upper-case hex digits, with no colons.
6. **The upstream default**: `Prefs.SERVER_NAME.def`, which is `"Android AirPlay"`.

```mermaid
flowchart TD
    A[typed name non-blank and != default?] -->|yes| R[use it]
    A -->|no| B[persist.psd.room_name non-blank?]
    B -->|yes| R
    B -->|no| C[Settings.Global psd_room_name non-blank?]
    C -->|yes| R
    C -->|no| D[serial non-blank and not 'unknown'?]
    D -->|yes| S[PSD-serial]
    D -->|no| E[wlan0 MAC valid, not all-zero or 02:00:00:00:00:00?]
    E -->|yes| M[PSD-MAC hex]
    E -->|no| F[default name]
```

## Rules for each step

- **Cleaning.** Every input is trimmed, and an empty result counts as absent. `getprop` output ends in a newline and sysfs MAC files do too, so this matters in practice. Tests cover `"  Room 7\n"` resolving to `Room 7`.
- **Typed name equal to the default counts as not typed.** Upstream stores no "unset" marker, so a stored value that equals `Prefs.SERVER_NAME.def` cannot be told apart from an untouched field. Typing the literal default therefore does not override the room name. A blank typed name is also treated as untyped.
- **Serial.** A serial equal to `"unknown"` (case-insensitive) is rejected, and the name falls through to the MAC.
- **MAC.** The MAC is accepted only if it matches six colon-separated hex octets. All-zero (`000000000000`) and the Android placeholder `020000000000` are rejected. The whole MAC is used, not a suffix, so no two panels share the fallback name (the code comment tags this AIR-11). A rejected MAC leaves the upstream default.
- **Prefix.** Both derived names use the `PSD-` prefix (`SERIAL_PREFIX`).

## Where the inputs come from

- **Property.** `prop(key)` runs `getprop <key>` through `ProcessBuilder`. This works on every SDK level, but SELinux still decides what the app may read. Any failure gives `null`.
- **Setting.** `Settings.Global.getString` is wrapped in `runCatching`, so a failure is treated as unset.
- **Serial.** `Build.getSerial()` is used on API 26+ and `Build.SERIAL` below that. It needs `READ_PHONE_STATE` (API 26-28) or `READ_PRIVILEGED_PHONE_STATE` (API 29+). If the result is missing or `unknown`, it falls back to `getprop ro.serialno`.
- **Wi-Fi MAC.** `wifiMac()` reads `/sys/class/net/wlan0/address` (`WIFI_MAC_PATH`), returning `null` if the file is unreadable. The code comment says a `priv_app` can read `sysfs_net`, while bionic hides the MAC from apps that target R and later. So the sysfs path is used instead of the `WifiInfo` or `NetworkInterface` APIs.

The Context overload, `resolve(context, typed, default)`, wires these sources into the pure overload `resolve(typed, roomProp, roomSetting, serial, default, wifiMac = null)`. The pure overload takes plain strings, which is why it can be unit-tested on the JVM.

## Callers and lifecycle

- **Service start.** `AirPlayService._startServer` calls `PsdName.resolve(this, prefs[Prefs.SERVER_NAME], Prefs.SERVER_NAME.def)`. It passes the result to `NativeBridge.nativeInit(...)` as the server name. It later registers the `_airplay._tcp` mDNS service under `nativeGetServerName(handle) ?: effectiveName`. The native name can therefore differ from the resolved name. See [AirPlay service lifecycle](../architecture/airplay-service-lifecycle.md).
- **Main screen.** `MainScreen` calls the same function, remembered on `serverName`, so the card title shows the name that will be advertised.
- **Restart needed.** `SERVER_NAME` is declared with `restart = true`. The name is resolved once per server start, so a change to the property, the global setting or the typed name takes effect only after the server restarts. The main screen recomputes only when `serverName` changes, so it can lag a changed property until recomposition.
- **Sibling use.** `PsdName.prop` is `internal` and is reused by `PsdPairing` to read its own property, `persist.psd401.airplay.legacy_pairing`.

## Failure behavior

Every source is wrapped in `runCatching`, so a missing permission, SELinux denial or unreadable file cannot crash startup. Resolution simply moves on to the next step. The worst case is the upstream default name, which several panels could share.

## Tests

`app/src/test/kotlin/io/github/jqssun/airplay/PsdNameTest.kt` runs on the JVM without a device. It covers:

- Precedence: typed beats property, property beats setting, and the serial and MAC come after the room names.
- The typed-equals-default and blank-typed cases.
- Trimming.
- The `unknown` and blank serial cases.
- Unique names for two panels that differ only in MAC (`...5301` and `...5302`).
- A serial winning over the MAC, and a room name winning over the MAC.
- Rejection of placeholder or malformed MACs (`02:00:00:00:00:00`, all-zero, empty, too short, dash-separated, `null`).
- `wifiMac(File)` reading a temp file, returning `null` for a missing file, and `WIFI_MAC_PATH` being the `wlan0` path.

## Changing it safely

- When adding a source, put it in the pure `resolve` overload and add a precedence test. Keep the `clean()` treatment.
- Keep the fallback names unique per device. Do not shorten the MAC.
- Do not rely on getting a name from the typed field alone. The typed-equals-default rule is what lets OS-level names apply on a fresh install.
