---
type: architecture
title: JNI Bridge and RAOP Callbacks
description: How NativeBridge, native_bridge.cpp, android_raop_callbacks.c and RaopCallbackHandler connect the Kotlin service to the UxPlay RAOP library. Covers the native handle lifetime, callbacks arriving on native threads, logcat and UI log filtering, the DNS-SD shim, the HLS playback-info handshake and the native audio engine API.
tags: [jni, native-bridge, raop-callbacks, uxplay, threading, logging, dnssd-shim, audio-engine]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-0b1b872b15cf519b093b2e42
    resource: repo://app/src/main/cpp/android_dnssd_shim.c
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-1e79c8510bd65e72487fcc18
    resource: repo://app/src/main/cpp/audio_engine.h
  - id: openwiki-source-ccd0e9182ef20dd879289ff3
    resource: repo://app/src/main/cpp/log_sink.h
  - id: openwiki-source-305ad1582a97556feaa531f7
    resource: repo://app/src/main/cpp/native_bridge.cpp
  - id: openwiki-source-31dfbf1a5ba4d8473d5ebc30
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/bridge/LogListener.kt
  - id: openwiki-source-ead354da378194859044260d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/bridge/NativeBridge.kt
  - id: openwiki-source-f1fae3ee550964a519203319
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/bridge/RaopCallbackHandler.kt
  - id: openwiki-source-61a8520244d4af1ff917b6e9
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/renderer/AudioRenderer.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# JNI Bridge and RAOP Callbacks

The receiver's protocol engine is the C RAOP library from UxPlay. Kotlin reaches it through a thin JNI layer in the `airplay_native` shared library, and the library calls back into Kotlin through a second, equally thin layer. This page covers both directions. For the service that owns the handle, see [AirPlayService Lifecycle and State](airplay-service-lifecycle.md). For the decoder and output behind the audio calls, see [Native Audio Engine](native-audio-engine.md). For what is deliberately withheld from logs, see [Connection Logging and Privacy](../concepts/connection-logging-and-privacy.md). For changes made to the UxPlay sources themselves, see [UxPlay Patches and Upstream Sync](../operations/uxplay-patches-and-upstream-sync.md).

## Components

| Piece | File | Role |
|---|---|---|
| `NativeBridge` | `bridge/NativeBridge.kt` | A Kotlin `object` of `external fun` declarations. Its `init` block runs `System.loadLibrary("airplay_native")`. |
| `native_bridge.cpp` | `app/src/main/cpp/` | Implements every `Java_io_github_jqssun_airplay_bridge_NativeBridge_native*` function. Owns `server_ctx_t`, the per-server native state. |
| `android_raop_callbacks.c` | `app/src/main/cpp/` | Fills UxPlay's `raop_callbacks_t` with functions that forward to Kotlin. Holds `android_callback_ctx_t`. |
| `RaopCallbackHandler` | `bridge/RaopCallbackHandler.kt` | The Kotlin interface those forwarders call. `AirPlayService` is the only implementer. |
| `LogSink` | `log_sink.h` | A C++ helper that writes to logcat and to the app's log UI. Used by the audio engine. |
| `android_dnssd_shim.c` | `app/src/main/cpp/` | An Android backend for UxPlay's `dnssd.h` that only builds TXT records. |

Kotlin has no native entrypoints other than `NativeBridge`. There is no `JNI_OnLoad`. Each native function reads the `JavaVM` and method IDs from the callback object it is given.

## Handle lifetime

`nativeInit` allocates a `server_ctx_t` with `new` and returns its address as a `Long`. Every later call takes that `handle`. `AirPlayService` stores it in `nativeHandle`, and `0` means "no server".

`server_ctx_t` holds:

- the `raop_t` and `dnssd_t` instances,
- the `android_callback_ctx_t`,
- the `raop_callbacks_t` table,
- the 6-byte hardware address,
- a `shared_ptr<LogSink>`,
- a `std::list<std::string>` of language strings (`lang_system`).

The language list exists because RAOP keeps the pointers it is given. `nativeInit` seeds it with `"en"`, and each `nativeSetLang` call appends another entry instead of replacing one. Every entry stays valid until the context is deleted.

```mermaid
sequenceDiagram
    participant Svc as AirPlayService
    participant NB as NativeBridge
    participant Ctx as server_ctx_t
    participant Raop as UxPlay raop
    Svc->>NB: nativeSetDefaultStreamValues
    Svc->>NB: nativeInit(this, hwAddr, name, keyFile, nohold, requirePin)
    NB->>Ctx: new, callbacks init and fill
    NB->>Raop: raop_init, raop_init2, dnssd_init
    NB-->>Svc: handle
    Svc->>NB: nativeSet* feature and plist calls
    Svc->>NB: nativeStart(handle, port)
    NB->>Raop: raop_start_httpd, raop_set_port
    NB-->>Svc: bound port
    Svc->>NB: nativeGet*TxtRecords
    Note over Svc: Kotlin registers mDNS via NsdManager
    Svc->>NB: nativeStop then nativeDestroy
    NB->>Raop: raop_destroy
    NB->>Ctx: audio_engine_destroy, delete
```

The diagram shows the order in which `AirPlayService._startServer` and `_shutdown` drive the handle.

Details that matter when changing this flow:

- **Init failure.** `nativeInit` returns `0` if `raop_init` fails, after releasing the callback context. A `raop_init2` or `dnssd_init` failure is only logged, and the handle is still returned. `AirPlayService` treats a `0` handle as a failed start and calls `_failStart()`.
- **Port.** `nativeStart` defaults to port `7000` when the requested port is not positive. It calls `raop_set_port` explicitly, because `raop_start_httpd` does not record the bound port. Without it the HLS proxy URLs are built with port 0. It returns `-1` on failure.
- **Destroy order.** `nativeDestroy` calls `raop_destroy` first. After that no RAOP thread can call `audio_engine_decode`. It then clears `cb_ctx.audio_engine` and destroys the engine, destroys `dnssd`, releases the callback global ref, and deletes the context.
- **Stop is separate.** `nativeStop` only stops the httpd and unregisters the DNS-SD records. `_shutdown` calls it before `nativeDestroy`. `_failStart` calls `nativeDestroy` alone.
- **No locking on the handle.** The JNI functions check for a null context and a null `raop`. They do not guard against a concurrent destroy. The safety comes from `AirPlayService` zeroing `nativeHandle` after destroy and from `AudioRenderer.detachEngine()` running first, so no Kotlin call uses a freed pointer.
- **Per-run PIN.** When `requirePin` is set, `nativeInit` generates one random PIN with `random_pin()` and stores it as the `pin` plist entry (`pin + 10000`). It falls back to `1234` if generation fails. This avoids UxPlay's random-PIN retry path.

## Configuration setters

After `nativeInit` and before `nativeStart`, Kotlin pushes configuration through setters. Each one is a no-op on a null context.

| Native function | Effect |
|---|---|
| `nativeSetDisplaySize` | Sets the `width`, `height` and `refreshRate` plist entries. Also called on orientation change. |
| `nativeSetPlist` | Sets any integer plist key, for example `maxFPS`, `overscanned` or `audio_delay_micros`. |
| `nativeSetH265Enabled` | Sets `cb_ctx.h265_enabled` and DNS-SD feature bit 42. |
| `nativeSetHlsEnabled` | Sets the `hls` plist entry, which gates RAOP's HLS support. Also sets feature bits 0 and 4. |
| `nativeSetFeature` | Sets any single DNS-SD feature bit. `NativeBridge` defines `FT_MIRROR = 7` and `FT_AUDIO = 9`. |
| `nativeSetCodecs` | Rebuilds the RAOP `cn` codec list. PCM (`0`) is always present, ALAC adds `1`, AAC adds `2,3`. |
| `nativeSetLang` | Appends a system-language string for HLS language selection. |
| `nativeUpdatePlaybackInfo` | Pushes the HLS player snapshot (see below). |

## DNS-SD shim

UxPlay normally registers services with mDNSResponder or Avahi. On Android, `android_dnssd_shim.c` implements the backend half of `dnssd.h`, and registration is done in Kotlin. `AirPlayService` takes the TXT records and service names from native code and registers them with `NsdManager`, or with `UsbMdnsAdvertiser` when `USB_ONLY` is set.

- `dnssd_register_raop` and `dnssd_register_airplay` do not touch the network. They fill fixed-size key/value tables of up to 32 entries (keys up to 32 bytes, values up to 128) and compute the `HW@Name` service name.
- The `pw` and `sf` TXT values depend on `dnssd->pin_pw`.
- `nativeGetRaopTxtRecords` and `nativeGetAirplayTxtRecords` copy those tables into a `HashMap<String, String>`. `nativeGetRaopServiceName` and `nativeGetServerName` return the names.
- The unregister functions, `dnssd_get_service_fd` and `dnssd_process_service` are stubs. There is no socket for the caller to poll.

The TXT records are only complete after `nativeStart`, because that call runs the register functions. Feature or codec changes made afterwards do not reach the tables unless the server is restarted. `AirPlayService` restarts the server for preferences marked `restart`.

## Callbacks from native threads

`android_callbacks_init` runs inside `nativeInit`. It saves the `JavaVM`, takes a global reference to the `RaopCallbackHandler` and resolves one `jmethodID` for each interface method. The method IDs are cached in the context. A change to a `RaopCallbackHandler` signature must be mirrored in the string signatures there. A mismatch is not caught at compile time.

`android_callbacks_fill` zeroes a `raop_callbacks_t`, sets `cls` to the context and installs one static function per hook. The `check_register` and `register_client` hooks are installed only when `require_pin` is set. They keep up to 16 de-duplicated public-key strings in memory. Registered clients are therefore remembered only for the life of the server.

**Every callback fires on a native thread**, not on the Kotlin main thread. As the source comment says, they come from RAOP's internal pthreads. The httpd thread handles requests such as `/playback-info`, and the log-forwarding comment names the NTP and RTP threads. `_get_env` obtains a `JNIEnv` with `GetEnv`. If the thread is detached, it calls `AttachCurrentThread`. It never detaches, so RAOP threads stay attached for their lifetime. `_get_env` also describes and clears any pending Java exception left by a previous callback. A leftover exception would make later JNI calls such as `NewByteArray` abort the process.

Consequences for `AirPlayService`'s `RaopCallbackHandler` methods:

- They run concurrently with each other and with the UI. Anything that must run on the main thread is posted, for example the client-volume work in `onClientVolume`.
- A slow callback stalls the RAOP thread that made it. `onVideoData` blocks the mirror receive path while it feeds the decoder.
- The JNI call is synchronous, so `onClientVolumeQuery` returns a value straight into the `/info` response.

### Callback map

| RAOP hook | Kotlin call or native action |
|---|---|
| `video_process` | `onVideoData(bytes, ntpTimeNs, isH265)`. A packet whose first byte is non-zero is dropped, because `raop_rtp_mirror` marks undecryptable packets that way. |
| `video_set_codec_and_size` | `onVideoSize(...)`. Returns `-1`, which rejects the stream, when the codec is H.265 and `h265_enabled` is off. |
| `audio_process` | No Kotlin call. Passes the packet to `audio_engine_decode` (see below). |
| `audio_get_format` | `onAudioFormat(ct, spf, usingScreen)`. |
| `audio_set_volume` and `audio_set_client_volume` | `onClientVolume(db)` and `onClientVolumeQuery()`. |
| `audio_set_metadata`, `audio_set_coverart`, `audio_set_progress`, `audio_remote_control_id` | `onMetadata`, `onCoverArt`, `onProgress`, `onDacpId`. |
| `audio_stop_coverart_rendering` | `onAudioTeardown()`. |
| `mirror_video_running` | `onMirrorRunning(bool)`. |
| `conn_init`, `conn_destroy`, `conn_reset` | `onConnectionInit`, `onConnectionDestroy`, `onConnectionReset(reason)`. |
| `display_pin` | `onDisplayPin(pin)`. Ignored when `require_pin` is off, because some senders trigger pair-pin-start even when no auth is advertised. |
| `on_video_play`, `on_video_scrub`, `on_video_rate`, `on_video_stop` | `onVideoPlay`, `onVideoScrub`, `onVideoRate`, `onVideoStop`. |
| `on_video_acquire_playback_info` | Answers from the native snapshot, then calls `onVideoSessionPoll()`. |
| `report_client_request` | `onClientModel(model)`. |
| `video_pause`, `video_resume`, `audio_flush`, `video_flush`, `conn_feedback` | Log or do nothing. |

## HLS playback-info handshake

AirPlay Video (HLS) is played by a Kotlin `AirPlayVideoPlayer`, but the sender polls `GET /playback-info` on a RAOP httpd thread. Making native code call the player on every poll would put a Java call into the request path. So the data flows the other way. Kotlin pushes a snapshot with `nativeUpdatePlaybackInfo`, and native code stores it under `playback_info_lock`. `_video_acquire_playback_info` copies it into UxPlay's `playback_info_t` on the httpd thread.

- **Poll signal.** Each poll also calls `onVideoSessionPoll`. The comment notes that polls are the earliest video-channel signal, starting about one second before `/play`.
- **Wait for ready.** `_video_play` clears `play_ready` and resets the snapshot. `_video_wait_ready` then blocks the `/play` response on `play_ready_cond` for at most 10 seconds, until a snapshot with `ready` set arrives. Self-driven senders such as macOS latch their scrubber timeline at `/play`, so the response must carry the real duration. After the timeout it continues anyway.
- **Finished sentinel.** `_video_stop` publishes `duration = -1.0`, which only `_video_stop` may set. `_conn_init` clears the sentinel on the next connection, because it fires for every connection, including the player's own HLS fetches.
- **Abandoned playback.** On `RESET_TYPE_HLS_CONN_CLOSED`, `_video_reset` stops playback only if the player is ready and `rate <= 0`. A rate of 0 alone also occurs while buffering. `RESET_TYPE_HLS_SHUTDOWN` and `RESET_TYPE_HLS_EOS` always stop, and shutdown also calls `raop_remove_hls_connections`.

## Log forwarding and logcat filtering

UxPlay's logger is set to `LOGGER_DEBUG` and routed to `_log_callback` in `native_bridge.cpp`. That callback does two independent things.

1. **Logcat.** It writes a line only if `level <= LOGCAT_LEVEL`. `LOGCAT_LEVEL` is `LOGGER_ERR`, so logcat gets **only error-level (and more severe) UxPlay messages**. Debug and info lines never reach logcat from this path. The source comment gives the reason: the debug dumps carry the sender's device name. Priority is `ERROR` for `<= LOGGER_ERR`, `WARN` for `LOGGER_WARNING`, `INFO` for `<= LOGGER_INFO`, otherwise `DEBUG`. With the current threshold only the error mapping can occur.
2. **Kotlin forwarding.** It always calls `android_callbacks_forward_log`, which applies a separate allow-list before calling `onNativeLog`.

```mermaid
flowchart TD
    A["UxPlay log line at any level"] --> B["_log_callback"]
    B --> C{"level at most LOGGER_ERR?"}
    C -->|yes| D["__android_log_print, tag AirPlayNative"]
    C -->|no| E["no logcat output"]
    B --> F["android_callbacks_forward_log"]
    F --> G["first line only, printable ASCII, 255 chars max"]
    G --> H{"error level, allow-listed prefix, or raop_ntp receive timeout?"}
    H -->|yes| I["onNativeLog(level, msg) on Kotlin"]
    H -->|no| J["dropped in native code"]
```

The diagram shows the two filters applied to every UxPlay log line.

`android_callbacks_forward_log` makes these changes before it crosses into Java:

- It keeps only the first line and replaces any byte outside printable ASCII with `?`. `NewStringUTF` aborts the process on invalid modified UTF-8, so this is a safety measure as well as a privacy one.
- It truncates to 255 characters.
- It forwards a line if the level is `LOGGER_ERR` or worse. It also forwards a line that starts with one of the fixed prefixes: `Accepted `, `Remote: `, `httpd request received on socket `, `removing connection type `, `httpd closing dead connection on socket `, `client closed connection on socket `, `Removing connection for socket `, `Disconnecting on software request`, `Client identified as User-Agent: ` and `rejecting new connection request from `. A `raop_ntp receive` line containing `timeout` is forwarded as well.
- Header and plist dumps are never in the forwarded set. They contain the sender's device name and stay in native code.

Logging threads such as the NTP and RTP threads may be unattached. This function attaches only when needed and detaches again only what it attached itself. That is unlike `_get_env`, which never detaches. A function that adds a prefix here controls what `PsdConnectionLog` can see, so check the privacy page first.

In Kotlin, `onNativeLog` feeds `PsdConnectionLog`, and the lines it returns are emitted with `Log.i` under the `PsdConnectionLog.TAG` tag. `onConnectionReset` goes through the same log. `onClientModel` passes only the sender's model, which native code first sanitizes to printable ASCII and 63 characters. `_report_client_request` deliberately ignores the device ID and name, and it leaves `admit` as UxPlay set it.

### The `LogSink` channel

`LogSink` is a separate native-to-UI log path used by the audio engine. `nativeInit` creates it with `std::make_shared<LogSink>()`, binds it to the callback object and passes it to `audio_engine_create`. The callback object must therefore also implement `LogListener`, whose `onLog(String)` method `AirPlayService` implements by calling `logCallback`. Each `info`, `warn` or `error` call:

- formats into a 256-byte buffer,
- writes to logcat under the `AirPlayNative` tag, with no `LOGCAT_LEVEL` filter,
- attaches the thread if needed, calls `onLog` and detaches again.

The `LogSink` doc comment says the level only affects logcat and the UI ignores it. The call can be slow because it crosses JNI. The destructor deletes the global reference and attaches the current thread if needed. `LogListener` implementations must be thread-safe and cheap, because they run on whichever native thread logs.

## Native audio engine API

Audio does not go through Kotlin on the hot path. `_audio_process` takes the RAOP packet, its codec type and `ntp_time_local`, and calls `audio_engine_decode` directly. It returns early if `cb_ctx.audio_engine` is null or the packet is empty. Only control flows through JNI, and the single native engine lives in `cb_ctx.audio_engine`, created in `nativeInit` at 44100 Hz and 2 channels.

| `NativeBridge` function | Engine call | Notes |
|---|---|---|
| `nativeSetDefaultStreamValues(sampleRate, framesPerBurst)` | `audio_engine_set_default_stream_values` | Global, not per handle. Call it before creating the engine. It supplies the `AudioManager` values that Oboe's OpenSL ES backend (pre-AAudio devices) cannot discover itself. |
| `nativeServerAudioConfigure(...)` | `audio_engine_configure` | Cushion, percentile, Oboe buffer frames, forced software ALAC or AAC, realtime priority, low latency and benchmark logging. Safe from any thread. Returns a boolean. |
| `nativeServerAudioStart` | `audio_engine_start` | Idempotent. Returns `false` if the stream fails to open. |
| `nativeServerAudioStop` | `audio_engine_pause` | Releases the output device while idle. The engine itself survives until `nativeDestroy`. |
| `nativeServerAudioSetClientGain(gain)` | `audio_engine_set_client_gain` | Sender volume as a linear gain, with 1 meaning unity. |
| `nativeServerAudioFormat(ct, spf)` | `audio_engine_on_format` | Signals a sender format switch. |
| `nativeServerAudioDebug(buf)` | `audio_engine_get_debug` | Fills a direct `ByteBuffer` with a packed snapshot. Returns `false` if audio is not running, the buffer is not direct or its capacity is too small. |

`AudioRenderer` wraps these calls. It is `@Synchronized` and holds a copy of the handle, set by `attachEngine` after `nativeInit` and cleared by `detachEngine`. When the handle is `0` every wrapper method returns early. `AirPlayService.onAudioFormat` calls `audioRenderer.start()` and then `setFormat`. `onConnectionDestroy` calls `stop()` when the last sender leaves. The debug buffer layout is a contract: the Kotlin read order must match the native packed `AudioDebugData` struct, and the 64-byte buffer must be at least as large as that struct (38 bytes).

The engine's own header sets the threading rules. `audio_engine_destroy` forbids concurrent or later `audio_engine_decode` calls, which is why `nativeDestroy` tears down RAOP first. `audio_engine_configure` is safe from any thread, and start and pause are idempotent. Decoding, buffering and the Oboe output are covered in [Native Audio Engine](native-audio-engine.md).

## Failure and safety rules

- **Pending exceptions.** Callbacks that return to the RAOP library clear Java exceptions at the start of the next callback, not at the end of the current one. A throwing `RaopCallbackHandler` method therefore does not propagate into UxPlay, but the exception is only logged by `ExceptionDescribe`.
- **Null environment.** If `AttachCurrentThread` fails, a callback returns without calling Kotlin. For `onClientVolumeQuery`, that means `0.0`.
- **Local references.** Forwarders delete local references to byte arrays and strings. They run on long-lived attached threads that never return to Java, so local references would otherwise pile up.
- **Handle zero.** Every JNI entry tolerates a null context, so a late call after teardown is ignored. This is a convenience and not a guarantee against a use-after-free.
- **Process abort risks.** `NewStringUTF` with non-ASCII bytes, and any JNI call with a pending exception, abort the process. The log-forwarding sanitizers and the exception clearing in `_get_env` exist for this reason.

## Extending the bridge

To add a Kotlin-to-native call:

1. Declare an `external fun` in `NativeBridge`.
2. Add a `Java_io_github_jqssun_airplay_bridge_NativeBridge_<name>` function inside `extern "C"` in `native_bridge.cpp`. Resolve `server_ctx_t` from the handle and guard against null.

To add a native-to-Kotlin event:

1. Add the method to `RaopCallbackHandler`.
2. Add its `jmethodID` field in `android_raop_callbacks.h`.
3. Resolve it in `android_callbacks_init` with the exact JNI signature.
4. Call it from a forwarder through `_get_env`.
5. Install the forwarder in `android_callbacks_fill`.
6. Implement the method in `AirPlayService`, remembering that it runs on a native thread.

Changes inside the vendored UxPlay sources, which provide the hooks used here such as `on_video_wait_ready`, are tracked in [UxPlay Patches and Upstream Sync](../operations/uxplay-patches-and-upstream-sync.md).
