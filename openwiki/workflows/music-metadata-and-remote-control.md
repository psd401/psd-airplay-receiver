---
type: workflow
title: Music Metadata and DACP Remote Control
description: How AirPlay music metadata (DMAP) and cover art become the Android media notification, MediaSession and in-app media3 player, how transport commands flow back to the sender over DACP, and how receiver and sender volume are kept in sync.
tags: [dmap, dacp, metadata, cover-art, mediasession, media3, volume, airplay-audio]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-629e726e737ee8c90d5be112
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/audio/DacpController.kt
  - id: openwiki-source-a3f6954ab9b1aed4a3014d04
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/audio/DacpPlayer.kt
  - id: openwiki-source-53584f844888036bea78b0a9
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/audio/DmapParser.kt
  - id: openwiki-source-819c7681468137f8f901cb6d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/audio/TrackInfo.kt
  - id: openwiki-source-f87adb6b3ed37b8095508e2a
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/audio/VolumeBroadcast.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-bed71acb4195490f495763d7
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/gestures/GestureStates.kt
  - id: openwiki-source-7f34b534370bd9ac4dbeb2d4
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/MainScreen.kt
  - id: openwiki-source-de028f5fb52286a85aadd4ac
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/viewmodel/MainViewModel.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Music Metadata and DACP Remote Control

When a phone or computer streams music (audio-only RAOP) to the receiver, the sender pushes track metadata, cover art and progress to the app. Transport and volume actions made on the receiver go back to the sender over DACP. `AirPlayService` coordinates both directions. The helpers live in `app/src/main/kotlin/io/github/jqssun/airplay/audio/`. For the service itself see [AirPlayService Lifecycle and State](../architecture/airplay-service-lifecycle.md). For the decode and playback side see [Native Audio Engine](../architecture/native-audio-engine.md).

## Components

| Piece | Role |
| --- | --- |
| `DmapParser` | Decodes DMAP binary TLV metadata into a tag-to-value map. |
| `TrackInfo` | Immutable title, artist, album, genre, duration and cover `Bitmap`, built from a DMAP map. |
| `DacpController` | Resolves the sender's DACP endpoint through mDNS and sends HTTP GET commands. |
| `DacpPlayer` | A media3 `SimpleBasePlayer` that presents the sender's session to media3 UI and routes its commands to `DacpController`. |
| `VolumeBroadcast` | String constants for Android's `VOLUME_CHANGED_ACTION` broadcast and its extras. |
| `AirPlayService` | Owns the state, the `MediaSessionCompat`, the notification, the receivers and the volume logic. |

## Inbound: metadata, cover art, progress

The native RAOP layer calls back into Kotlin through JNI (`_audio_set_metadata`, `_audio_set_coverart`, `_audio_remote_control_id` in `android_raop_callbacks.c`). The metadata and cover-art callbacks are dropped when the buffer is empty. The calls land in the `RaopCallbackHandler` methods that `AirPlayService` implements. See [Native Bridge and Callbacks](../architecture/native-bridge-and-callbacks.md).

```mermaid
sequenceDiagram
    participant S as Sender
    participant N as Native RAOP
    participant A as AirPlayService
    participant M as MediaSession and notification
    participant P as DacpPlayer
    S->>N: DMAP metadata, cover art, progress, DACP ids
    N->>A: onMetadata, onCoverArt, onProgress, onDacpId
    A->>A: DmapParser.parse, TrackInfo.fromDmap
    A->>M: setMetadata, setPlaybackState, notify
    A->>P: refresh on main looper
    A->>A: DacpController.update resolves endpoint
```

Caption: inbound path from sender data to the notification, session and in-app player.

- **Metadata.** `onMetadata` runs `DmapParser.parse`, then `TrackInfo.fromDmap`, passing the current cover bitmap so a metadata update does not erase the art. It publishes the new `TrackInfo`, adopts `durationMs` when it is positive, and refreshes the `MediaSession` metadata and `DacpPlayer`.
- **Cover art.** `onCoverArt` decodes the bytes with `BitmapFactory`. An undecodable image is ignored. Otherwise the service keeps the raw bytes in `_coverArtBytes` (used by `DacpPlayer` as artwork data) and copies the bitmap into `TrackInfo`.
- **Progress.** `onProgress` receives RTP-style start, current and end timestamps. It converts them to milliseconds at a fixed 44.1 kHz and ignores updates with a non-positive duration, because pause and resume produce degenerate values. A valid update resets the extrapolation base and marks the stream as playing. `currentPositionMs()` extrapolates from that base with `SystemClock.elapsedRealtime()` and clamps to the duration. When paused, it returns the frozen position.
- **DACP ids.** `onDacpId(dacpId, activeRemote)` passes the sender identity to `DacpController.update`.

### DMAP parsing

`DmapParser.parse` reads big-endian records of a 4-byte ASCII tag, a 4-byte length and a payload.

- Tags `mlit`, `mcon` and `mlcl` are containers and are parsed recursively into nested maps.
- A fixed set of tags (`astm`, `astn`, `miid`, `mper` and others) is read as a big-endian integer into a `Long`.
- Every other tag is decoded as a UTF-8 string.
- Parsing stops, keeping what it has, when fewer than 8 bytes remain or a declared length is negative or exceeds the remaining bytes. A truncated or malformed block therefore yields a partial map rather than an exception.
- A repeated tag overwrites the earlier value.

`TrackInfo.fromDmap` first flattens nested maps, since senders often wrap fields in an `mlit` container. It then reads `minm` (title), `asar` (artist), `asal` (album), `asgn` (genre) and `astm` (duration). Missing or wrongly typed fields become empty strings or 0.

## Presentation

There are three consumers of the same state, all kept consistent by `AirPlayService`.

1. **`MediaSessionCompat` ("AirPlay").** `_updateMediaMetadata` writes title, artist, album, duration and album art. `_updatePlaybackState` writes `PLAYING` or `PAUSED` plus position, with actions for play, pause, play/pause, next and previous. It returns early while HLS video playback is active, so the sender's silent audio session cannot overwrite video session state (see [HLS Video Playback](hls-video-playback.md)). The session is activated when the service enters audio-only mode and deactivated when audio-only mode ends, the last connection drops or the server stops.
2. **Foreground notification.** `_buildMediaNotification` shows a media-style notification (title, artist, album, large cover icon, Prev, Pause and Next actions) only when the service is audio-only and a title exists. Otherwise it shows the generic or PIN text. The three buttons are broadcast `PendingIntent`s for `ACTION_PLAY_PAUSE`, `ACTION_NEXT` and `ACTION_PREV`. A package-scoped, non-exported receiver handles them. Notification updates are skipped unless the server state is `RUNNING`.
3. **In-app now-playing UI.** `MainViewModel.dacpPlayer` exposes the `DacpPlayer`. `MainScreen` uses it for the mini controller, position and duration text, progress slider and the previous, play/pause and next buttons. The title, artist, album and cover art are rendered from the `trackInfo` flow.

### `DacpPlayer`

`DacpPlayer` is a media3 `SimpleBasePlayer` on the main looper. It holds no playback state. It calls a `snapshot()` lambda for the track, artwork bytes, duration, play flag and an `active` flag, and the service calls `refresh()` (through `_mainHandler.post`) whenever any of those change. `refresh()` must run on the constructor looper.

- When `active` is false, which means not audio-only or no connections, the state exposes an empty command set.
- Otherwise it advertises play/pause, next, previous and metadata commands. The playlist is three items (`previous`, `current` and `next`) with the current one at index 1. That keeps next and previous enabled in the UI without knowing the sender's real queue. The current item is not seekable, and its duration is unset when unknown.
- `setMaxSeekToPreviousPositionMs(Long.MAX_VALUE)` makes "previous" always mean the previous item and never restart the current one.
- `handleSetPlayWhenReady` sends DACP `play` or `pause` and, when that future succeeds, updates the service's local playing flag. `handleSeek` maps next and previous seek commands to `nextItem` and `prevItem`. Any other seek is a no-op, because the player is not seekable.

## Outbound: DACP remote control

```mermaid
flowchart TD
    A["onDacpId dacpId and activeRemote"] --> B["DacpController.update"]
    B --> C["NSD resolve _dacp._tcp service iTunes_Ctrl_dacpId"]
    C -->|resolved| D["store host and port, ready is true"]
    C -->|failed| E["log warning, stay not ready"]
    D --> F["command call, for example play"]
    F --> G["single-thread executor sends GET with Active-Remote header"]
    G --> H["future succeeds on HTTP 2xx, otherwise fails"]
    X["connection count reaches 0"] --> R["DacpController.reset clears ids and endpoint"]
```

Caption: how a sender's DACP identity becomes a usable control endpoint, and when it is cleared.

`DacpController` works in two stages.

1. **Resolve.** `update` stores `dacpId` and `activeRemote`, then asks `NsdManager` to resolve the service `iTunes_Ctrl_<dacpId>` of type `_dacp._tcp`. On success it stores the host and port. A failure or exception is only logged, and the controller stays not ready. There is no retry until the next `update`. Discovery for the receiver's own advertisement is separate, see [Discovery (mDNS)](../integrations/discovery-mdns.md).
2. **Send.** `ready` is true only when both a host and an `activeRemote` are set. Commands are HTTP GET requests to `http://host:port/ctrl-int/1/<command>`, with `Active-Remote` and `Host` headers and 2 second connect and read timeouts. They run on a single-thread executor. Each returns a Guava `ListenableFuture<Unit>` that completes on any 2xx response and fails with `IOException` otherwise. Calling a command while not ready fails the future immediately, without a network call. The response body is drained and discarded.

The supported commands are `play`, `pause`, `nextitem`, `previtem`, `volumeup`, `volumedown`, `beginff`, `beginrew` and `playresume`.

Callers include:

- the `MediaSession` callback, which handles `onPlay`, `onPause`, `onSkipToNext` and `onSkipToPrevious`;
- the notification receiver;
- `togglePlayPause`;
- `DacpPlayer`;
- `MainViewModel.audioScanBegin(forward)`, which sends `beginff` or `beginrew`, and `audioScanEnd`, which sends `playresume`. These are wired to the hold-to-scan rewind and fast-forward buttons on the now-playing screen.

When video playback is active, the session callbacks route play, pause, stop and seek to the HLS video player instead and do not send DACP for next and previous.

Local state is updated optimistically. `onPlay` and `onPause` call `_setPlaying` before sending the DACP command. `_setPlaying` freezes or resumes position extrapolation. The next `onProgress` from the sender then corrects it. `onAudioTeardown` also marks playback as paused.

## Volume

Two directions of volume are handled, with `VolumeBroadcast` constants identifying Android's `android.media.VOLUME_CHANGED_ACTION` intent (stream type, new value and previous value extras). `GestureStates` also registers for it to refresh its on-screen volume indicator.

**Sender to receiver.** The native layer reports the sender's volume as dB through `onClientVolume`. The service maps it linearly: -144 dB is mute, -30 dB is 0 and 0 dB is 1. It stores the result in `_clientVol`. The native layer can also query the value to report through `onClientVolumeQuery`.

What happens next depends on the `SYNC_CLIENT_VOLUME` preference:

- **Off.** The sender's volume becomes a software gain, `10^(dB/20)`, applied to both `audioRenderer` and `airPlayVideoPlayer`. The system stream volume is untouched.
- **On.** The software gain is fixed at 1. The Android `STREAM_MUSIC` index is set to match the sender's fraction. If the sender goes to the minimum, the service remembers the pre-zero index in `_serverPreZeroIdx` and restores it when the last sender disconnects. The code notes that senders park volume at -30 as the route closes. Each service-initiated change increments `_pendingServerVolEchoes`, so the resulting broadcast is not treated as a user change.

**Receiver to sender.** The service's `volumeReceiver` is registered as not exported. It reacts only to `STREAM_MUSIC` broadcasts where the new and previous indexes are valid and different. It ignores the change if a pending echo is outstanding, if sync is off or if there are no connections. Otherwise it converts the new index to a fraction and calls `_driveClientVol`. The setter `setClientVolume` writes the system volume when sync is on and drives the sender directly when it is off.

`_driveClientVol` has no absolute DACP volume command, so it steps. Each step sends `volumeup` or `volumedown`, then waits for the sender's next `onClientVolume` to re-evaluate. The drive ends when:

- the sender is within `CLIENT_VOL_EPS` (0.033) of the target;
- the direction would reverse;
- 32 steps (`CLIENT_VOL_MAX_STEPS`) have been sent;
- no response arrives within 800 ms (`CLIENT_VOL_TIMEOUT_MS`).

If the sender's volume is not yet known, the first step uses the direction hint from the broadcast.

## Lifecycle and reset

- `onCreate` constructs `DacpController`, `DacpPlayer`, the `MediaSession`, and both receivers. All are registered `RECEIVER_NOT_EXPORTED`.
- `_setAudioOnly(true)` activates the session. It is entered from `onAudioFormat` for non-screen audio. `onMirrorRunning` toggles it as well. Leaving audio-only for mirroring clears cover art, track info, position and duration, and deactivates the session.
- When the last connection is destroyed, the service clears track info, cover art, position and duration. It also calls `dacpController.reset()` (which forgets the id, remote and endpoint), forgets the sender volume, ends any volume drive, restores the pre-zero server volume, deactivates the session and refreshes the notification and `DacpPlayer`. A new connection must supply a fresh `onDacpId`.
- `stopServer` clears the same state and marks the session inactive. `onDestroy` releases `DacpPlayer`, unregisters both receivers, calls `DacpController.release()` (which also shuts down its executor) and releases the session.

## Invariants and failure behavior

- Control is best effort. Controls are inert (futures fail, no UI change) until the DACP endpoint resolves, and a failed resolve is not retried.
- `DacpController` is single-threaded for HTTP. UI-side state in `DacpPlayer` is only touched on the main looper, so state changes from native callback threads must go through `_refreshDacpPlayer`.
- `DacpPlayer` is only meaningful for audio. When mirroring or idle, `active` is false and the media3 UI sees no commands.
- `TrackInfo` carries only the fields listed above. Genre is parsed but not shown in the notification or session.

## Extension points and testing

- To show more DMAP fields, add the tag to `DmapParser` (as an integer tag if numeric), map it in `TrackInfo.fromDmap`, and then surface it in `_updateMediaMetadata` and `DacpPlayer.getState`.
- To expose a new DACP command, add a `_send("/ctrl-int/1/...")` method to `DacpController` and call it from the session callback, notification receiver or UI.
- The repository has no dedicated unit tests for `DmapParser`, `TrackInfo`, `DacpController` or `DacpPlayer`. `DmapParser` and `TrackInfo.fromDmap` are plain functions and are the easiest to cover. See [Unit Tests and CI](../testing/unit-tests-and-ci.md) for the existing test setup.
