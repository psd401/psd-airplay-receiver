---
type: concept
title: Connection Logging and FERPA Privacy
description: How PsdConnectionLog turns filtered UxPlay debug logs into one psd-airplay summary line per sender connection (with per-step RTSP timings) plus fail lines, and the invariant that a device name never reaches any log.
tags: [psd, logging, privacy, ferpa, psd-airplay, uxplay, diagnostics, jni]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-305ad1582a97556feaa531f7
    resource: repo://app/src/main/cpp/native_bridge.cpp
  - id: openwiki-source-a236b21eab3ea9aed82d3036
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdConnectionLog.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-1287c86f482cc715163f38e7
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdConnectionLogTest.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Connection Logging and FERPA Privacy

The PSD district build adds a diagnostics layer that answers "was this a slow network or a receiver fault?" for each AirPlay sender connection. It emits lines under the logcat tag `psd-airplay`. The layer exists under a hard constraint:

> **Invariant: no device names in logs.** AirPlay device names (an iPad's name) often contain a student's name, which is FERPA-protected. A device name, user name, or any free text that could carry one must never be written to logcat, the `psd-airplay` tag, or any other log sink.

Every design choice below follows from that invariant. The privacy enforcement has three layers, each of which would be enough to stop a name on its own:

1. **Native whitelist** – only a short list of UxPlay log lines ever crosses JNI.
2. **Kotlin allow-listing** – `PsdConnectionLog` writes only constant text, regex-validated identifiers, or sanitised fragments.
3. **Reduced logcat level** – the native logcat sink still receives only errors, so debug dumps never reach it.

## Data flow

```mermaid
flowchart TD
    U["UxPlay raop at LOGGER_DEBUG"] --> CB["_log_callback in native_bridge.cpp"]
    CB -->|"level at or below ERR only"| LC["logcat tag AirPlayNative"]
    CB --> FW["android_callbacks_forward_log"]
    FW -->|"prefix whitelist, first line, ASCII"| JNI["RaopCallbackHandler.onNativeLog"]
    SETUP["_report_client_request at SETUP"] -->|"model only"| JM["onClientModel"]
    JNI --> PCL["PsdConnectionLog"]
    JM --> PCL
    PCL -->|"conn and fail lines"| OUT["Log.i psd-airplay"]
```

Caption: UxPlay logs reach `PsdConnectionLog` only through a native whitelist; logcat still receives only error-level lines.

### Native side

- `nativeInit` in `native_bridge.cpp` sets the UxPlay log level to `LOGGER_DEBUG` so every httpd request can be timed. Because debug output includes header and plist dumps that hold the sender's device name, the `_log_callback` sends to logcat (tag `AirPlayNative`) only messages at `LOGCAT_LEVEL`, defined as `LOGGER_ERR`. Raising the UxPlay level therefore does not widen what logcat gets compared with before.
- Every message, regardless of level, is also handed to `android_callbacks_forward_log` in `android_raop_callbacks.c`. That function truncates to the first line (256 bytes), replaces any non-printable or non-ASCII byte with `?` (JNI `NewStringUTF` aborts on invalid modified UTF-8), and forwards only when:
  - the level is error or worse, or
  - the line starts with one of the whitelisted prefixes (`Accepted `, `Remote: `, `httpd request received on socket `, `removing connection type `, `httpd closing dead connection on socket `, `client closed connection on socket `, `Removing connection for socket `, `Disconnecting on software request`, `Client identified as User-Agent: `, `rejecting new connection request from `), or
  - it is a `raop_ntp receive` line containing `timeout`.
- Logging threads (NTP, RTP) may not be attached to the JVM; the forwarder attaches and detaches only when it attached the thread itself, and clears pending Java exceptions.
- `_report_client_request` (the RAOP callback fired at the first SETUP) receives the device id, model and device name from UxPlay but **ignores everything except the model**. The device id and name are explicitly discarded; the model is ASCII-sanitised (64 bytes) and passed to Kotlin through `onClientModel`. It leaves `admit` untouched, so it never affects admission.

See [JNI Bridge and RAOP Callbacks](../architecture/native-bridge-and-callbacks.md) for the wider callback and threading model.

### Kotlin side

`AirPlayService` owns a single `PsdConnectionLog` and wires it in three places: `onNativeLog` (feeds each forwarded line with `SystemClock.elapsedRealtime()`), `onClientModel`, and `onConnectionReset`. It also calls `onVideoFrame` from `onVideoData` while `wantsVideoFrame` is true. The lines the log returns are written with `Log.i(PsdConnectionLog.TAG, line)`, where `TAG` is `psd-airplay`. `PsdConnectionLog` itself is pure: callers pass a monotonic clock in milliseconds, and each method returns the lines to log, which keeps it unit-testable on the JVM.

## How a connection is tracked

UxPlay's httpd runs on one thread, so a request line, the handler's own log lines and its callbacks arrive in order. `PsdConnectionLog` relies on this to attribute context-free lines (such as a bare error) to `currentSocket`, the socket of the request being handled. All entry points are `@Synchronized` because callbacks arrive on native threads.

| Input | Effect |
| --- | --- |
| `Accepted … on socket N` | Remembers the pending socket and accept time. |
| `Remote: <ip>` | Creates the connection record, keyed by socket. Loopback peers (`127.*`, `::1`, `::ffff:127.*`) are skipped: they are the video player's own HLS fetches. A socket reused before its old record closed first emits the old summary with `end=unknown`. At 32 tracked connections the oldest is closed with `end=evicted`. |
| `httpd request received …` | Sets `currentSocket`, counts the request, updates the largest gap between requests, and timestamps the first occurrence of each named step. |
| `Client identified as User-Agent: …` | Stores the agent if it looks like an identifier. |
| `onClientModel` | Stores the model if it looks like an identifier. |
| `removing connection type … socket N` | Closes the record and emits the `conn` summary. |
| `onVideoFrame` | Records the first video frame time for the stream connection. |

The recognised steps (in output order) are `info` (`GET /info`), `pair_setup` (`POST /pair-setup*` or `/pair-pin-start`), `pair_verify`, `fp_setup`, `setup` (RTSP `SETUP`) and `record`. Pairing steps set `pairing=yes`. A `SETUP` marks that connection as the stream socket and sets `wantsVideoFrame` until the first frame arrives (`video_ms`). A `TEARDOWN` request marks the connection as torn down.

## Output format

### Summary line (`conn …`)

Exactly one line is emitted when a connection is removed. Nothing is logged while it is open. Example from the unit tests:

```
conn client=192.0.2.10 model=iPad8,1 agent=AirPlay/695.5.1 pairing=yes first_req_ms=15 info_ms=0 pair_setup_ms=120 pair_verify_ms=480 fp_setup_ms=900 setup_ms=1500 record_ms=1600 video_ms=2300 reqs=12 max_gap_ms=52685 ntp_timeouts=0 errors=0 connected_s=60.1 end=teardown
```

- `first_req_ms` is measured from socket accept; every `*_ms` step and `video_ms` is measured from the **first request**, so a slow step is distinguishable from slow connection establishment. A step that never happened prints `-`.
- `max_gap_ms` is the longest idle interval between requests; `reqs`, `errors` and `ntp_timeouts` are counters (NTP timeouts count against the streaming connection); `connected_s` is the accept-to-close time with one decimal.
- `model` and `agent` print `unknown` when absent or when they fail validation.
- `end` is, in priority order: a reason recorded earlier (`error`, `timeout`, `reset`, `server-stop`, `server-disconnect`, `rejected-busy`), then the close fallback (`unknown`, `evicted`), then `teardown` if a TEARDOWN was seen, else `closed`.

### Failure line (`fail …`)

Emitted immediately, before the summary: `fail client=<ip> at_ms=<ms since accept> reason="…"`. It increments the connection's `errors` and sets its `end` if not already set. When no connection can be matched it prints `fail client=- reason="…"` (no `at_ms`). Triggers:

- `httpd: recv error … on socket N: …` → `recv error: <cleaned text>`, end `error`
- `httpd closing dead connection …` → `timeout`, end `timeout`
- `rejecting new connection request from …` → `busy: another sender is connected`, end `rejected-busy`
- `onConnectionReset(reason)` → `connection reset <n>`, end `reset`, attributed to the stream socket
- any other UxPlay line at error level (3) or worse → a known constant message, otherwise `uxplay error`

`client closed connection` produces nothing; `Removing connection for socket` sets `end=server-stop` and `Disconnecting on software request` sets `end=server-disconnect`, both only if no end is already recorded.

## How the no-names invariant is enforced in `PsdConnectionLog`

- **Only whitelisted lines enter.** The native filter drops everything else, including the plist and header dumps that carry the `name` key.
- **Known error messages only.** Error-level lines are written as one of `KNOWN_ERRORS` (a prefix list of UxPlay messages whose leading text is constant); any other error becomes `uxplay error`, because an unquoted variable could hold a name. Only the matching constant prefix is emitted, never the rest of the line.
- **Identifiers only.** `model` must match `^[A-Za-z]+\d+,\d+$` (e.g. `iPad8,1`) and `agent` must match `^[A-Za-z]+/\d[\d.]*$` (e.g. `AirPlay/695.5.1`); otherwise the value is dropped to `unknown`. A device name passed as a model or user agent is therefore rejected.
- **Sanitised free text.** The only free text still logged is the OS error from a recv error, run through `clean`: first line only, cut at the first `"`, `=` or `'` (where UxPlay puts variable values), non-ASCII and unusual characters removed, capped at 120 characters. The peer IP (`client=`) is the only per-sender identifier written.
- **Name never crosses JNI at SETUP.** `_report_client_request` drops the name and device id in C.
- **Logcat stays at error level.** Debug dumps are not sent to `AirPlayNative`.

When changing this area, keep these layers intact: adding a prefix to `_forward_prefixes`, a message to `KNOWN_ERRORS`, or a new log field is a privacy decision. Only add a UxPlay line if its entire text is known to be free of sender-supplied values, and never log a parameter just because it is available in the callback.

## Tests

`PsdConnectionLogTest` (JVM unit tests, no Android needed) pins the behaviour:

- the complete mirror-session summary and the "no line until the connection ends" rule, plus `-` for missing steps;
- fail lines and end reasons for recv errors, dead connections, resets, busy rejection, server stop and software disconnect;
- NTP timeout counting on the streaming connection, loopback skipping, per-connection timing with two interleaved sockets, socket reuse, and eviction when 32 connections are tracked;
- `wantsVideoFrame` is set at SETUP and cleared by the first frame;
- the privacy tests: `aDeviceNameInTheInputNeverReachesTheOutput` feeds the name `Jane Doe's iPad` through a plist line, the user-agent, `onClientModel`, a quoted error line, a parse error with the name in the URL, and a PIN line, and asserts that no output line contains `Jane` or `Doe` and that model and agent stay `unknown`; `anUnknownErrorLineIsWrittenWithoutItsText` asserts unknown error text is replaced by `uxplay error` and known messages are truncated to their constant prefix.

Any new input path should get a similar test that injects a recognisable name and asserts it never appears.
