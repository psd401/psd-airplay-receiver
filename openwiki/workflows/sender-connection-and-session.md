---
type: workflow
title: Sender Connection and Session Flow
description: End-to-end flow of an AirPlay sender using this receiver. It covers mDNS advertisement, TCP connect, PIN pairing, mirror, audio and HLS video setup, the PsdLaunch rule that brings the screen to the front, and teardown when the last sender disconnects.
tags: [airplay, session, pairing, pin, psd-launch, mirroring, connection-lifecycle, raop-callbacks]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-305ad1582a97556feaa531f7
    resource: repo://app/src/main/cpp/native_bridge.cpp
  - id: openwiki-source-5d530a3f0a96eb5ea713b620
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/MainActivity.kt
  - id: openwiki-source-3fafc4af518522c9a38704fe
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/Prefs.kt
  - id: openwiki-source-ebcd97fdaaeed97f7388f65b
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdLaunch.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-3e13d3a628e5857854d97826
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdLaunchTest.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Sender Connection and Session Flow

This page follows one AirPlay sender (an iPhone, iPad or Mac) from the moment it finds the receiver to the moment its last connection closes. The Kotlin side is `AirPlayService`, which implements `RaopCallbackHandler`. The protocol work (pairing, RTSP, mirror and audio streams, HLS) happens in the native UxPlay code. Native code reaches Kotlin through the callbacks in `android_raop_callbacks.c`. For the service's own states see [AirPlayService Lifecycle and State](../architecture/airplay-service-lifecycle.md). For the JNI layer see [Native Bridge and Callbacks](../architecture/native-bridge-and-callbacks.md).

## Phases at a glance

```mermaid
sequenceDiagram
    participant Snd as Sender
    participant Svc as AirPlayService
    participant Nat as Native UxPlay
    participant PL as PsdLaunch
    participant UI as MainActivity

    Svc->>Nat: nativeInit, nativeStart(port)
    Svc->>Svc: register _airplay._tcp and _raop._tcp
    Snd->>Nat: resolve mDNS, open TCP connection
    Nat->>Svc: onConnectionInit
    Svc->>PL: CONNECTED (never launches)
    opt Require PIN is on
        Snd->>Nat: pair-pin-start and pair-setup-pin
        Nat->>Svc: onDisplayPin(pin)
        Svc->>PL: PIN
        PL-->>Svc: launch once
        Svc->>UI: startActivity (reorder to front), show PIN
    end
    Snd->>Nat: SETUP for mirror, audio or HLS video
    Nat->>Svc: onClientModel(model)
    alt screen mirroring
        Nat->>Svc: onVideoSize, onMirrorRunning(true), onAudioFormat
        Svc->>PL: MIRROR and AUDIO
        Nat->>Svc: onVideoData frames
    else audio only
        Nat->>Svc: onAudioFormat(usingScreen false)
        Svc->>PL: AUDIO
    else HLS video
        Nat->>Svc: onVideoSessionPoll, then onVideoPlay(url)
        Svc->>PL: VIDEO
    end
    Snd->>Nat: close connection
    Nat->>Svc: onConnectionDestroy
    Svc->>PL: ALL_DISCONNECTED once the count hits 0
    Svc->>Svc: end video, stop audio, reset session state
```

Caption: the main phases of a sender session. `PsdLaunch` is consulted at every step that could bring the receiver screen forward, and it grants that at most once per connected period.

## 1. Advertisement

Before any sender can connect, `AirPlayService._startServer` has already run `nativeInit`, applied preference-driven features and called `nativeStart`. It then reads the TXT records back from native code and registers `_airplay._tcp`, plus `_raop._tcp` when `ADVERTISE_AUDIO` is on. Registration goes through `NsdServiceManager`, or through `UsbMdnsAdvertiser` when `USB_ONLY` is set. Both services use the port that `nativeStart` actually bound. The details are in [mDNS Discovery](../integrations/discovery-mdns.md).

Pairing-related advertisement is decided at this point and cannot change for a running server:

- `Prefs.REQUIRE_PIN` (default off, `restart = true`) is passed to `nativeInit`. It sets `pin_pw` in the dnssd shim so the TXT records carry `pw=true`.
- The optional PSD switch can also clear feature bit 27 ("supports legacy pairing") from the advertised features so senders skip `/pair-setup` and `/pair-verify`. Require PIN always keeps the bit. See [Legacy Pairing Feature Bit 27](../concepts/legacy-pairing-switch.md).

## 2. TCP connect

The native layer calls `onConnectionInit` for **every** TCP connection to the port. That includes port probes, a sender's `/info` fetch, and the HLS fetches made by the receiver's own player. `_conn_init` also clears a stale "stopped" sentinel in the native playback-info snapshot.

`AirPlayService.onConnectionInit` increments `_connectionCount`, logs "Sender connected" and reports `PsdLaunch.Event.CONNECTED`. `PsdLaunch` never launches on `CONNECTED`, so a bare connection never takes over the screen.

The native layer also forwards a filtered set of UxPlay log lines through `onNativeLog`. These lines include `Accepted`, `Remote:`, connection removal and `User-Agent`. They feed `PsdConnectionLog`, which writes one `psd-airplay` line per sender connection. At SETUP, `onClientModel` passes only the sender's model. The sender's device name is deliberately never passed, because names can contain student names. See [Connection Logging and Privacy](../concepts/connection-logging-and-privacy.md).

## 3. Pairing and the PIN

PIN handling is active only when `REQUIRE_PIN` is on:

1. `nativeInit` generates one random PIN for the lifetime of that server run. It stores the PIN as the `pin` plist value, offset by 10000. If random generation fails, it falls back to `1234`. Native code also installs the `check_register` and `register_client` callbacks, which keep up to 16 paired client public keys in memory, in the native callback context, so the registrations do not persist across a server restart.
2. When a sender starts PIN pairing, UxPlay calls `display_pin`. The native `_display_pin` drops the call when `require_pin` is off, because some senders trigger `pair-pin-start` even when no authentication is advertised. Otherwise it calls `AirPlayService.onDisplayPin`.
3. `onDisplayPin` ignores a repeat of the PIN it already holds. For a new PIN it stores `_lastPin`, reports `PsdLaunch.Event.PIN`, calls `pinCallback` and refreshes the notification. `MainActivity` registers `pinCallback`, which feeds `viewModel.showPin`. Setting the callback replays the current PIN, so a UI that binds late still shows it. While a PIN is pending, the foreground notification shows the PIN text instead of the generic title.
4. The PIN is cleared (`clearPin`, which sends `null` to the callback) when the sender proceeds to a stream. This happens in `onVideoSize` (mirroring) and `onAudioFormat` (audio).

The PIN is a real launch trigger. The PIN has to be visible before any stream exists, so the screen must come forward at this step.

## 4. Stream setup

After pairing, the sender SETUPs one or more channels. These are the three session modes, and the callbacks that mark each one:

| Mode | Callbacks, in order | Effect in `AirPlayService` |
| --- | --- | --- |
| Screen mirroring | `onVideoSize`, `onMirrorRunning(true)`, `onAudioFormat(usingScreen=true)`, then `onVideoData` per frame | `onVideoSize` clears the PIN. With a real size it updates aspect and resolution, calls `videoRenderer.setResolution`, and sets `mirroringActive`. `onMirrorRunning(true)` calls `videoRenderer.startSession()`, reports `MIRROR` and sets audio-only to false. `onAudioFormat` reports `AUDIO`, starts the `AudioRenderer` and sets its format. |
| Audio only (RAOP) | `onAudioFormat(usingScreen=false)`, then metadata, cover art and progress | Starts the audio renderer, sets playing, and enters audio-only mode. That activates the `MediaSession` and the media notification. See [Music Metadata and Remote Control](music-metadata-and-remote-control.md). |
| AirPlay Video (HLS) | `onVideoSessionPoll` (about 1 s before play), `onVideoPlay(url, start)`, then scrub, rate and stop | Reports `VIDEO`. It stores the URL, bumps `videoPlaySeq`, and starts `AirPlayVideoPlayer`. See [HLS Video Playback](hls-video-playback.md). |

Key points about this phase:

- Mirror frames arrive on native threads. `onVideoData` hands them straight to `VideoRenderer.feedFrame`. Raw audio is decoded natively through the audio engine and does not pass through Kotlin. Native `_video_process` drops frames whose first byte is set, which marks a packet that failed decryption. See [Rendering Pipelines](../architecture/rendering-pipelines.md).
- `_video_set_codec_and_size` rejects an H.265 stream when H.265 has not been enabled by decoder selection. The sender then has to fall back to H.264.
- `onMirrorRunning(false)` stops the renderer session, clears `mirroringActive` and flips the service to audio-only mode.
- A silent RAOP audio session often accompanies HLS video. `_updatePlaybackState` therefore ignores audio-session updates while a video playback is active.
- `videoSessionPending()` is true when `/playback-info` polls arrived within the last 3 seconds, and no playback, audio-only or mirroring is active, and polls have not been suppressed. This lets the UI show a "video starting" state before `/play`. Ending a playback sets `_videoPollSuppressed`, so lingering polls do not bounce the UI back to pending.
- Sender volume arrives in dB (-30 to 0, and -144 for mute) through `onClientVolume`. It is either applied as receiver gain or synced to the Android music stream, depending on `SYNC_CLIENT_VOLUME`.

## 5. Launch to front (`PsdLaunch`)

On the PSD district panels the receiver runs under a home screen, PSD401 Home. When a sender connects, the app's screen must come to the front so the user can see the PIN or the stream. A bare TCP connection must not do that, since port probes would steal the screen.

`PsdLaunch` is a small class with one `launched` flag and one method, `shouldLaunch(event, enabled)`. The method is `@Synchronized` because callbacks arrive on native threads.

| Event | Result |
| --- | --- |
| `CONNECTED` | Always `false`. |
| `ALL_DISCONNECTED` | Resets `launched` to `false` and returns `false`. |
| `PIN`, `MIRROR`, `VIDEO`, `AUDIO` | Returns `true`, and sets `launched`, only if `enabled` and not already `launched`. Otherwise `false`. |

`AirPlayService._launchFor(event)` passes `Prefs.LAUNCH_ON_CONNECT` as `enabled` (default on, with a toggle in settings). When the result is `true` it calls `launchMainActivity()`. That posts `startActivity` on the main looper. The intent targets `MainActivity` with `FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_REORDER_TO_FRONT`, and any exception is logged and swallowed.

Consequences of the "once per connected period" rule:

- A PIN, then the mirror it unlocks, then its audio produce **one** launch. If a user taps Home mid-session, later events (a second stream type, for example) do not pull the screen forward again.
- The rule is per connected period, not per sender. The flag is cleared only when the connection count returns to 0, so a second sender joining an active session does not trigger another launch.
- With `LAUNCH_ON_CONNECT` off, no event returns `true`, and the flag is not consumed. Turning the setting on later lets the next stream launch.

`PsdLaunchTest` pins these rules: bare connections never launch, each of PIN, MIRROR, VIDEO and AUDIO launches, a PIN-MIRROR-AUDIO sequence launches once and relaunches after `ALL_DISCONNECTED`, and a disabled setting never launches. The test runs on the JVM with no Android dependencies, since `PsdLaunch` is deliberately free of them. See [Unit Tests and CI](../testing/unit-tests-and-ci.md).

## 6. Teardown

`onConnectionDestroy` decrements `_connectionCount` (floored at 0). While other connections remain, nothing else changes, because HLS playback opens extra connections of its own. When the count reaches 0, the service runs this cleanup in order:

1. Report `ALL_DISCONNECTED` to `PsdLaunch`, which re-arms the launch.
2. End any AirPlay video playback with the message "stopped (disconnect)". This happens first because senders can drop without `POST /stop`, and the poll state must still be intact when it runs.
3. Stop the audio renderer to release output devices and save power.
4. Clear audio-only mode, poll timestamps and suppression, cover art, track info, position and duration.
5. Reset the DACP controller and sender volume. On the main thread, restore a server volume that the sender parked at zero.
6. Deactivate the media session, refresh the DACP player and update the notification.

Mirror shutdown normally arrives earlier through `onMirrorRunning(false)`, and audio teardown through `onAudioTeardown`, which only sets playing to false. `onConnectionReset(reason)` is a log-only signal. It logs the reason and passes it to `PsdConnectionLog`, and does not change session state.

A full server stop (`_shutdown`, or a restart triggered by a `restart = true` preference such as Require PIN) resets all of these flows and sets the connection count to 0, without going through `PsdLaunch`. `_lastPin` is not cleared by `_shutdown`. A restarted server generates a new PIN, which `onDisplayPin` treats as new.

## Failure and edge cases

- **Local network permission missing or native init failure**: no mDNS registration happens, so senders cannot discover the receiver. The service ends in `ERROR`.
- **PIN pairing off, but a sender asks for a PIN**: native code suppresses the callback, so no PIN UI or launch appears.
- **Activity launch blocked**: `startActivity` failures are caught and logged. The receiver keeps running, and the user has to open the app manually.
- **Orientation change**: a rotation re-advertises the display size only "from next session" and does not disturb the active one.
- **Callbacks arrive on native threads**: state that the UI reads is held in `StateFlow`s, and anything touching the volume or DACP drivers is posted to the main handler.

## Extending the flow

- To add a new trigger for bringing the screen forward, add an `Event` value to `PsdLaunch`, call `_launchFor` from the matching callback, and extend `PsdLaunchTest`.
- A new session-level signal needs a method on `RaopCallbackHandler`, a JNI method id in `android_raop_callbacks.c`, and an `AirPlayService` override.
- Advertisement or pairing settings only take effect at server start. Mark the `Prefs` entry `restart = true` so a change triggers `_restartServer`.
