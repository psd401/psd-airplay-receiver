---
type: architecture component
title: Video and Audio Rendering
description: How the Kotlin renderer package turns AirPlay streams into pixels and sound. It covers the mirroring path (DecoderSelector, MediaCodec, VideoPipeline and EglCore onto a persistent surface), the Media3 ExoPlayer path for HLS/video playback, and the thin AudioRenderer wrapper over the native audio engine.
tags: [video, audio, mediacodec, egl, opengl, media3, exoplayer, hls, renderer, mirroring]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-b9d80ded0f6db2c10341bd6f
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/Display.kt
  - id: openwiki-source-c4bf2fdebdc657210a6c1ce5
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/AirPlayVideoPlayer.kt
  - id: openwiki-source-5d211fa9dac73e2db44af920
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/AudioConfig.kt
  - id: openwiki-source-61a8520244d4af1ff917b6e9
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/AudioRenderer.kt
  - id: openwiki-source-47a45bd5be2e58bb35f9d899
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/DecoderSelector.kt
  - id: openwiki-source-d7661926b1c0f95c9f61d417
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/EglCore.kt
  - id: openwiki-source-b935486d65bed423b37d5b30
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/VideoPipeline.kt
  - id: openwiki-source-aed646b677e77dabad13c72b
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/VideoRenderer.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-b6c23cb5ec00d06d849aeb57
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/VideoSurfaceView.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Video and Audio Rendering

The `renderer` package (plus `Display.kt`) holds the Kotlin side of everything the receiver shows or plays. Three independent renderers live there, all owned by `AirPlayService` as long-lived fields:

| Renderer | Handles | Backend |
|---|---|---|
| `VideoRenderer` (+ `DecoderSelector`, `VideoPipeline`, `EglCore`) | Screen mirroring: raw H.264/H.265 Annex-B frames pushed from native threads | `MediaCodec` into an app-owned `SurfaceTexture`, then a GL blit to the display surface |
| `AirPlayVideoPlayer` | AirPlay Video (URL based playback, mostly HLS) | Media3 `ExoPlayer` rendering directly to the display surface |
| `AudioRenderer` | Mirroring audio and music streaming | Control wrapper only. Decoding and playout are in the native engine |

The service wiring (when these are created, started and torn down) is described in [AirPlay Service Lifecycle](airplay-service-lifecycle.md). The native callbacks that feed them are in [Native Bridge and Callbacks](native-bridge-and-callbacks.md). The native audio path is in [Native Audio Engine](native-audio-engine.md). The user-facing end of the HLS flow is in [HLS Video Playback](../workflows/hls-video-playback.md). The shared Compose surface host is part of the [UI layer](ui-layer.md).

## Mirroring video pipeline

### Control flow

```mermaid
flowchart TD
    N["Native RAOP thread: onVideoData"] --> F["VideoRenderer.feedFrame"]
    F --> K{"codec running and same codec type?"}
    K -- no --> KF{"frame is keyframe?"}
    KF -- no --> DROP["drop frame, stop stale codec"]
    KF -- yes --> SC["startCodec: selected decoder, config ladder, software fallback"]
    K -- yes --> Q["queue input buffer, PTS = ntpTime in us"]
    SC --> Q
    Q --> D["drainOutput: releaseOutputBuffer"]
    D --> ST["SurfaceTexture owned by VideoPipeline"]
    ST --> GL["GL thread: updateTexImage, draw OES quad"]
    GL --> W["EGL window surface of current display Surface"]
```

Caption: A mirroring frame goes from the native callback through MediaCodec and the pipeline's GL thread onto whatever display surface is currently attached.

`AirPlayService.onVideoData` (called on native threads) forwards each frame to `VideoRenderer.feedFrame(data, ntpTimeNs, isH265)`. All public `VideoRenderer` methods share one `lock`, so frame feeding, surface changes, resolution changes and session stop are serialized.

Key behaviours in `feedFrame`:

- Frames are ignored until a resolution is set (`setResolution`), though stats are still updated.
- A codec is started lazily. If no codec exists, or the stream switched between H.264 and H.265, the frame must contain a keyframe NAL (IDR/SPS for H.264, IRAP/VPS/SPS types for H.265, found by scanning for 4-byte start codes). A non-keyframe in that state is dropped, and any stale codec is stopped, because a stale reference frame would decode to corruption.
- Any exception in feed or drain stops the codec (`Codec error, resetting`). Decoding then restarts at the next keyframe.
- The input buffer is acquired with `dequeueInputBuffer(20 ms)`, retried 10 times, or 50 times until the first frame has been queued. Between retries the output is drained. If the queue stays full the frame is dropped and `droppedFrames` increments.
- The sample PTS passed to the codec is the NTP time in microseconds (`ntpTimeNs / 1000`).

### Output scheduling

`drainOutput` releases each decoded buffer to the surface. With `scheduledOutputBufferRelease` on (the default), the first output PTS and `System.nanoTime()` become an anchor pair. Each later frame is released at `wallBase + (pts - ptsBase)`, so MediaCodec presents it on a VSYNC that matches the sender's NTP timeline. With it off, frames are released immediately (`releaseOutputBuffer(idx, true)`). The anchors reset whenever the codec stops.

### Session and resolution lifecycle

- `selectDecoders(w, h, fps, h265)` runs at server start. It picks an AVC decoder and, unless H.265 is explicitly disabled, an HEVC decoder. Its return value says whether H.265 is usable, and the service passes that to native via `nativeSetH265Enabled`. The preference is tri-state (`Prefs.forced` yields true, false or null for auto).
- `maxResolution()` returns the minimum of the selected decoders' supported width and height, falling back to 1920x1080 if capabilities are unavailable. `AirPlayService._displaySize` clamps the advertised mirroring size to it, because strict decoders black-screen past their limits. The size is then only an upper bound for senders. Explicit portrait or landscape modes skip the clamp.
- `setResolution(w, h)` is called both at start and from `onVideoSize` when the sender announces its real size. A changed size updates the pipeline buffer size and stops the codec, so the next keyframe restarts it at the new size.
- `startSession()` (on `onMirrorRunning(true)`) only resets statistics. `stopSession()` stops the codec. The pipeline itself persists across mirror sessions and is only torn down by `release()` during server shutdown.
- `Display.kt` exposes `Context.realDisplaySize()`, the physical panel mode size (falling back to display metrics). The service uses it, rotated to the requested orientation, to compute the default advertised resolution.

### Decoder selection (`DecoderSelector`)

`DecoderSelector` is adapted from moonlight-android's `MediaCodecHelper` and encodes a large amount of device-specific knowledge.

- **Candidate list.** Only non-encoder, non-alias decoders from `REGULAR_CODECS` that support the MIME and are not blacklisted. The blacklist drops pure software decoders on API 29+ (except on emulators such as `ranchu`/`cheets`/Android-x86), `omx.google`/`AVCDecoder` and old `OMX.ffmpeg` on real devices, known-crashy software HEVC decoders, and Qualcomm HEVC on Adreno below 400. The Adreno generation comes from the GL renderer string, read lazily with a throwaway `EglCore`.
- **AVC choice.** `avc()` prefers a decoder with High profile that supports `FEATURE_LowLatency` (API 30+), then any High-profile decoder, then the first candidate.
- **HEVC choice.** `hevc()` picks a probably-safe decoder, then requires it to be "whitelisted": hardware accelerated, a media performance class of 31 or higher, low-latency capable, or a known vendor prefix such as `omx.exynos`, `c2.`, Qualcomm on Adreno 400+, or Amlogic/Realtek/MediaTek in specific conditions. If not whitelisted, HEVC is still used only when the AVC decoder cannot meet the requested size and rate but the HEVC decoder can, judged by performance points on API 29+ or achievable frame rates. `force = true` (user forces H.265) bypasses the checks.
- **Software fallback.** `software(mime, w, h)` finds a software-only decoder that supports the size, including portrait sizes that some decoders report only as landscape.
- **Low-latency ladder.** `lowLatencyOptions(format, info, mime, tryNum)` mutates the `MediaFormat` with progressively fewer risky keys per attempt (`low-latency`, `vdec-lowlatency`, operating-rate or priority, then Qualcomm or HiSilicon/Exynos/Amlogic vendor keys). It returns whether more attempts remain. It returns `true` early if the codec advertises native `FEATURE_LowLatency`, so the vendor keys are skipped. `maxOperatingRate` (from a preference) overrides the operating-rate default.
- `adaptive()` reports adaptive-playback support, except for `omx.intel` and `omx.mtk`.

### Codec start sequence (`VideoRenderer.startCodec`)

1. `pipeline.start()` and `setVideoSize` so the pipeline's input `Surface` exists.
2. `_startWithLadder` builds a `MediaFormat` (frame rate from `maxFps`, max size for adaptive decoders, a max input size of at least 1 MiB, forced BT.709 limited-range SDR when `enforceSdr`, `KEY_ALLOW_FRAME_DROP` on API 29+ per `keyAllowFrameDrop`). It then configures the codec directly onto the pipeline's input surface. On failure it retries with the next ladder step until `lowLatencyOptions` reports none remain.
3. If the hardware decoder still fails, it switches to `selector.software(...)` and repeats the ladder. If none exists, the original exception propagates and `feedFrame` resets the codec.
4. `codecName` records the label such as `H.264 (c2.qti.avc.decoder)`.

### Persistent surface and EGL (`VideoPipeline`, `EglCore`)

The decoder never renders to the UI surface. Instead `VideoPipeline` owns a `SurfaceTexture` bound to an external OES texture, plus a dedicated `VideoPipeline` GL thread. Decoding therefore survives display surface changes such as fullscreen toggles or Compose recreating the `SurfaceView`, with no codec restart.

- `EglCore` creates an EGL display, an RGB888 ES 2 config that supports window and pbuffer surfaces, a context, and a 1x1 pbuffer that keeps a context current when no window exists. It is `AutoCloseable` and also serves the short-lived GL-renderer probe in `DecoderSelector`.
- `start()` spawns the GL thread and blocks until the `inputSurface` (the `Surface` wrapping the `SurfaceTexture`) is ready. If GL init fails, `running` is cleared and the waiter is woken, so `startCodec` returns without an input surface rather than hanging.
- The loop waits on the lock for either `frameAvailable` (set by the `SurfaceTexture` frame listener) or a pending display change. Display changes are applied by `_bindDisplay`, which destroys the old EGL window surface and creates one for the new `Surface` if it is valid. If a frame was already rendered, it immediately repaints it, because an idle sender sends no new frames and the new surface would stay black.
- `_consumeAndDraw` calls `updateTexImage` and draws a full-screen triangle strip with a trivial `samplerExternalOES` shader that applies the texture transform matrix. With no display attached it still consumes the frame, so the decoder's output queue never stalls.
- `VideoRenderer.setSurface/clearSurface` forward to `setDisplaySurface`. `clearSurface` is ignored unless the passed surface is the current one, so a late destroy callback cannot detach a newer surface.
- The host Compose component is `VideoSurfaceView`, which calls the available/destroyed callbacks from `SurfaceHolder.Callback` and is shared with the AirPlay Video player.

### Statistics and benchmarking

`VideoRenderer` exposes volatile `fps`, `bitrateBps`, `frameCount`, `codecName`, `droppedFrames` and `framePacingJitterUs`. They are refreshed once per second as frames arrive. Jitter is the standard deviation of the last 120 output frame intervals. With `benchmarkLog` on, a `BENCHMARK` log line is emitted each second and forwarded to the in-app log via `benchmarkLogCallback`. The service reads these fields for its debug state.

### Configuration points

`AirPlayService._startServer` copies preferences into the renderer before native start: `ENFORCE_SDR`, `KEY_ALLOW_FRAME_DROP`, `OPERATING_RATE` (into `selector.maxOperatingRate`), `BENCHMARK_LOG`, `SCHEDULED_OUTPUT_BUFFER_RELEASE`, `MAX_FPS` and the tri-state `H265`. Preferences flagged `restart` trigger a debounced server restart, so these take effect on the next start rather than live.

## AirPlay Video (HLS) playback with Media3

`AirPlayVideoPlayer` wraps a Media3 `ExoPlayer` (the build includes `media3-exoplayer` and `media3-exoplayer-hls`) for AirPlay Video, where the sender hands the receiver a URL, typically an HLS playlist, and then controls playback remotely. The sender-facing protocol is handled in native code. See [HLS Video Playback](../workflows/hls-video-playback.md).

```mermaid
sequenceDiagram
    participant Nat as Native RAOP and HLS
    participant Svc as AirPlayService
    participant Pl as AirPlayVideoPlayer
    participant Exo as ExoPlayer
    Nat->>Svc: onVideoPlay(location, start)
    Svc->>Pl: play(location, start)
    Pl->>Exo: build, setMediaItem, prepare
    loop every 250 ms and on timeline change
        Pl->>Svc: onPlaybackInfo(snapshot)
        Svc->>Nat: nativeUpdatePlaybackInfo(position, duration, rate, ready)
    end
    Nat->>Svc: onVideoScrub or onVideoRate
    Svc->>Pl: scrub or setRate
    Exo-->>Pl: ended or error
    Pl->>Svc: onEnded
    Svc->>Pl: stop, reports duration -1 sentinel
```

Caption: The sender's `/play` becomes an ExoPlayer instance. A 250 ms snapshot loop feeds playback state back to native code, which answers the sender's `/playback-info` polls.

Design points:

- **Threading.** Every public method posts to the main-thread `Handler`, because ExoPlayer must be used on one thread. Native code never calls ExoPlayer directly. It only reads the snapshot pushed via `onPlaybackInfo`.
- **Player per play request.** `play()` tears down any existing player without reporting "stopped" (senders poll right after `/play`, so a stopped sentinel would end the session), builds a new `ExoPlayer`, attaches the pending surface, applies `clientGain` as volume, sets the start position, and begins a 250 ms report tick. It immediately emits a not-ready snapshot.
- **Surface handling.** `pendingSurface` is remembered so a surface that arrives before or after the player is created is attached either way. `clearSurface` is a no-op if a newer surface has replaced it. The surface comes from the same `VideoSurfaceView` used for mirroring.
- **The snapshot** (`PlaybackSnapshot`) carries position, duration (0 for live or unknown), effective `rate` (0 unless `playWhenReady` and `STATE_READY`, otherwise the playback speed), `ready`, `playWhenReady`, `speed`, `skipSilence` and `buffering`. Native uses the effective rate and `ready`. The overlay UI uses `playWhenReady`, `speed`, `skipSilence` and `buffering`.
- **`ready` semantics.** For VOD it means the duration is known. For live it means `STATE_READY`. It is deliberately not ExoPlayer's buffering state, because the sender holds its timeline and the `/play` request until this turns true. `onTimelineChanged` triggers an extra report so HLS duration discovery releases that hold promptly.
- **Ending.** `onPlayerError` and `STATE_ENDED` both invoke `onEnded`, which the service routes to `_endVideoPlayback`. `stop()` releases the player, cancels the tick, and publishes a sentinel snapshot with `duration = -1`, which the native playback-info handler treats as "video finished".
- **Remote versus local control.** `setRate` (sender driven) pauses on rate 0 and otherwise sets speed (minimum 0.1) and resumes. `setSpeed` (local UI) changes speed without resuming a paused player. `setPlaying`, `seekBy`, `scrub`, `setScrubbing` (Media3 scrubbing mode to coalesce drag seeks) and `setSkipSilence` are driven by the on-screen controls or media keys through the service.
- **Volume.** `setClientGain` sets the ExoPlayer volume. `AirPlayService._setClientGain` applies one gain value to both this player and `AudioRenderer`, so the sender-volume handling covers both paths.
- **Teardown.** `onConnectionDestroy` with no remaining connections, and server shutdown, end video playback. This matters because clients may drop without sending a stop.

## Audio rendering (`AudioRenderer`)

`AudioRenderer` is deliberately thin. It holds the native server handle and forwards to `NativeBridge.nativeServerAudio*` calls. All decoding, jitter buffering and Oboe output happen in C++ ([Native Audio Engine](native-audio-engine.md)).

- **Attach and detach.** `attachEngine(handle)` is called right after `nativeInit` succeeds. It stores the handle, pushes the current `AudioConfig` and re-applies the client gain. `detachEngine()` zeros the handle and clears `codecLabel`. After that, all calls are no-ops, which makes shutdown and failed-start paths safe. The engine itself is freed when the native server is destroyed.
- **Start and stop.** `start()` is called from `onAudioFormat` and opens playout. It is idempotent natively. `stop()` is called when the last sender disconnects. It releases the Oboe stream and audio device while idle, but the engine stays alive.
- **Format.** `setFormat(ct, spf)` maps compression type codes (`CT_ALAC = 2`, `CT_AAC_LC = 4`, `CT_AAC_ELD = 8`) to the `codecLabel` shown in the UI and forwards the type and samples-per-frame to native.
- **Configuration.** `AudioConfig` mirrors the native config struct: fixed cushion in ms (0 selects the adaptive tuner), percentile, Oboe buffer frames (0 selects auto), forced software ALAC or AAC, realtime priority, low latency, and benchmark logging. The service observes the audio preferences via `audioConfigFlow()`, debounces them and calls `updateConfig`, so audio tuning applies live. Video settings, by contrast, are read once at server start. Defaults in `AudioConfig` must match the preference defaults.
- **Client gain.** `setClientGain` pushes a linear gain into the native output stage. It is unity when the sender's volume is synced to the receiver's device volume.
- **Debug readout.** `audioDebug()` fills a 64-byte direct little-endian buffer from native and decodes it by position. The field order and widths must match the native packed `AudioDebugData` (38 bytes) exactly, so any change to that struct needs a matching change in this method.

## Invariants and failure modes

- The decoder must only be fed starting at a keyframe, and any codec or size change forces a restart that waits for one.
- Surface changes must never touch the codec. Only `VideoPipeline` rebinds EGL surfaces, on its own thread.
- Dropping input frames desynchronises the decoder until the next keyframe, and a sender typically sends one only on (re)connect, so the first-frame retry budget is larger.
- Hardware decoder rejection is expected on some devices. The ladder and the software fallback exist for that, and the HEVC whitelist keeps it from being used on decoders known to misbehave.
- ExoPlayer is single-threaded behind the main `Handler`. `AudioRenderer` is `@Synchronized` around the native handle.

## Extending

- To support a new device quirk, edit the lists in `DecoderSelector` (`blacklist`, `hevcWhitelist`, `noAdaptive`, `vendorLowLatency`). Adding a vendor low-latency key means adding it to the ladder.
- To add a new video setting, add a `VideoRenderer` property, set it in `_startServer`, and consume it in `_format` or `drainOutput`.
- To add an audio tuning option, extend `AudioConfig`, the native configure signature, and the `pushConfig` call together.
