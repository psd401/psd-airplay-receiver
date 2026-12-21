---
type: integration
title: mDNS Discovery (NSD and USB)
description: How the app makes its AirPlay receiver discoverable. A C dnssd shim builds the TXT records for UxPlay, Android NsdManager registers them on normal networks, and a custom mDNS responder serves USB-tethering links.
tags: [mdns, dns-sd, nsd, usb-tethering, airplay, raop, txt-records, discovery]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-0b1b872b15cf519b093b2e42
    resource: repo://app/src/main/cpp/android_dnssd_shim.c
  - id: openwiki-source-2292d00bcf70f3ad86b30688
    resource: repo://app/src/main/cpp/CMakeLists.txt
  - id: openwiki-source-305ad1582a97556feaa531f7
    resource: repo://app/src/main/cpp/native_bridge.cpp
  - id: openwiki-source-124f89d118414eb15c0fb74d
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/discovery/NsdServiceManager.kt
  - id: openwiki-source-255c134aa620b341e7d92a2c
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/discovery/UsbMdnsAdvertiser.kt
  - id: openwiki-source-3fafc4af518522c9a38704fe
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/Prefs.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-46898728a48815b6270011ac
    resource: repo://app/src/main/res/values/strings.xml
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# mDNS Discovery (NSD and USB)

Senders (iPhones, Macs) find this receiver through DNS-SD/mDNS. The service types are `_airplay._tcp` and, when audio is advertised, `_raop._tcp`. The design splits discovery into three parts:

1. **What to advertise.** UxPlay's C `dnssd.c` is built with a custom backend, `android_dnssd_shim.c`. The backend only builds names and TXT records.
2. **How to publish it.** Kotlin does the publishing, and `prefs[Prefs.USB_ONLY]` picks the mechanism:
   - Default: `NsdServiceManager` registers the services through Android's `NsdManager`.
   - USB-only: `UsbMdnsAdvertiser` is a hand-written mDNS responder that runs on USB-tether interfaces.
3. **When to publish it.** `AirPlayService` drives both mechanisms. See [AirPlay Service Lifecycle](../architecture/airplay-service-lifecycle.md). Sender-side effects are covered in [Sender Connection and Session](../workflows/sender-connection-and-session.md).

## End-to-end flow

```mermaid
sequenceDiagram
    participant Svc as AirPlayService
    participant JNI as native_bridge.cpp
    participant Shim as android_dnssd_shim.c
    participant Nsd as NsdServiceManager
    participant Usb as UsbMdnsAdvertiser

    Svc->>Nsd: create and acquireMulticastLock
    Svc->>JNI: nativeInit, nativeSetCodecs, nativeSetFeature
    JNI->>Shim: dnssd_init, set codecs and feature bits
    Svc->>JNI: nativeStart(port)
    JNI->>Shim: dnssd_register_raop and dnssd_register_airplay
    Svc->>JNI: nativeGetRaopTxtRecords and nativeGetAirplayTxtRecords
    JNI-->>Svc: HashMap of TXT entries, RAOP service name
    alt USB_ONLY is off
        Svc->>Nsd: register(services)
    else USB_ONLY is on
        Svc->>Usb: start()
    end
```

Caption: the native side prepares records. Kotlin reads them back and picks the publisher.

### Ordering in `_startServer`

In `AirPlayService._startServer`:

1. It creates `NsdServiceManager` and acquires the multicast lock. This happens even in USB-only mode.
2. It calls `nativeInit`, which runs `dnssd_init` with `pin_pw = 1` when a PIN is required.
3. It applies the preference-driven settings that change the advertised TXT content: `nativeSetCodecs` (ALAC/AAC), `nativeSetH265Enabled` and `nativeSetHlsEnabled` (feature bits 42, 0 and 4), and `nativeSetFeature` for the mirror/audio bits and legacy pairing.
4. It calls `nativeStart`, which starts the HTTP server, records the bound port, and runs `dnssd_register_raop` and `dnssd_register_airplay`. These build the TXT records at that moment.

   Feature changes made after `nativeStart` do not reach the TXT records. The records are rebuilt only when the server restarts.
5. It reads back the TXT maps, the RAOP service name, and the resolved server name.
6. It builds the `MdnsService` list. `_raop._tcp` is added only if `ADVERTISE_AUDIO` is on. `_airplay._tcp` is always added.

   Both services use the port returned by `nativeStart`, not the requested port.
7. It registers the services with either NSD or the USB advertiser.

`Prefs.USB_ONLY` is declared with `restart = true`. Changing it triggers the debounced `_restartServer`, which runs `_shutdown` and then `_startServer` again.

## The dnssd shim (`android_dnssd_shim.c`)

The shim implements UxPlay's `dnssd.h` backend interface (`dnssd_private_init`, `dnssd_register_*`, and so on). It is compiled in place of the Bonjour/Avahi backends. `CMakeLists.txt` builds UxPlay's own `dnssd.c` together with the shim.

Behavior that matters:

- **No sockets, no registration.** `dnssd_unregister_*`, `dnssd_get_raop_txt` and `dnssd_get_airplay_txt` are stubs. The last two return `NULL` with length 0. `dnssd_get_service_fd` returns `-1` and `dnssd_process_service` returns 0, so the caller has nothing to poll. Actual publication and withdrawal happen in Kotlin.
- **Private state.** `android_dnssd_t` holds two `txt_record_t` tables and the dynamic codec string `cn`. A table has at most 32 entries, with keys up to 32 bytes and values up to 128 bytes. It also holds the RAOP service name. `_txt_set` replaces an existing key. It silently drops entries beyond the cap, and it truncates keys and values that are too long.
- **RAOP TXT** (`dnssd_register_raop`). It sets `ch, cn, da, et, vv, ft, am, md, rhd, pw, sf, sr, ss, sv, tp, txtvers, vs, vn`, plus `pk` when a public key exists. The values are:
  - `ft` is `0x<features1>,0x<features2>`.
  - `pw`/`sf` depend on `pin_pw`. For 1: `pw=true`, `sf=0x8c`. For 2 and 3: `pw=true`, `sf=0x84`. Otherwise `pw=false` and `sf` takes the default `RAOP_SF`.
- **RAOP service name.** It has the form `<HW address>@<name>`, built with `utils_hwaddr_raop`. It is exposed through `android_dnssd_get_raop_servname`. A hardware-address formatting failure makes the function return -1.
- **AirPlay TXT** (`dnssd_register_airplay`). It sets `deviceid, features, pw, flags=0x4, model, pk, pi, srcvers, vv`. `pw` is `true` for any non-zero `pin_pw`.
- **Codec list.** `android_dnssd_set_codecs` rewrites the `cn` value. `0` (PCM) is always present, `1` is added for ALAC, and `2,3` (AAC and AAC-ELD) are added for AAC. This is why `nativeSetCodecs` must run before `nativeStart`.
- **JNI accessors.** `android_dnssd_get_*_txt_count/key/val` are declared in `android_dnssd_shim.h`. `native_bridge.cpp` uses them in `_build_txt_map` to produce a Java `HashMap<String,String>`. `nativeGetServerName` returns the name that `dnssd_get_name` reports.

See [Native Bridge and Callbacks](../architecture/native-bridge-and-callbacks.md) for the wider JNI surface.

## NSD path (`NsdServiceManager`)

`MdnsService(name, type, port, txt)` is the common description of one service. Both publishers consume it.

- `acquireMulticastLock()` creates a non-reference-counted `WifiManager.MulticastLock` with the tag `airplay_mdns` and acquires it. The manifest declares `CHANGE_WIFI_MULTICAST_STATE`.
- `register(services)` builds an `NsdServiceInfo` for each service. It sets the name, type, port, and every TXT entry through `setAttribute`. It then calls `nsdManager.registerService(..., PROTOCOL_DNS_SD, listener)` and keeps the listener.
- Listeners only log registered, failed, unregistered and unregister-failed events. A failed registration is not retried and is not surfaced to the UI. The service stays "RUNNING" even if NSD rejected the service, so check logcat (`NsdServiceManager`) first when a sender cannot see the device.
- `release()` unregisters every listener, swallowing exceptions. It then clears the list and releases the multicast lock. `AirPlayService` calls it from `_shutdown` and from `_failStart`.

## USB path (`UsbMdnsAdvertiser`)

Android's `NsdManager` is not used here. The settings string says the USB-only mode "enforces wired connection" and "uses custom mDNS responder". The class documents itself as an mDNS responder for USB tether links (`usb0`/`ncm0`/`rndis0`) on Android 16 and below. It owns one daemon thread (`usb-mdns`) and reports link changes to a callback. The service only logs "USB link up on …" or "USB link down".

### Link discovery

- Every 2 s (`SCAN_MS`) the loop scans `NetworkInterface`s. It looks for names matching `(usb|rndis|ncm)\d+` that are up and have an IPv4 address.
- The first match is used. A change of interface name or address closes the old link and opens the new one.
- Opening a link means binding a `MulticastSocket` to port 5353 with `reuseAddress`, joining `224.0.0.251` on that interface, setting TTL 255, and using a 250 ms receive timeout. The link keeps the interface's netmask. Packets from sources outside the subnet are dropped, as are packets shorter than a DNS header.
- When no link exists, the loop waits on the stop latch for one scan period.

### Responder state machine

```mermaid
stateDiagram-v2
    [*] --> CHECKING: link opened
    CHECKING --> ACTIVE: 2.5 s with no conflict
    CHECKING --> YIELDED: foreign responder seen
    ACTIVE --> YIELDED: foreign responder seen
    YIELDED --> CHECKING: no foreign data for 17.5 s or foreign goodbye
```

Caption: the responder probes, announces, and yields to any other responder that claims the same service instance.

- **CHECKING.** For `CHECK_MS` (2.5 s) it sends an SRV query for each instance name every second. This is a probe. A conflict means a foreign SRV record, or a probe for one of its names.
- **ACTIVE.** It sends unsolicited announcements 3 times (`ANNOUNCE_COUNT`). The gaps double: 1 s, then 2 s, then 4 s (RFC 6762 §8.3). It answers incoming queries.
- **YIELDED.** If a different responder shows up, the advertiser backs off and withdraws only its host-bound records. A foreign responder is one that answers or probes for the same instance with an SRV target other than our own host. Our `host` name is `airplay-usb-<random 24-bit hex>.local`.
  - In ACTIVE, the withdrawal is a goodbye (TTL 0) for the SRV records and the A record only.
  - It re-queries every 15 s (`RECHECK_MS`). If nothing foreign has been seen for `RECHECK_MS + CHECK_MS`, it goes back to CHECKING.
  - A foreign goodbye (SRV with TTL 0) also moves it back to CHECKING.
- On shutdown or link loss, `_close` sends a full goodbye for all records if the state is ACTIVE. It then closes the socket.

### Answering queries

`_answer` handles questions for these names:

- the DNS-SD meta-query `_services._dns-sd._udp.local`
- the service type (PTR)
- the instance (SRV, TXT, or ANY)
- the host (A)

For a service-type PTR question it adds SRV, TXT and A as additional records. For an SRV question it adds A.

- **Record TTLs.** SRV and A use a 120 s TTL (`TTL_HOST`). PTR and TXT use 4500 s.
- **Cache-flush bit.** It is set on unique records (SRV, TXT, A), except in goodbyes and legacy responses.
- **Legacy unicast.** If the querier does not use port 5353, the reply is sent straight back to it. It echoes the question section, has no cache-flush bit, and caps TTLs at 10 s (RFC 6762 §6.7).
- **Responses.** Responses not sent from port 5353 are ignored.
- **TXT encoding.** TXT entries are encoded as `key=value` labels, truncated to 255 bytes at a UTF-8 boundary. An empty TXT map becomes a single zero byte.
- **Name decoding.** `_readName` follows compression pointers with a hard limit of 16 jumps. It rejects out-of-range data and returns null, so malformed packets are ignored.

### Lifecycle and threading

`start()` spawns the daemon thread. `stop()` counts down the latch and joins the thread for up to 1 s. The loop's `finally` block closes the link and reports "link down". `_report` posts to the main looper, and only while still running. `AirPlayService` stops the advertiser in `_shutdown`. `_failStart` does not stop it, but the advertiser is created only after `nativeStart` succeeds.

## Operational notes and pitfalls

- **Wi‑Fi and USB are exclusive.** In USB-only mode `NsdManager.register` is never called, so the device is invisible on Wi‑Fi. The USB mode is not a supplement to NSD.
- **IPv4 only.** The USB advertiser supports IPv4 only and publishes a single A record. There is no AAAA support.
- **Port.** The announced port is whatever `nativeStart` bound. `Prefs.SERVER_PORT` is a request, and a port of 0 or less falls back to 7000.
- **Changing advertised capabilities** (PIN, codecs, HLS, mirroring, audio) takes effect only after the server restarts, because TXT records are built once per `nativeStart`. Preferences marked `restart` trigger this automatically.
- **Extension points.** To add a TXT key or change a value, edit `dnssd_register_raop` or `dnssd_register_airplay` in the shim. The Kotlin side passes through whatever the maps contain. To advertise a new service type, add another `MdnsService` in `_startServer`. Both publishers pick it up without changes.
- **Tests.** I found no automated tests for either publisher. Validate with an mDNS browser on the sender network, or on the tethered link for USB mode.
