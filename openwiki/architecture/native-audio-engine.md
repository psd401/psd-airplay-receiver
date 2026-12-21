---
type: architecture component
title: Native Audio Engine
description: How the C++ AudioEngine decodes AirPlay audio (MediaCodec or FFmpeg for ALAC/AAC), schedules PCM through a timeline jitter buffer, plays it with Oboe, and how Kotlin configures and controls it.
tags: [audio, native, c++, oboe, ffmpeg, alac, aac, jitter-buffer, configuration]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-906808a5d5c0c4bace47dc36
    resource: repo://app/src/main/cpp/audio_decoder.h
  - id: openwiki-source-e337d3ba0b49bed3e17d8fb0
    resource: repo://app/src/main/cpp/audio_engine.cpp
  - id: openwiki-source-1e79c8510bd65e72487fcc18
    resource: repo://app/src/main/cpp/audio_engine.h
  - id: openwiki-source-ef817704a3a036b8fc5b669f
    resource: repo://app/src/main/cpp/audio_output.h
  - id: openwiki-source-2562ca1e2f74fddacc539e40
    resource: repo://app/src/main/cpp/cmake/BuildFFmpeg.cmake
  - id: openwiki-source-305ad1582a97556feaa531f7
    resource: repo://app/src/main/cpp/native_bridge.cpp
  - id: openwiki-source-1cca1568376d1e248f20024a
    resource: repo://app/src/main/cpp/timeline_buffer.h
  - id: openwiki-source-3fafc4af518522c9a38704fe
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/Prefs.kt
  - id: openwiki-source-5d211fa9dac73e2db44af920
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/AudioConfig.kt
  - id: openwiki-source-61a8520244d4af1ff917b6e9
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/AudioRenderer.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-bdb32c13f229cdee7d2796fa
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AudioPrefs.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Native Audio Engine

The audio path of the receiver lives entirely in native code. Encoded RAOP audio packets go from the RAOP receive thread through a decoder and a timeline-synchronised jitter buffer to an Oboe output stream. The path makes no JNI crossing per packet. Kotlin only creates, configures, starts, pauses and observes the engine. The JNI surface and callback plumbing are covered in [Native Bridge and Callbacks](native-bridge-and-callbacks.md). The video counterpart is in [Rendering Pipelines](rendering-pipelines.md). Metadata and volume-from-sender handling are in [Music Metadata and Remote Control](../workflows/music-metadata-and-remote-control.md).

## Layers and ownership

`audio_engine.cpp` states the design as three layers: **decoding** (AAC/ALAC) → **timing/jitter buffer** (spike absorption plus PTS sync) → **PCM output**. One `AudioEngine` object owns them.

| Layer | Type (file) | Role |
|---|---|---|
| Decoder | `Decoder`, `MediaCodecDecoder`, `FfmpegDecoder` (`audio_decoder.h`) | Turns one encoded packet into 16-bit interleaved PCM and pushes it into the timeline |
| Timeline | `TimelineBuffer`, `SpscRing`, `DelayTracker` (`timeline_buffer.h`) | Lock-free ring plus PTS alignment, adaptive cushion, trim, priming |
| Output | `AudioOutput`, `OboeCallbacks` (`audio_output.h`) | Oboe stream whose data callback pulls PCM from the timeline and applies sender gain |
| Time | `monoNs()` (`audio_time.h`) | `CLOCK_MONOTONIC` in nanoseconds, used for arrival timestamps, latency measurement and trim timing |

`native_bridge.cpp` creates one engine per server context with a fixed **44100 Hz, 2 channel** format (`audio_engine_create(ctx->log, 44100, 2)`). The engine pointer is stored in the callback context as `cb_ctx.audio_engine`. `nativeDestroy` destroys the engine only after `raop_destroy()`, so no `decode()` call can still be in flight.

## End-to-end flow

```mermaid
sequenceDiagram
    participant RTP as RAOP receive thread
    participant Eng as AudioEngine
    participant Dec as Decoder
    participant TL as TimelineBuffer
    participant Oboe as Oboe callback thread
    RTP->>Eng: audio_engine_decode(data, ct, pts)
    Eng->>Eng: apply pending config, (re)build decoder if codec or spf changed
    Eng->>Dec: decode(data, pts)
    Dec->>TL: write(pcm, samples, pts)
    Oboe->>TL: read(out, frames)
    TL-->>Oboe: PCM or silence on underrun
    Oboe->>Oboe: scale by client gain
```

Caption: packets are decoded on the RAOP thread and consumed on the independent Oboe real-time callback thread, which meet at the timeline buffer.

1. The RAOP `_audio_process` callback forwards `data`, `data_len`, `ct` and `ntp_time_local` straight to `audio_engine_decode`. Kotlin does not see the packets.
2. `AudioEngine::decode` first applies any pending configuration (see [Configuration](#configuration-and-live-reconfiguration)). Then it ensures a decoder exists for the packet's codec type, and calls `Decoder::decode`.
3. The decoder writes PCM with the packet PTS into `TimelineBuffer::write`.
4. The Oboe data callback calls `TimelineBuffer::read`, multiplies samples by the sender gain when it is below 1.0, and returns `Continue`.

Codec types are the RAOP `ct` values: `CT_ALAC = 2`, `CT_AAC_LC = 4`, `CT_AAC_ELD = 8` (mirrored in `AudioRenderer.kt`). Any other `ct` yields no decoder (`Unknown audio ct`) and the packet is dropped.

## Decoding

### Decoder selection

`makeDecoder` returns a hardware-or-platform `MediaCodecDecoder` first and falls back to the embedded FFmpeg software decoder:

- If the force-software flag for the codec is off, it tries `AMediaCodec`. ALAC uses `forceSwAlac`; both AAC variants use `forceSwAac`. For AAC it first requests the in-process codec `c2.android.inproc.aac.decoder` by name, then falls back to the platform default decoder for the MIME type. ALAC (`audio/alac`) uses the platform default.
- If MediaCodec is skipped or fails to create, configure or start, it builds a `FfmpegDecoder`. FFmpeg is built statically with only the `alac` and `aac` decoders enabled (`BuildFFmpeg.cmake`), and the library links `ffmpeg::avcodec`, `oboe::oboe` and `mediandk`.
- If both fail, the decoder is null. `AudioEngine` retries at most once per second (`DECODER_RETRY_NS`), so a transient codec-service failure does not mute the whole session.

The MediaCodec format carries `priority=0` when `realtimePriority` is set and `low-latency=1` when `lowLatency` is set. Codec-specific data (`csd-0`) is synthesised locally from the announced samples-per-frame (`spf`):

- ALAC: a 36-byte `alac` atom wrapping a 24-byte ALACSpecificConfig (16-bit depth, `pb=40, mb=10, kb=14`, `maxRun=255`). The `spf` is its frame length.
- AAC-LC: a 2-byte AudioSpecificConfig (AOT 2). `spf == 960` selects the 960-sample variant, otherwise 1024.
- AAC-ELD: a 4-byte ASC (AOT 39). `spf == 512` selects the 512 variant, otherwise 480.

Defaults used before the sender announces a format are ALAC 352, AAC-LC 1024, AAC-ELD 480. `onFormat(ct, spf)` stores a new wanted format per codec in atomics. The decode thread notices a codec or `spf` change on the next packet, destroys the old decoder, builds a new one, and calls `reanchorTracker()` because a codec switch is a discontinuity.

### MediaCodecDecoder vs FfmpegDecoder

- `MediaCodecDecoder` queues input with a 5 ms dequeue timeout, and a separate drain thread dequeues output (20 ms timeout) and writes it to the timeline. The source comment says the separate thread shaves about 10 ms of latency. Oversized packets are truncated, still queued, and reported as a decode error. A small SPSC `LatencyProbe` matches queue time to output PTS to measure decode latency, since MediaCodec cannot carry side data.
- `FfmpegDecoder` is synchronous on the calling thread. It converts decoded frames to interleaved `int16`: `S16P` (ALAC) is interleaved directly, `FLTP` (AAC) is scaled by 2^15 and clipped. Other sample formats or channel-count mismatches log an error and count as a failure. Successive frames in one packet advance the PTS by frame duration. FFmpeg logs are routed to logcat at warning level or above.

`decode()` returns false for non-critical failures. `AudioEngine` counts these in `decodeErrors`, which is surfaced in the debug struct.

## Timeline buffer

`TimelineBuffer` is the core of the "low latency but jitter-proof" behaviour. It has exactly one writer (the decoder side) and one reader (the Oboe callback). Both `SpscRing` and the atomics rely on that. The ring uses non-wrapping 64-bit counters and drops what does not fit.

**Writing (producer):**
- `ptsNs == 0` means the sender clock is not NTP-synced yet. Samples are appended with no timing logic.
- Otherwise `gap = pts - expectedPts`. The expected PTS is the end of the previous write, and is re-anchored to the new PTS if the consumer underran since the last write, because the output already played that gap as real-time silence.
- `|gap| > 750 ms` is a discontinuity: the tracker re-anchors and the data is written immediately.
- A gap above 10 ms (`SLACK_NS`) is filled with silence frames and counted in `silences`.
- A late or overlapping packet (gap below −10 ms) is dropped and counted in `drops`.
- Each write also feeds `DelayTracker::observe` with PTS, local arrival time and duration.

**Cushion (`DelayTracker`):**
- A static cushion above 0 ms gives a fixed target and disables the tuner.
- A cushion of 0 or less enables the adaptive mode. Arrival latency (`arrival − pts`) is measured relative to a slowly creeping minimum baseline. A decaying histogram of 5 ms buckets (up to 1000 ms) is kept. The cushion is the configured percentile bucket's top edge plus a margin of `max(packet duration, Oboe buffer duration)`, clamped to the floor and ceiling.
- Oboe reports its final buffer size via `noteOutputBufferFrames`, which the tuner uses for that margin.

**Reading (consumer):**
- **Trim:** the backlog cap is `max(2 × cushion, 30 ms)`. Only when the backlog stays above the cap for 2 s, at most once every 2 s, and not shortly after an underrun, the oldest audio is skipped down to the cushion. Each trim is an audible glitch, so it is deliberately conservative. The cap follows the live cushion, so a calmer link sheds latency.
- **Priming:** output is silence until the ring holds at least the cushion. A short sound that never fills the cushion plays once partial data has waited through 2× cushion of silence. An empty ring keeps priming.
- **Underrun:** a short read is padded with silence, priming restarts, trims are held off, the producer is told to re-anchor, and `underruns` is incremented.

The ring is sized once for the worst case: 2 × cap of the largest reachable cushion plus one trim-throttle window of audio. `flushAndReprime()` discards buffered audio and re-primes; `reprime()` only re-primes.

## Output (Oboe)

`AudioOutput` opens a shared-mode, `I16` output stream at the engine's rate and channel count, with `ContentType::Music` and medium sample-rate-conversion quality.

- `lowLatency` on: `PerformanceMode::LowLatency` with `Usage::Game`. Off: `PowerSaving` with `Usage::Media`.
- Buffer size: a positive `oboeBufferFrames` is applied directly. If it is 0 and low latency is on, it is two bursts (`framesPerBurst * 2`). In power-save mode with 0, the Oboe default is kept.
- It logs the API actually obtained (AAudio or OpenSL ES), the low-latency and MMAP status, buffer size and burst size.
- On device loss, `onErrorAfterClose` asks the owner (held as `weak_ptr` to avoid ownership cycles) to `reopenAfterError`. This drops the stream, reprimes the timeline, reopens and restarts, unless the output is closing.
- `OboeCallbacks` holds strong references to the timeline and log, so a late callback after `stop()` or `close()` cannot touch freed state.
- The sender gain is a relaxed atomic float applied in the data callback as a linear multiplier. Gain of 1.0 or higher skips the loop.

`audio_engine_set_default_stream_values(sampleRate, framesPerBurst)` sets global Oboe defaults. `AirPlayService` supplies the `AudioManager` output rate and frames-per-buffer before `nativeInit`. This matters for the OpenSL ES backend on pre-AAudio devices, and the AAudio backend ignores it.

## Lifecycle and threading rules

| Operation | Behaviour |
|---|---|
| `configure` | Takes `mRebuildLock`. First call builds internals directly. Later calls store a pending config. Always returns true for a non-null engine. |
| `start` | Sets `mRunning`; if output exists and is inactive, `flushAndReprime()` then opens the Oboe stream. Returns whether output is active. Idempotent. |
| `pause` | Clears `mRunning`, stops and closes the Oboe stream (releasing the audio device); the engine, timeline and decoder stay alive. Idempotent. |
| `setClientGain` | Stores the gain and forwards it to the current output; the value is carried across output rebuilds. |
| `decode` | Decode thread only. Returns immediately while no timeline exists, i.e. before the first `configure`. |
| `destroy` | Stops the output, drops the decoder and deletes the engine. The caller must guarantee no concurrent or later `decode()`. |

Thread-safety contract (from source comments): the decode thread reads `mTimeline` and `mOutput` without locking and is the only writer outside teardown. It writes them under `mRebuildLock`. All other threads read them under that lock. `mDecoder` belongs to the decode thread only, and `stop()` must never run concurrently with `decode()`.

Config changes are applied lazily on the decode thread. When a pending config is present, `decode()` releases the decoder, stops and discards the output, rebuilds a new timeline and output (`initInternals`), and restarts output only if `mRunning`. Buffered audio is lost, but the client gain survives. As a result, a settings change takes effect when the next packet arrives, not immediately, and a paused engine does not reopen the device.

## Configuration and live reconfiguration

The native `AudioConfig` is mirrored by the Kotlin `AudioConfig` data class and passed through `nativeServerAudioConfigure`. The fields are:

| Field | Meaning |
|---|---|
| `cushionMs` | 0 = adaptive tuner, otherwise a fixed cushion in ms |
| `percentilePct` | Arrival-delay percentile the adaptive cushion targets |
| `oboeBufferFrames` | 0 = auto (two bursts in low-latency mode) |
| `forceSwAlac` / `forceSwAac` | Skip MediaCodec and use embedded FFmpeg |
| `realtimePriority` | Request realtime priority from MediaCodec |
| `lowLatency` | Low-latency MediaCodec and Oboe low-latency output |
| `benchmarkLog` | Periodically log decode latency stats (every 200 packets) |

On the Kotlin side:

- `readAudioConfig` (`AudioPrefs.kt`) maps preferences to the config. `AUDIO_AUTO_BUFFER` true gives `cushionMs = 0`, otherwise `AUDIO_CUSHION_MS` is used (default 40, range 1–1000). `AUDIO_ADAPTIVE_STEP` (0–4, default 3) indexes `ADAPTIVE_PERCENTILES = [80, 85, 90, 95, 99]`, so the default is the 95th percentile. Lower steps mean less latency, higher steps more stability. `OBOE_BUFFER_FRAMES` ranges 0–8192. `realtimePriority` comes from `KEY_PRIORITY`.
- `AirPlayService` collects `prefs.audioConfigFlow()` debounced by 500 ms (`AUDIO_CONFIG_DEBOUNCE_MS`) and calls `AudioRenderer.updateConfig`. Because the flow is distinct-until-changed and debounced, rapid slider changes coalesce.
- Preference defaults differ in places from the bare `AudioConfig()` defaults. `FORCE_SW_ALAC` defaults to true and `LOW_LATENCY` to false in `Prefs`, whereas the data class defaults are false and true. The data-class comment says they "must match", so treat the preference values as authoritative at runtime and keep the two in sync when editing either.
- `KEY_PRIORITY` and `BENCHMARK_LOG` are flagged `restart = true`, so changing them also triggers a debounced server restart in addition to the live push.
- `ALAC_ENABLED` (default false) and `AAC_ENABLED` (default true) control whether those codecs are advertised and need a restart. They are separate from the force-software switches here.

### Kotlin control: `AudioRenderer`

`AudioRenderer` is a thin synchronized wrapper holding the native server handle:

- `attachEngine(handle)` stores the handle, pushes the current config and gain. It is called after `nativeInit`. `detachEngine()` zeroes the handle and clears the codec label.
- `start()` and `stop()` map to `nativeServerAudioStart` and `nativeServerAudioStop`, which are the native `start` and `pause`. `AirPlayService.onAudioFormat` calls `start()` followed by `setFormat(ct, spf)` on every audio-format announcement, which also resumes after a pause. `onConnectionDestroy` calls `stop()` when the last client leaves, to release the audio device and save power.
- `setClientGain` mirrors the sender's volume. With `SYNC_CLIENT_VOLUME` on, the gain is held at 1.0 and the system music-stream volume follows the sender. With it off, the gain is derived from the sender volume, so the effective volume is receiver volume × sender volume. The same gain is applied to the video player.
- `setFormat` also sets the UI codec label (`ALAC`, `AAC-LC`, `AAC-ELD`).

## Diagnostics

`audio_engine_get_debug` copies a packed `AudioDebugData` into a Java direct `ByteBuffer`. The layout is `backlogMs`, `tunedCushionMs` (u16 each), then `trims`, `drops`, `silences`, `underruns` (u32 each), decode `meanUs`, `maxUs` (i32), `held` (u16), Oboe `xrun` (i32) and `decodeErrors` (i32), for 38 bytes. `AudioRenderer.audioDebug()` reads fields in exactly that order from a 64-byte little-endian buffer. Any reordering or field change must be made on both sides. The copy never blocks: if `mRebuildLock` is busy it returns the previous snapshot. The values feed the debug overlay via `AirPlayService`.

What the counters tell you:

- `trims`: backlog exceeded the cap.
- `drops`: late packets.
- `silences`: sender gaps reproduced as silence.
- `underruns`: ring ran dry.
- `xrun`: Oboe xruns.
- `decodeErrors`: failed decodes.

## Operational notes and failure modes

- No audio plays until `configure` has run, because `decode()` is a no-op without a timeline. `attachEngine` does this right after native init.
- `start()` returns false if the Oboe stream fails to open or start. `AudioRenderer.start()` ignores the result, and the stream is retried at the next `start`, i.e. the next format announcement.
- Frequent `underruns` with a static cushion suggest raising the cushion or switching to adaptive mode with a higher percentile. Frequent `trims` suggest the cushion is much smaller than the actual backlog.
- Enable `benchmarkLog` to get periodic decode latency lines (n, min, mean, max, held) in the log sink.
- There are no focused automated tests for the native audio path in the repository. The Kotlin unit tests under `app/src/test` cover other areas, so behaviour here is validated on device through the debug overlay counters.

## Extension points

- **A new codec:** add a `ct` constant and an `AudioEngine::ctIndex` slot, extend `codecConfig` with MIME, `csd`, and FFmpeg id, update `toPcm` if the output sample format differs, and enable the decoder in `BuildFFmpeg.cmake`.
- **A new tunable:** add the field to the native `AudioConfig`, to `audio_engine_configure`, the JNI signature and `NativeBridge.kt`, to the Kotlin `AudioConfig`, and to `readAudioConfig` and `Prefs`.
- **New diagnostics:** extend the packed `Debug` structs and update `AudioRenderer.audioDebug()` and `DEBUG_BUF_BYTES` together.
