---
type: configuration switch
title: Legacy Pairing Feature Bit 27
description: How the PSD-fork system property persist.psd401.airplay.legacy_pairing=0 clears AirPlay feature bit 27 ("supports legacy pairing"), how Require PIN overrides it, and how the decision reaches the native DNS-SD feature mask through nativeSetFeature.
tags: [airplay, pairing, feature-flags, psd-fork, system-property, native-bridge]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-305ad1582a97556feaa531f7
    resource: repo://app/src/main/cpp/native_bridge.cpp
  - id: openwiki-source-ead354da378194859044260d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/bridge/NativeBridge.kt
  - id: openwiki-source-b2dd8112f422f395c84fb298
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdName.kt
  - id: openwiki-source-4659dc79e245f633a28dc00d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdPairing.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-9c8d02d0b855a49efefe3493
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdPairingTest.kt
  - id: openwiki-source-23775c3de52f3ab95a13cb8b
    resource: repo://README.md
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Legacy Pairing Feature Bit 27

The PSD district build has an opt-in switch that makes the receiver advertise its AirPlay features **without bit 27** ("supports legacy pairing", mask `0x08000000` of `features1`). With the bit cleared, a sender skips `/pair-setup` and `/pair-verify` and connects faster. The README says this matches how Promethean's stock receiver behaves. The switch is **off by default**, so the bit stays advertised unless it is explicitly turned off. The README says it stays that way until an iPhone and an iPad each pass 10 clean mirror cycles with it on. See [PSD Fork Customizations](psd-fork-customizations.md) for the wider set of district-specific changes.

## The switch

The logic lives in the small `PsdPairing` object (`app/src/main/kotlin/io/github/jqssun/airplay/PsdPairing.kt`):

| Member | Meaning |
| --- | --- |
| `PROP` | `persist.psd401.airplay.legacy_pairing` |
| `LEGACY_PAIRING_BIT` | `27` |
| `LEGACY_PAIRING_MASK` | `1L shl 27`, which is `0x08000000` |
| `advertiseLegacyPairing(prop, requirePin)` | Pure decision function. |
| `advertiseLegacyPairing(requirePin)` | Reads the property through `PsdName.prop(PROP)`, then delegates to the pure function. |

The decision is `requirePin || prop?.trim() != "0"`. This gives these rules:

- **Only the trimmed value `"0"` drops the bit.** `getprop` output ends in a newline, so surrounding whitespace is tolerated (`"0\n"` and `" 0 "` both count as `0`).
- **Anything else keeps the bit.** That covers unset, empty, `"1"`, `"true"`, `"false"`, `"00"`, `"off"`, `"no"` and similar values. A typo therefore never changes the advertised features.
- **Require PIN always keeps the bit.** PIN entry needs `pair-setup-pin` plus `pair-verify`, so the code follows UxPlay, which keeps bit 27 on whenever `-pin` is set. This holds even with the property set to `0`.

The property is read with `PsdName.prop`, a `getprop` subprocess helper that returns `null` on any failure. That helper is shared with [device naming](device-naming.md). If `getprop` fails, the property reads as unset and the bit stays on. SELinux still decides what an app may read.

## How it reaches native

The decision is applied during server start in `AirPlayService`. Related ordering is covered in [AirPlay Service Lifecycle](../architecture/airplay-service-lifecycle.md).

```mermaid
flowchart TD
    A[prefs REQUIRE_PIN] --> B[nativeInit with requirePin]
    B --> C[nativeSetFeature FT_MIRROR / FT_AUDIO]
    C --> D{PsdPairing.advertiseLegacyPairing requirePin}
    D -- true --> E[no call, features unchanged]
    D -- false --> F[nativeSetFeature handle, 27, false]
    F --> G[dnssd_set_airplay_features clears bit 27]
    E --> H[nativeStart, then read TXT records]
    G --> H
    H --> I[Kotlin registers _airplay._tcp / _raop._tcp via NSD or USB mDNS]
```

1. `AirPlayService` reads `Prefs.REQUIRE_PIN` and passes it to `NativeBridge.nativeInit`. Native code then initializes the DNS-SD shim with a password flag that depends on this value, and generates a random PIN when it is set.
2. After the mirror and audio feature calls (`FT_MIRROR`, `FT_AUDIO`), the service checks `PsdPairing.advertiseLegacyPairing(requirePin)`.
3. If the result is `false`, it calls `NativeBridge.nativeSetFeature(nativeHandle, PsdPairing.LEGACY_PAIRING_BIT, false)` and logs `Advertising without legacy pairing (persist.psd401.airplay.legacy_pairing=0)`.
4. If the result is `true`, **no call is made**. The features stay exactly as the native defaults leave them, so the unset case is byte-for-byte today's behavior.
5. `nativeSetFeature` in `native_bridge.cpp` is a thin JNI wrapper. It returns silently if the handle or `ctx->dnssd` is null, and otherwise calls `dnssd_set_airplay_features(ctx->dnssd, bit, enabled ? 1 : 0)`. That is the same entry point used for the other single-bit toggles. See [Native Bridge and Callbacks](../architecture/native-bridge-and-callbacks.md).
6. The service then calls `nativeStart`, fetches the TXT records with `nativeGetAirplayTxtRecords` and `nativeGetRaopTxtRecords`, and registers them. The cleared bit is visible to senders only through these advertised records.

The feature mask itself comes from the UxPlay library's DNS-SD code, which is not part of this repository's app sources. The unit test records the expected values: the default `FEATURES_1` of `0x5A7FFEE6` becomes `0x527FFEE6` with bit 27 cleared.

## Operating it

On a rooted panel, per the README:

```
adb shell su 0 setprop persist.psd401.airplay.legacy_pairing 0
```

Then restart the receiver. The property is read only when the server starts, so a running server is not affected. The `persist.` prefix means the value survives reboots. To revert, unset it or set any value other than `0`. The log line `Advertising without legacy pairing …` confirms the bit was dropped for that run.

## Invariants and caveats

- The switch can only turn the bit **off**. There is no way to force it on beyond leaving the property unset or enabling Require PIN.
- Pairing is not removed from the receiver. The switch changes only what is advertised, and senders choose whether to attempt pairing from that.
- The feature is labeled experimental. Behavior on iOS senders is validated by manual mirror-cycle testing, not by automated tests.

## Tests

`app/src/test/kotlin/io/github/jqssun/airplay/PsdPairingTest.kt` runs on the JVM and exercises only the pure overload and the constants. It covers:

- unset, empty and newline-only values keep the bit;
- other values such as `1`, `true`, `00`, `off` and `" 1 "` keep it;
- `0`, `"0\n"` and `" 0 "` drop it;
- `requirePin = true` keeps the bit even with `0`;
- bit 27 equals mask `0x08000000`, and clearing it from `0x5A7FFEE6` gives `0x527FFEE6`.

The service wiring, the JNI call and the actual TXT output are not covered by tests.
