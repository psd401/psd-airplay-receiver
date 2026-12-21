---
type: architecture
title: AirPlayService Lifecycle and State
description: How the foreground AirPlayService owns the native receiver handle, mDNS advertisement, renderers and StateFlows. Covers server start, stop and restart, sender connection counting, mirror, video and audio-only session modes, and how MainViewModel exposes the state to the UI.
tags: [airplay-service, lifecycle, foreground-service, stateflow, mdns, session-state, mainviewmodel]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-f68bd42673ba9d0ec9b5b2fb
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/BootReceiver.kt
  - id: openwiki-source-124f89d118414eb15c0fb74d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/discovery/NsdServiceManager.kt
  - id: openwiki-source-5d530a3f0a96eb5ea713b620
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/MainActivity.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-de028f5fb52286a85aadd4ac
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/viewmodel/MainViewModel.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# AirPlayService Lifecycle and State

`AirPlayService` (`app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt`) is the center of the receiver app. It is a `LifecycleService` that:

- owns the native receiver handle (`nativeHandle`),
- owns the mDNS advertisement (NSD or USB),
- owns the video and audio renderers,
- owns the `StateFlow`s that describe the receiver and its current session.

It also implements `RaopCallbackHandler` and `LogListener`, so the native layer calls into it directly. See [Native Bridge and Callbacks](native-bridge-and-callbacks.md) for the JNI side.

## Entrypoints

| Entrypoint | Caller | Behavior |
|---|---|---|
| `onBind` returning `LocalBinder` | `MainActivity` (`bindService(..., BIND_AUTO_CREATE)`) | Gives the UI the service instance in-process. |
| `startServer()` | `MainViewModel.startServer()`, from the UI or the activity's auto-start | Calls `_startServer(ensureServiceStarted = true)`. |
| `onStartCommand` with `ACTION_START_SERVER` | `BootReceiver` through `startForegroundService` | Calls `promoteToForeground()` first, then `_startServer(ensureServiceStarted = false)`. The service stops itself if the server did not reach `RUNNING`. Returns `START_NOT_STICKY`. |
| `stopServer()` | `MainViewModel.stopServer()`, `onDestroy`, and the activity's `onStop` policy | Runs `_shutdown()`, removes the foreground notification and calls `stopSelf()`. |
| Native callbacks (`onConnectionInit`, `onMirrorRunning`, `onVideoPlay` and others) | Native threads | Mutate the state flows. |

The boot path is covered in [Boot Auto-Start](../workflows/boot-autostart.md). `BootReceiver` acts only on `BOOT_COMPLETED` or `QUICKBOOT_POWERON`. It requires `Prefs.BOOT_AUTO_START`. It also requires that `PsdBoot.nativeLoads()` succeeds, so a missing native library skips the start instead of crashing.

## Server state machine

`ServerState` has three values: `STOPPED`, `RUNNING` and `ERROR`. The service starts in `STOPPED`.

```mermaid
stateDiagram-v2
    [*] --> STOPPED
    STOPPED --> RUNNING: _startServer succeeds
    STOPPED --> ERROR: _failStart
    ERROR --> RUNNING: _startServer retried
    RUNNING --> STOPPED: _shutdown
    RUNNING --> RUNNING: _restartServer on restart pref change
    RUNNING --> STOPPED: restart fails then stopSelf
```

Caption: server states and the transitions between them. A start failure lands in `ERROR` (not `STOPPED`), and a retry from `ERROR` is allowed because `_startServer` returns early only when the state is already `RUNNING`.

### Start sequence (`_startServer`)

Steps run in this order:

1. If the state is already `RUNNING`, return.
2. Check `hasLocalNetwork()`. If it is missing, log "Local network permission denied" and call `_failStart()`.
3. Resolve the advertised name with `PsdName.resolve` from `Prefs.SERVER_NAME`.
4. Acquire a `PARTIAL_WAKE_LOCK` (`airplay:server`).
5. Create an `NsdServiceManager` and acquire its Wi-Fi multicast lock.
6. Pick a hardware address. It prefers a usable `wlan*` or `eth*` MAC. Otherwise it uses a per-install random locally administered MAC persisted in `Prefs.FALLBACK_MAC_ADDRESS`. The last resort is a fixed `AA:BB:CC:DD:EE:FF`.
7. Pass the device's native output sample rate and burst size to `NativeBridge.nativeSetDefaultStreamValues`, for the Oboe OpenSL ES path.
8. Call `NativeBridge.nativeInit(this, hwAddr, name, keyFile, nohold, requirePin)`. The key file is `filesDir/airplay.pem`. A handle of `0` means failure. On success, `audioRenderer.attachEngine(handle)` is called.
9. Apply preferences to the native side and the renderers:
   - decoder selection through `videoRenderer.selectDecoders`, which drives H.265 enablement;
   - ALAC and AAC codecs;
   - HLS (the "video" advertisement);
   - feature bits for mirroring and audio;
   - the optional `PsdPairing` legacy-pairing bit;
   - the `maxFPS`, `overscanned` and `audio_delay_micros` plist values;
   - the display size from `_displaySize()`.
10. Call `NativeBridge.nativeStart(handle, port)`. A negative port is a failure and calls `_failStart()`.
11. Read the TXT records and service names back from native code. These come from `nativeGetRaopTxtRecords`, `nativeGetAirplayTxtRecords`, `nativeGetRaopServiceName` and `nativeGetServerName`. Build the `MdnsService` list: `_raop._tcp` only if audio is advertised, and `_airplay._tcp` always.
12. Register the services. With `Prefs.USB_ONLY` they go through `UsbMdnsAdvertiser`. Otherwise `NsdServiceManager.register` is used. See [mDNS Discovery](../integrations/discovery-mdns.md).
13. Set `_serverState = RUNNING`. If the start came from the UI (`ensureServiceStarted = true`), call `startForegroundService` so the service outlives the bound activity. Then call `promoteToForeground()`.

The advertised TXT records and the actual port come from the native layer after `nativeStart`. mDNS registration therefore always happens after the native server is listening.

`_failStart()` is the unwind path. It detaches the audio engine, destroys any native handle, releases NSD and the wake lock, sets `ERROR`, and drops the foreground state if it had been entered.

`promoteToForeground()` posts the media-style notification (id 1, channel `airplay_service`, low importance) with `FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE`. The manifest also declares `mediaPlayback` for the service.

### Stop and restart

`_shutdown()` tears everything down in this order:

1. Detach the audio engine.
2. Call `nativeStop` then `nativeDestroy`, and zero the handle.
3. Reset the DACP controller.
4. Stop the USB advertiser and release NSD, which unregisters services and the multicast lock.
5. Release the wake lock.
6. Release the video renderer and stop the `AirPlayVideoPlayer`.
7. Deactivate the media session.
8. Reset the session flows (`audioOnly`, `videoPlaybackActive`, `mirroringActive`, `videoPlaybackInfo`, track info, position and duration).
9. Set `STOPPED`.
10. Set `connectionCount = 0`.
11. Reset the sender-volume state.

`onDestroy()` calls `stopServer()` and then releases the DACP player, the media and volume broadcast receivers, the DACP controller and the media session.

`onCreate` also starts three preference collectors on `lifecycleScope`:

- Audio configuration changes are debounced by 500 ms and sent to `audioRenderer.updateConfig`.
- `SYNC_CLIENT_VOLUME` is tracked.
- Any preference whose definition has `restart == true` triggers `_restartServer()` after a 500 ms debounce. `_restartServer` does nothing unless the state is `RUNNING`. It runs `_shutdown()` then `_startServer(false)`, and calls `stopSelf()` if the restart did not reach `RUNNING`.

A device rotation does not restart the server. `onConfigurationChanged` re-sends `nativeSetDisplaySize` only when the resolution preference is auto, and it takes effect "from next session".

## Session model: connections, mirror, video, audio-only

The service tracks the number of sender TCP connections separately from what kind of session is active.

- **Connection count.** `onConnectionInit` increments `_connectionCount`. `onConnectionDestroy` decrements it, floored at 0. The native layer fires `onConnectionInit` for every TCP connection to the port. When the count returns to 0 the service runs the "last sender gone" cleanup:
  - It fires `PsdLaunch.Event.ALL_DISCONNECTED`.
  - It ends any AirPlay video playback. This runs first, because clients may drop without sending `POST /stop` and the poll state must still be intact.
  - It stops the audio renderer, to release output devices.
  - It clears the audio-only flag, track info, position, duration and cover art.
  - It resets the DACP controller and the sender volume. On the main thread it also restores a server volume that was parked at zero.
  - It deactivates the media session and refreshes the notification.
- **Mirror.** `onMirrorRunning(true)` starts the video renderer session and sets audio-only to false. `onMirrorRunning(false)` stops the session, clears `_mirroringActive` and sets audio-only to true. `_mirroringActive` itself is set only when `onVideoSize` reports a real width and height. That callback also updates `videoAspect`, `videoResolution` and the renderer resolution.
- **Audio-only.** `onAudioFormat` starts the audio renderer and sets its format. If the audio is not screen-mirroring audio (`usingScreen == false`), it also sets playing and enters audio-only mode. `_setAudioOnly` activates or deactivates the `MediaSession`. Leaving audio-only clears track and cover metadata.
- **AirPlay video (HLS).** `onVideoSessionPoll` only timestamps a poll. `videoSessionPending()` is true for 3 seconds after a poll while no video, audio-only or mirroring session is active, and it is suppressed after a stop. `onVideoPlay` bumps `videoPlaySeq`, resets the playback info and starts `AirPlayVideoPlayer` on the HLS URL. That URL points at the native httpd and is valid only while the session lives. `onVideoStop` and the player's `onEnded` go through `_endVideoPlayback`. It suppresses further polls, so lingering polls cannot bounce the UI back to "pending".

```mermaid
stateDiagram-v2
    [*] --> Idle
    Idle --> Connected: onConnectionInit
    Connected --> Mirroring: onMirrorRunning true
    Mirroring --> AudioOnly: onMirrorRunning false
    Connected --> AudioOnly: onAudioFormat not screen
    Connected --> VideoPlayback: onVideoPlay
    VideoPlayback --> Connected: onVideoStop or player ended
    AudioOnly --> Mirroring: onMirrorRunning true
    Connected --> Idle: last onConnectionDestroy
    Mirroring --> Idle: last onConnectionDestroy
    AudioOnly --> Idle: last onConnectionDestroy
    VideoPlayback --> Idle: last onConnectionDestroy
```

Caption: logical session modes inside a `RUNNING` server, driven by native callbacks. These are not a single enum in the code. They are derived from the independent flows `connectionCount`, `mirroringActive`, `audioOnly` and `videoPlaybackActive`, and the diagram simplifies how those flows combine. For the sender side of the protocol see [Sender Connection and Session](../workflows/sender-connection-and-session.md).

### Other responsibilities tied to the lifecycle

- **PIN.** `onDisplayPin` stores `_lastPin`, forwards it to `pinCallback` and refreshes the notification. The pin is cleared by `onAudioFormat` or `onVideoSize`. Setting `pinCallback` replays the latest PIN immediately.
- **Launch on connect.** `_launchFor` consults `PsdLaunch` and the `LAUNCH_ON_CONNECT` preference before bringing `MainActivity` to the front. The events are `CONNECTED`, `PIN`, `MIRROR`, `AUDIO`, `VIDEO` and `ALL_DISCONNECTED`.
- **Media session and notification.** The notification shows track title, artist, album and transport actions only when audio-only with a title. Otherwise it shows the PIN text or the generic running text. It is refreshed only while the state is `RUNNING`.
- **Volume sync.** Sender volume in dB maps linearly to a fraction (-30 dB to 0 dB, and -144 dB means mute). With `SYNC_CLIENT_VOLUME`, the receiver's `STREAM_MUSIC` volume follows the sender, and local volume broadcasts drive the sender through DACP volume up and down steps. Otherwise the sender volume is applied as software gain on the audio renderer and the video player.
- **Logging.** `log()` writes to logcat and to `logCallback`. The activity sets that callback to `MainViewModel.addLog`.

## UI exposure through MainViewModel

The service holds the authoritative `StateFlow`s. Examples are `serverState`, `connectionCount`, `audioOnly`, `mirroringActive`, `videoPlaybackActive`, `videoPlaybackInfo`, `trackInfo` and `videoLocation`. The UI does not collect them directly. The flow is:

1. `MainActivity` binds with `BIND_AUTO_CREATE`. In `onServiceConnected` it assigns `logCallback` and `pinCallback`, and calls `viewModel.bindService(svc)`. It then refreshes the foreground service. If the service is already `RUNNING`, the activity calls `startService` so it stays started after the activity unbinds. After that it runs `_autoStart()`.
2. `_autoStart()` calls `viewModel.startServer()` only if `Prefs.AUTO_START` is on, the server is `STOPPED` and local-network access is granted.
3. While the activity is at least `STARTED`, a loop calls `MainViewModel.updateFromService()` every 200 ms. It copies the service's flows into the ViewModel's own `MutableStateFlow`s, which the Compose UI observes. This is a poll-and-copy, not a direct collection of the service flows.
4. `updateFromService()` adds some UI-specific logic:
   - A change in `videoPlaySeq` resets overlay, speed and scrub state.
   - Optimistic play/pause and speed values are held for 700 ms so stale snapshots do not overwrite local actions.
   - Video fields are zeroed when no video is active.
   - Debug info is collected only when `Prefs.DEBUG_ENABLED` is on.
   - The sender volume, and whether it is adjustable (`dacpController.ready`), are mirrored.
5. Commands go the other way through the same reference: `startServer`, `stopServer`, surface attach and detach, video transport, scrub, speed, download and volume. All of them are null-safe on `service`, so they become no-ops when the service is unbound.

`MainActivity` also applies lifecycle policy using this state:

- Screen-on is kept while `KEEP_SCREEN_ON` is set and `connectionCount > 0`.
- Picture-in-picture auto-enters only when the server is `RUNNING` and a sender is connected.
- In `onStop`, if `RUN_IN_BACKGROUND` is off, the activity is not changing configuration, the server is `RUNNING` and `connectionCount == 0`, the server is stopped. It never stops mid-session.

## Invariants and failure semantics

- Only `_startServer` creates the wake lock, the NSD manager and the native handle. Every failure path or shutdown releases the same three. `nativeHandle == 0L` is the sentinel for "no native server".
- `RUNNING` is set only after `nativeStart` succeeded and the mDNS registration was attempted. Individual NSD registration failures are only logged by `NsdServiceManager`'s listeners. They do not change `ServerState`.
- Native callbacks arrive on native threads, so values read from them are `StateFlow`s or `@Volatile`. UI-affecting volume work is posted to the main handler.
- The service is `START_NOT_STICKY`. After the process dies, the server is not revived by the system. It comes back only through the boot receiver or the activity's auto-start.
- `stopServer()` is idempotent in effect, and `onDestroy` always calls it.

## Configuration touchpoints

Preferences read here include `SERVER_NAME`, `SERVER_PORT`, `RESOLUTION`, `MAX_FPS`, `OVERSCANNED`, `AUDIO_LATENCY_MS`, `H265`, `ALAC_ENABLED`, `AAC_ENABLED`, `ADVERTISE_VIDEO`, `ADVERTISE_MIRRORING`, `ADVERTISE_AUDIO`, `ALLOW_NEW_CONN`, `REQUIRE_PIN`, `USB_ONLY`, `LAUNCH_ON_CONNECT`, `SYNC_CLIENT_VOLUME`, `AUTO_START`, `BOOT_AUTO_START` and `RUN_IN_BACKGROUND`. Preferences flagged `restart` cause a live server restart through the debounced collector.

## Tests

There are no unit tests for `AirPlayService` itself. `app/src/test/kotlin/io/github/jqssun/airplay/` has JVM tests for the helpers it delegates to: `PsdBootTest`, `PsdLaunchTest`, `PsdNameTest`, `PsdPairingTest` and `PsdConnectionLogTest`.
