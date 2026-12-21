---
type: workflow
title: HLS Video Playback and Download
description: How an AirPlay Video /play request becomes Media3 ExoPlayer playback of a URL served by the native httpd, how playback-info polling and the pending-video heuristic work, and how VideoDownloader exports the stream to an MP4 in Downloads.
tags: [hls, airplay-video, media3, exoplayer, playback-info, video-downloader, transformer, uxplay]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-57f4032c419d475f5b182cc4
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/download/VideoDownloader.kt
  - id: openwiki-source-c4bf2fdebdc657210a6c1ce5
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/AirPlayVideoPlayer.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-7f34b534370bd9ac4dbeb2d4
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/MainScreen.kt
  - id: openwiki-source-de028f5fb52286a85aadd4ac
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/viewmodel/MainViewModel.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# HLS Video Playback and Download

AirPlay Video ("send a video to the TV") differs from screen mirroring. The sender does not stream frames. It tells the receiver a URL, usually an HLS playlist, and then drives playback remotely with `/play`, `/scrub`, `/rate`, `/playback-info` and `/stop` requests. In this app the protocol is handled by the UxPlay httpd in native code. The playback itself is done on the Kotlin side by a Media3 `ExoPlayer`. The same URL can also be exported to a file by `VideoDownloader`.

Related pages: the renderer internals are in [Video and Audio Rendering](../architecture/rendering-pipelines.md), the UxPlay patch series that supports the HLS server side is in [UxPlay Patches and Upstream Sync](../operations/uxplay-patches-and-upstream-sync.md), and the native callback table is in [Native Bridge and Callbacks](../architecture/native-bridge-and-callbacks.md).

## Responsibilities

| Piece | Role |
|---|---|
| UxPlay httpd (native, patched) | Terminates the sender's HLS requests and serves playlists and segments on a local URL. It answers `/playback-info` from a cached snapshot. |
| `android_raop_callbacks.c` | Maps UxPlay's `on_video_*` hooks onto JNI calls and owns the mutex-protected playback snapshot. |
| `AirPlayService` | Receives the JNI callbacks, owns the video state flows, and wires `AirPlayVideoPlayer` and `VideoDownloader`. |
| `AirPlayVideoPlayer` | One `ExoPlayer` per `/play`. Reports a snapshot every 250 ms. |
| `VideoDownloader` | Media3 `Transformer` export of the playing URL to an MP4 published in Downloads. |
| `MainViewModel` / `MainScreen` | Poll service state, show the video screen, and offer transport, copy-URL and download controls. |

HLS is only advertised when the `ADVERTISE_VIDEO` preference is on. `AirPlayService._startServer` passes it to `NativeBridge.nativeSetHlsEnabled` before native start.

## End-to-end flow

```mermaid
sequenceDiagram
    participant S as Sender
    participant H as Native httpd and callbacks
    participant Svc as AirPlayService
    participant P as AirPlayVideoPlayer
    participant E as ExoPlayer
    S->>H: GET playback-info (about 1 s before play)
    H->>Svc: onVideoSessionPoll
    S->>H: POST play (location, start position)
    H->>H: clear ready flag, store start position
    H->>Svc: onVideoPlay(location, start)
    Svc->>P: play(location, start)
    P->>E: setMediaItem, prepare
    H->>H: hold play response up to 10 s
    loop every 250 ms and on timeline change
        P->>Svc: onPlaybackInfo(snapshot)
        Svc->>H: nativeUpdatePlaybackInfo
    end
    H-->>S: play response once ready
    S->>H: GET playback-info polls
    H-->>S: cached position, duration, rate
    S->>H: scrub, rate or stop
    H->>Svc: onVideoScrub, onVideoRate or onVideoStop
```

Caption: A `/play` creates a player, the player's 250 ms snapshots feed a native cache, and the cache answers the sender's `/playback-info` polls without calling into ExoPlayer.

### 1. Early signal: playback-info polls

`_video_acquire_playback_info` runs on the httpd thread. It fills UxPlay's `playback_info_t` from the snapshot under `playback_info_lock`. It reports `playback_buffer_empty = false`, `playback_buffer_full = true` and `playback_likely_to_keep_up = true` unconditionally, and sets `seek_duration` to the duration when it is positive. It then calls `onVideoSessionPoll` on Kotlin, because polls are the earliest sign of a video session, starting about one second before `/play`.

### 2. `/play`: from callback to ExoPlayer

1. Native `_video_play` clears `play_ready`, seeds the snapshot with the start position, duration 0, rate 0 and not ready, then calls `AirPlayService.onVideoPlay(location, startPositionSeconds)`.
2. `onVideoPlay` launches the main activity if the launch-on-connect policy allows it (`PsdLaunch.Event.VIDEO`). It publishes `location` in `videoLocation`, bumps `videoPlaySeq`, clears `_videoPollSuppressed`, resets the playback info, aspect, size and title, sets `videoPlaybackActive`, and calls `AirPlayVideoPlayer.play`. It also activates the `MediaSession` so media keys route to it.
3. `AirPlayVideoPlayer.play` posts to the main thread, tears down any previous player without reporting a stopped sentinel, builds a new `ExoPlayer`, attaches the pending surface and the client gain, sets the `MediaItem` at `startPositionSeconds * 1000` ms, and starts playing with `prepare()`. It emits a not-ready snapshot straight away and starts the 250 ms report tick.
4. `videoPlaySeq` is bumped on every `/play`, so the UI resets overlay, speed and scrub state even for back-to-back plays where `videoPlaybackActive` never goes false.

The URL points at the native httpd and is valid only while the session lives (the service comment on `_videoLocation` says so). ExoPlayer therefore connects to that httpd as an ordinary HTTP client. `_conn_init` accounts for this: it fires for every connection, including the player's own HLS fetches, so it only clears a stale "finished" sentinel and does not reset live state.

### 3. Holding the `/play` response

Self-driven senders such as macOS latch their scrubber timeline at `/play`. The native `_video_wait_ready` hook therefore blocks the `/play` response on a condition variable until a snapshot with `ready = true` arrives, for at most 10 seconds. `android_callbacks_update_playback_info` signals the condition the first time it sees `ready`. A patch in the UxPlay series (by its file name, `0007-hold-play-response-only-for-direct-urls`) limits this hold to direct URLs. See the patch table in [UxPlay Patches and Upstream Sync](../operations/uxplay-patches-and-upstream-sync.md).

`AirPlayVideoPlayer` defines `ready` so that this works:

- For VOD, `ready` means the duration is known (`duration != C.TIME_UNSET`).
- For live items (`isCurrentMediaItemLive`), `ready` means ExoPlayer is in `STATE_READY`, because there is no duration.
- It is deliberately not ExoPlayer's buffering state. Going true early would release the sender's timeline before the duration is available.

`onTimelineChanged` triggers an immediate extra report. For HLS the duration is usually established there, so the held `/play` is released without waiting for the next 250 ms tick.

### 4. The snapshot contract

`PlaybackSnapshot` carries `position` and `duration` in seconds, an effective `rate`, `ready`, `playWhenReady`, `speed`, `skipSilence` and `buffering`.

- `duration` is 0 for live or unknown, and a positive value only for VOD.
- `rate` is the playback speed only when `playWhenReady` and `STATE_READY`. Otherwise it is 0, which includes buffering.
- `duration = -1` is the "video finished" sentinel. It is emitted only by `stop()` (not when a player is recycled for a new `/play`). Native `_video_stop` writes the same sentinel itself.

In `AirPlayService`, the `onPlaybackInfo` callback always forwards position, duration, rate and ready to `NativeBridge.nativeUpdatePlaybackInfo` when a native handle exists. Only while `videoPlaybackActive` does it also update the Kotlin `VideoPlaybackInfo` flow (position, duration where positive, playing, speed, skip-silence, buffering) and the `MediaSession` state. `_updateVideoPlaybackState` pushes a new `PlaybackStateCompat` only on discontinuities: a rate change, or a position more than 1 second off the extrapolated one.

### 5. Sender control

| Native hook | Service method | Player effect |
|---|---|---|
| `on_video_scrub` | `onVideoScrub` | `scrub` seeks to the position |
| `on_video_rate` | `onVideoRate` | `setRate`: rate <= 0 pauses, otherwise sets speed (at least 0.1) and resumes |
| `on_video_stop` | `onVideoStop` | `_endVideoPlayback` |
| `on_video_playlist_remove` | answered natively | returns the current playback position |

Local controls (on-screen buttons, media keys) use separate methods that do not tell the sender. `setPlaying`, `setSpeed`, `seekBy`, `setSkipSilence` and `setScrubbing` are local only. The sender catches up on its next `/playback-info` poll. `setSpeed` differs from `setRate` in that it never resumes a paused player.

### 6. Ending

`_endVideoPlayback` is the single end path. It is idempotent (it returns if playback is not active), and it:

- sets `_videoPollSuppressed`, so lingering polls after a stop do not bounce the UI back to a pending session,
- clears `videoPlaybackActive`,
- calls `AirPlayVideoPlayer.stop()`, which releases ExoPlayer, cancels the tick and publishes the `-1` sentinel,
- deactivates the `MediaSession` unless audio-only is active.

Callers: `/stop` (`onVideoStop`), the player's own end or error (`onEnded`, for both `STATE_ENDED` and `onPlayerError`), local stop from the UI or media session, and `onConnectionDestroy` when the last connection drops. The last case matters because senders may disconnect without `POST /stop`, and it runs before the poll-state reset. Server shutdown also stops the player and resets the poll state.

Native `_video_reset` also ends playback. `RESET_TYPE_HLS_SHUTDOWN` and `RESET_TYPE_HLS_EOS` stop immediately and `HLS_SHUTDOWN` also removes HLS connections. `RESET_TYPE_HLS_CONN_CLOSED` stops only when the snapshot is `ready` and `rate <= 0`, because rate 0 also happens while buffering and a closed connection is otherwise not proof the video was abandoned.

## Pending-video detection

The first `/playback-info` polls arrive roughly a second before `/play`. The UI wants to switch to the video screen as early as possible, so `AirPlayService.videoSessionPending()` is true when all of the following hold:

- no video playback is active,
- not in audio-only mode and mirroring is not active,
- polls are not suppressed after a stop,
- the last `onVideoSessionPoll` was less than `VIDEO_POLL_PENDING_TIMEOUT_MS` (3 seconds) ago.

`MainViewModel.updateFromService` copies this into `videoSessionPending`, and `MainScreen` treats `videoPlaybackActive || videoSessionPending` as the video screen. That screen hides the system bars and hosts a `VideoSurfaceView` bound to `AirPlayVideoPlayer` (through the service's `setVideoPlaybackSurface` / `clearVideoPlaybackSurface`). `_lastVideoPollAt` and `_videoPollSuppressed` are reset on server shutdown and when the last connection goes away. The surface is held as `pendingSurface` in the player, so it works whether it arrives before or after `play()`.

## VideoDownloader

`VideoDownloader` exports the current video URL to an MP4 through Media3 `Transformer`. The UI offers it only when a duration is known (`showDownload = durationMs > 0`, so VOD and not live). The toolbar button toggles between `AirPlayService.downloadVideo()` and `VideoDownloader.cancel()` depending on whether progress is non-null.

- **Source.** `downloadVideo()` starts the export from the same `videoLocation` that ExoPlayer is playing, so the native httpd and the sender session must still be alive.
- **Threading.** `Transformer` needs a looper thread, so `start`, `cancel` and the 500 ms progress tick run on the main handler. Only one export runs at a time: `start` returns if a transformer exists.
- **Progress.** `progress` is a `StateFlow<Int?>`: `null` is idle, `-1` is unknown, and 0 to 100 is percent. `MainViewModel` mirrors it, and the toolbar shows a spinner for `-1` and a determinate indicator otherwise.
- **Temp file.** The export writes `video_download.mp4` in `cacheDir`. A failed or cancelled export deletes it.
- **Publishing.** On completion the downloader resets, then copies the file on a background thread as `AirPlay_<yyyyMMdd_HHmmss>.mp4`. On Android Q and above it inserts into `MediaStore.Downloads` with `RELATIVE_PATH = Downloads` and `IS_PENDING` held at 1 while the bytes are copied, then flips it to 0. Before Q it copies to the app-specific external Downloads directory and runs `MediaScannerConnection`. It always deletes the temp file, and shows a toast with the saved path or a failure message (`download_saved` or `download_failed`).

## Live playlist refresh patch

The seed UxPlay patch `0003-refresh-live-media-playlists-on-demand` belongs to the HLS server side. Its body is excluded from this wiki by `.openwikiignore`, so its details were not read. By its name it makes the native httpd refresh live media playlists when the player requests them, rather than serving a stale copy. That would be the reason a live item can keep advancing for ExoPlayer, which reports `ready` from `STATE_READY` and duration 0 for live. Read the patch before changing playlist handling, and note that patches apply in order, so `0001` and `0002` (playlist crash and use-after-free fixes) must still apply first.

## Invariants and failure modes

- ExoPlayer is touched only on the main thread. Native threads read the pushed snapshot and never call into the player.
- Recycling the player for a new `/play` must not publish the `-1` sentinel, or the sender, which polls right after `/play`, would conclude the video finished.
- `ready` must not go true before the VOD duration is known, otherwise macOS-style senders latch a zero-length timeline. The 10 second timeout in `_video_wait_ready` bounds the cost when it never does.
- Because playback errors call `onEnded`, a failed HLS fetch ends the session instead of leaving a stuck video screen.
- Downloads depend on the session URL. Once the session ends or the server restarts, the URL is invalid.
- `videoSessionPending` is a time-based heuristic, so a sender that stops polling expires the pending screen after 3 seconds.

## Where to change things

- Player behavior and snapshot semantics: `AirPlayVideoPlayer.kt`. Keep `ready` and `duration` semantics in line with `_video_wait_ready` and `_video_stop` in `android_raop_callbacks.c`.
- Session state, pending detection and the end path: `AirPlayService.kt` (`onVideoPlay`, `videoSessionPending`, `_endVideoPlayback`).
- Server-side HLS handling: the UxPlay patch series, not the submodule. A signature change in the `raop_callbacks_t` video hooks needs the patch and the bridge to change together.
- Export behavior and output location: `VideoDownloader.kt`.

The repository's unit tests do not cover this flow (the only video-related test source is `PsdConnectionLogTest`). Verify changes on a device with a real sender, ideally one VOD and one live HLS source, and a macOS sender for the `/play` hold behavior.
