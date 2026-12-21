---
type: concept
title: Settings and Prefs
description: How the typed Prefs registry, the "settings" SharedPreferences file, the DUMP-protected SettingsReceiver ADB interface and the Settings screen share one validated store, and how changes reach the service, renderers and native AirPlay engine.
tags: [settings, prefs, sharedpreferences, adb, settingsreceiver, configuration, restart]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-186e96b8d6739f3745947903
    resource: repo://app/src/main/AndroidManifest.xml
  - id: openwiki-source-f68bd42673ba9d0ec9b5b2fb
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/BootReceiver.kt
  - id: openwiki-source-5d530a3f0a96eb5ea713b620
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/MainActivity.kt
  - id: openwiki-source-3fafc4af518522c9a38704fe
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/Prefs.kt
  - id: openwiki-source-61a8520244d4af1ff917b6e9
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/AudioRenderer.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-bdb32c13f229cdee7d2796fa
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AudioPrefs.kt
  - id: openwiki-source-f11e9fa8371b9e28ddceaeee
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/SettingsReceiver.kt
  - id: openwiki-source-b9daa2bdaee39560f7632c32
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/SettingsScreen.kt
  - id: openwiki-source-de028f5fb52286a85aadd4ac
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/viewmodel/MainViewModel.kt
  - id: openwiki-source-23775c3de52f3ab95a13cb8b
    resource: repo://README.md
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Settings and Prefs

All user-visible configuration lives in a single Android `SharedPreferences` file named `settings` (`Prefs.NAME`). Access goes through a small typed registry in `Prefs.kt` instead of raw keys. The Compose settings screen, the `SettingsReceiver` ADB interface, `AirPlayService`, `BootReceiver` and the audio renderer all use the same `Pref` objects. This gives them the same keys, defaults and validation.

## The typed registry

`Pref<T>` is a sealed class holding a `key`, a default `def`, and a `restart` flag. Three concrete types exist:

| Type | Parsing from text | Validity |
| --- | --- | --- |
| `BoolPref` | `toBooleanStrictOrNull` (only `true`/`false`) | always valid |
| `IntPref` | `toIntOrNull` | must fall in the declared `range` |
| `StrPref` | identity | a per-pref `check` lambda |

Behavior shared by every pref:

- **Read:** `Pref.read` loads the stored value and returns it only if it passes `valid`. Otherwise it returns the default. A corrupt or out-of-range stored value therefore never escapes the registry. The operator `prefs[Prefs.X]` is shorthand for `read`.
- **Write:** `Pref.write` returns `false` and writes nothing if the value is invalid. Callers (UI, ADB) get a boolean outcome.
- **Registration:** the `Prefs` object builds each pref through private `bool`/`int`/`str`/`tri` helpers. Each helper appends to an internal list, and `Prefs.all` exposes that list as a key-to-pref map. `Prefs.all` is the single source of truth for what ADB can see or change. Adding a `val` to `Prefs` registers it automatically.
- **Tri-state strings:** `tri(...)` makes a `StrPref` whose value is `auto`, `on` or `off` (`Prefs.AUTO/ON/OFF`). `Prefs.forced(v)` converts it to `Boolean?`, where `null` means "let the app decide". `H265` and `OPERATING_RATE` use this.
- **String constraints:** `RESOLUTION` accepts `auto`, `portrait`, `landscape` or a `WxH` size matching `[1-9]\d{0,4}x[1-9]\d{0,4}`.

Some pref keys come from platform constants. `KEY_ALLOW_FRAME_DROP` and `KEY_PRIORITY` use `MediaFormat.KEY_ALLOW_FRAME_DROP` and `MediaFormat.KEY_PRIORITY` as their storage keys. `FALLBACK_MAC_ADDRESS` is a plain string constant, not a registered `Pref`. `AirPlayService` reads and writes it directly for the persisted random hardware address. It is therefore invisible to, and not settable through, the ADB interface.

### Observing changes

Two extension functions turn the preference file into coroutine flows:

- `SharedPreferences.changes()` is a `callbackFlow` over `OnSharedPreferenceChangeListener` that emits the changed key. It unregisters the listener when collection stops.
- `SharedPreferences.observe { ... }` re-runs a read lambda on every change. It emits the initial value on start and applies `distinctUntilChanged`, so unrelated key changes do not produce duplicate emissions.

## Pref groups

The registry groups settings by effect, using the same grouping the settings screen shows.

- **Server and lifecycle:** `server_name`, `server_port` (1..65535), `auto_start`, `boot_auto_start`, `run_in_background`, `usb_only`, `require_pin`, `allow_new_conn`, `launch_on_connect`. See [Device Naming](device-naming.md) for how `server_name` is resolved to the advertised name.
- **Display and video:** `resolution`, `max_fps`, `overscanned`, `h265`, `enforce_sdr`, `key_allow_frame_drop`, `operating_rate`, `scheduled_output_buffer_release`, `low_latency`, `auto_fullscreen`, `keep_screen_on`, `idle_preview`.
- **Audio:** `alac_enabled`, `aac_enabled`, `force_sw_alac`, `force_sw_aac`, `sync_client_volume`, `audio_latency_ms` (-1 means "not set"), `audio_auto_buffer`, `audio_cushion_ms`, `audio_adaptive_step`, `oboe_buffer_frames`.
- **Advertising:** `advertise_video`, `advertise_mirroring`, `advertise_audio`.
- **Diagnostics:** `debug_enabled`, `benchmark_log`, `developer_options`.

`ADAPTIVE_PERCENTILES = [80, 85, 90, 95, 99]` maps the `audio_adaptive_step` slider (0..4, default 3) to the arrival-delay percentile that the adaptive cushion targets. Lower values mean less latency and higher values mean more stability. `audio_cushion_ms` is a fixed cushion used only when `audio_auto_buffer` is off.

## Propagation: from a write to the running system

Every writer ends up calling `SharedPreferences.edit`. Listeners in `AirPlayService` then decide what happens. The `restart` flag on each pref decides which path a change takes.

```mermaid
flowchart TD
    UI["SettingsScreen via MainViewModel.set"] --> W["Pref.write validates then stores"]
    ADB["SettingsReceiver SET_SETTING"] --> W
    W --> SP[("SharedPreferences settings")]
    SP --> A["audioConfigFlow"]
    SP --> V["SYNC_CLIENT_VOLUME observer"]
    SP --> R["changes filtered by restart flag"]
    A -->|"debounce 500 ms"| AR["AudioRenderer.updateConfig"]
    AR --> NA["nativeServerAudioConfigure"]
    V --> CV["apply client volume mode"]
    R -->|"debounce 500 ms"| RS["_restartServer if RUNNING"]
    RS --> ST["_shutdown then _startServer reads prefs again"]
    ST --> NB["NativeBridge setters and mDNS registration"]
```

Settings write to the file, and listeners in `AirPlayService.onCreate` react. The diagram shows the three reaction paths.

### Live-applied audio settings

`readAudioConfig` (in `service/AudioPrefs.kt`) builds an `AudioConfig` snapshot from eight prefs: cushion, percentile, Oboe buffer frames, forced software ALAC/AAC, real-time priority (from `key_priority`), low latency and benchmark log. If `audio_auto_buffer` is on, `cushionMs` is `0`, which selects the adaptive path. Otherwise it is `audio_cushion_ms`. `audioConfigFlow()` observes this snapshot. The service collects it with a 500 ms debounce and calls `AudioRenderer.updateConfig`. That stores the config and, if a server handle is attached, pushes it to the native engine with `nativeServerAudioConfigure`. When the server is not running the config is only remembered and is pushed after the engine attaches. See [Native Audio Engine](../architecture/native-audio-engine.md) for what the native side does with it.

A few of these prefs also have `restart = true` (`key_priority`, `benchmark_log`). Changing them takes both paths: a live push and a server restart.

`SYNC_CLIENT_VOLUME` has its own observer. It updates a volatile flag in the service, ends any client-volume drive in progress and re-applies the client volume. It does not restart the server.

### Restart-required settings

The service watches all key changes and keeps only keys whose registered pref has `restart == true`. After a 500 ms debounce it calls `_restartServer()`. That function does nothing unless the server state is `RUNNING`. Otherwise it runs `_shutdown()` and then `_startServer()`, and calls `stopSelf()` if the restart fails. The debounce lets several quick edits, such as a typed port or several ADB writes in a row, collapse into one restart.

Restart-flagged prefs are those read only once at server start: name, port, H.265, SDR, frame-drop, operating rate, scheduled buffer release, ALAC/AAC enablement, resolution, max FPS, overscan, PIN, new-connection policy, audio latency, benchmark log, advertising toggles and USB-only. Settings without the flag are either read on demand (`launch_on_connect` when a connection arrives, `boot_auto_start` in `BootReceiver`, `auto_start` and `run_in_background` in `MainActivity`) or observed by the UI (`debug_enabled`, `idle_preview`, `auto_fullscreen`, `keep_screen_on`).

When `_startServer` runs it reads the prefs again and pushes them to each consumer:

- **Native engine init:** `nativeInit` receives the resolved name, `allow_new_conn` as `nohold` and `require_pin`. After init, `nativeSetH265Enabled`, `nativeSetCodecs` (ALAC/AAC), `nativeSetHlsEnabled` (from `advertise_video`), `nativeSetFeature` for mirroring and audio, and `nativeSetPlist` for `maxFPS`, `overscanned` and (only when `audio_latency_ms >= 0`) `audio_delay_micros` (ms × 1000) configure what it advertises.
- **Video renderer fields:** `enforceSdr`, `keyAllowFrameDrop`, `selector.maxOperatingRate`, `benchmarkLog` and `scheduledOutputBufferRelease`. `h265` is passed through `Prefs.forced` into decoder selection.
- **Display size:** `resolution` and `max_fps` drive `_displaySize`, which `nativeSetDisplaySize` applies. In `auto` mode the orientation follows the device. `onConfigurationChanged` re-advertises on rotation, and the new size applies from the next session. Explicit sizes are clamped to what the decoder supports.
- **Network:** `server_port` goes to `nativeStart`. `usb_only` chooses `UsbMdnsAdvertiser` instead of the regular NSD registration. `advertise_audio` controls whether the RAOP service is registered.

The native layer does not read `SharedPreferences`. It receives every value through the `NativeBridge` calls above. The details are in [Native Bridge and Callbacks](../architecture/native-bridge-and-callbacks.md) and [AirPlay Service Lifecycle](../architecture/airplay-service-lifecycle.md).

## SettingsReceiver (ADB interface)

`SettingsReceiver` is a manifest-declared `BroadcastReceiver`. It is `exported="true"` but protected with `android:permission="android.permission.DUMP"`. Only callers holding `DUMP`, which in practice means `adb shell` or a privileged process, can send it intents. Ordinary installed apps cannot. It answers two actions:

| Action | Extras | Result |
| --- | --- | --- |
| `io.github.jqssun.airplay.SET_SETTING` | `key`, `value` (both string extras) | `RESULT_OK` with `key=value`, or `RESULT_CANCELED` with an error message |
| `io.github.jqssun.airplay.LIST_SETTINGS` | none | `RESULT_OK` with a JSON object mapping each key to `{"value": ..., "default": ...}` |

Values are always sent as text (`--es`) and parsed by the target pref's `parse`. A set fails with `unknown key: ...` if the key is not in `Prefs.all`. It fails with `invalid value for key: value` if the value is missing, does not parse, or fails `valid` (for example `server_port=70000`, `h265=maybe` or `resolution=0x0`). Failed writes leave the stored value untouched. A successful write goes through the same `SharedPreferences` file, so the service's observers fire and a restart-flagged key restarts a running server after the debounce. Results come back as the broadcast result code and data, which `am broadcast` prints.

Usage from the README:

```bash
am broadcast -n io.github.jqssun.airplay/.SettingsReceiver \
  -a io.github.jqssun.airplay.SET_SETTING --es key "server_name" --es value "Speaker"
am broadcast -n io.github.jqssun.airplay/.SettingsReceiver \
  -a io.github.jqssun.airplay.LIST_SETTINGS
```

The README launches `MainActivity` once before `LIST_SETTINGS`, which suggests the app should have been started at least once on the device. The receiver is the intended route for configuring display-less panels. See [Debugging on Panels](../operations/debugging-on-panels.md) for the broader ADB workflow.

## Settings screen and ViewModel

`MainViewModel` owns the UI's view of prefs. `pref(p)` returns a cached `StateFlow<T>` created with `observe { this[p] }.stateIn(viewModelScope, Eagerly, ...)`. `set(p, v)` calls `p.write` on the same `SharedPreferences` file. `SettingsScreen` collects one state per pref and calls `viewModel.set` on commit. The screen itself therefore holds no persisted state, and a change made over ADB shows up in an open screen through the same flow.

The screen enforces ranges at the input level, passing `Prefs.X.range` to numeric fields. It also maps special values. Audio latency is shown as a switch plus a 0..1000 slider in 50 ms steps, and turning the switch on writes 250 while off writes -1. The adaptive-step slider shows the percentile from `ADAPTIVE_PERCENTILES`. When automatic buffering is on the screen shows the adaptive slider, and otherwise it shows the fixed cushion field. `launch_on_connect` is only effective when overlay permission is available (`Settings.canDrawOverlays` on Android 10 and later). Turning it on sends the user to the overlay-permission screen if needed.

Settings are grouped into Server, Connection, Display, Decode and Developer sections. Most developer-level prefs (auto start, keep screen on, idle preview, advertise toggles, codec enablement, decoder tuning, audio buffering, debug overlay and benchmark log) only appear once `developer_options` is on. Hiding a setting does not disable it. A stored value stays in effect even when the developer section is collapsed. See [UI Layer](../architecture/ui-layer.md) for the screen structure.

## Extending the settings

To add a setting:

1. Declare it in `Prefs` with the right helper, a sensible `def`, a range or check, and `restart = true` only if the value is consumed once at server start.
2. Consume it. For a one-time value, read it in `_startServer` and push it to the renderer or `NativeBridge`. For a live value, add it to `AudioConfig` and `readAudioConfig`, or add a new observer.
3. Expose it in `SettingsScreen` through `viewModel.pref`/`viewModel.set`.

ADB listing, parsing and validation then work with no receiver changes. Because `Prefs.all` is the receiver's whitelist, anything that must not be remotely changeable, like the fallback MAC address, should stay out of the `Prefs` registry helpers.

## Failure and edge behavior

- Stored values that fail validation are silently replaced by defaults when read. Nothing rewrites the file.
- UI writes ignore the boolean result of `write`, so an invalid value from the UI is dropped without feedback. ADB writes report the failure.
- Restart-flagged changes made while the server is stopped or in an error state do nothing immediately. The new values are read at the next start.
- The restart path tears down the native handle, so active sessions are dropped when a restart-flagged setting changes while connected.
