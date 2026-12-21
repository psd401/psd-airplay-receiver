---
type: workflow
title: Boot Autostart
description: How BootReceiver starts the AirPlay receiver at device boot, gated by the boot_auto_start preference and the PsdBoot native-library guard, including the first-boot case on imaged panels.
tags: [boot, autostart, BootReceiver, PsdBoot, boot_auto_start, psd-fork, foreground-service]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-186e96b8d6739f3745947903
    resource: repo://app/src/main/AndroidManifest.xml
  - id: openwiki-source-f68bd42673ba9d0ec9b5b2fb
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/BootReceiver.kt
  - id: openwiki-source-3fafc4af518522c9a38704fe
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/Prefs.kt
  - id: openwiki-source-07d1a6859ea75a19ecb1e2d5
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/PsdBoot.kt
  - id: openwiki-source-8b0b7efe4c05b49a93ebfc10
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/service/AirPlayService.kt
  - id: openwiki-source-b9daa2bdaee39560f7632c32
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/SettingsScreen.kt
  - id: openwiki-source-fd9d626c5142293edd33cc58
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdBootTest.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Boot Autostart

At device boot the app can start the AirPlay receiver on its own, with no UI. Two small classes do this: `BootReceiver` (upstream, with one PSD hook) and `PsdBoot` (PSD fork). The service side is described in [AirPlayService Lifecycle and State](../architecture/airplay-service-lifecycle.md). The fork-wide context is in [PSD Fork Customizations](../concepts/psd-fork-customizations.md).

## Entry point

`BootReceiver` is declared in `AndroidManifest.xml` as an exported, enabled receiver. It filters on `android.intent.action.BOOT_COMPLETED` and `android.intent.action.QUICKBOOT_POWERON`. The app holds `RECEIVE_BOOT_COMPLETED`. `onReceive` also re-checks the action and returns silently for anything else.

## Control flow

```mermaid
flowchart TD
    A["BOOT_COMPLETED or QUICKBOOT_POWERON"] --> B{"boot_auto_start on?"}
    B -- no --> X["return, nothing starts"]
    B -- yes --> C{"PsdBoot.nativeLoads()"}
    C -- "UnsatisfiedLinkError" --> W["Log.w tag PsdBoot, return"]
    C -- loads --> D["startForegroundService with ACTION_START_SERVER"]
    D --> E["AirPlayService.onStartCommand"]
    E --> F["promoteToForeground, then _startServer"]
    F --> G{"state RUNNING?"}
    G -- no --> H["stopSelf"]
    G -- yes --> I["receiver advertised"]
```

The flow shows the receiver's three gates (action, preference, native link) and the service's follow-up.

Steps in `BootReceiver.onReceive`:

1. Ignore any action other than the two boot actions.
2. Read `Prefs.BOOT_AUTO_START` from the `settings` SharedPreferences file. If it is off, return.
3. Call `PsdBoot.nativeLoads()`. If it returns false, log a warning under tag `PsdBoot` that names `applicationInfo.sourceDir`, then return without starting anything.
4. Build an intent for `AirPlayService` with action `AirPlayService.ACTION_START_SERVER` (`io.github.jqssun.airplay.START_SERVER`) and call `ContextCompat.startForegroundService`.

On the service side, `onStartCommand` handles that action by calling `promoteToForeground()` first, because a foreground-service start must promptly show a notification. It then runs `_startServer(ensureServiceStarted = false)`. If the server state is not `RUNNING` afterwards (for example the local-network permission is denied), it calls `stopSelf(startId)`. It returns `START_NOT_STICKY`, so a killed service is not restarted by the system.

## The `boot_auto_start` preference

`Prefs.BOOT_AUTO_START` is a boolean pref with key `boot_auto_start` and default **true**. It is not flagged `restart`, so changing it never restarts a running server. It is read on demand at each boot broadcast. The settings screen shows it as a switch just above "run in background". It can also be changed through the ADB settings interface, which is described in [Settings and Prefs](../concepts/settings-and-prefs.md). Because the default is true, a fresh install autostarts at boot unless the user turns it off.

Do not confuse it with the neighbouring `auto_start` pref (default true), which `MainActivity` reads when the UI opens. `boot_auto_start` applies only to the boot broadcast.

## PsdBoot: native-load guard

`PsdBoot.nativeLoads(load = System::loadLibrary)` calls `load("airplay_native")`. It returns true if that succeeds and false if it throws `UnsatisfiedLinkError`. Any other exception is not caught. The loader is a parameter so unit tests can inject one. In the app it is always `System.loadLibrary`.

The guard exists for imaged panels (PSD districts). A panel image ships a copy of the app in the system partition. On a device with an empty `/data`, that image copy receives `BOOT_COMPLETED` before `psd-firstboot.sh` has installed the copy under `/data`. The comments in the code refer to this as the T-038 and T-105 issues. The image copy runs from `/system`, shares the platform linker namespace, and resolves OpenSSL symbols against the platform's BoringSSL. `libairplay_native.so` therefore fails to link (the test uses `BIO_f_base64`, which BoringSSL lacks). Starting the service would crash on `nativeInit`. The guard turns that crash into a logged skip.

Resulting first-boot sequence on a freshly imaged panel:

1. The image copy gets `BOOT_COMPLETED`. `boot_auto_start` is on by default, but `nativeLoads()` returns false, so the image copy logs the `PsdBoot` warning and does nothing.
2. `psd-firstboot.sh` installs the `/data` copy and starts it. The script is outside this repository; the code comments say it starts the `/data` copy.
3. The `/data` copy's library links, so on later boots its `BootReceiver` passes the guard and starts the service itself.

The guard only decides whether to start. It does not repair the image copy or retry later. Starting the `/data` copy at first boot is the script's job, not this app's.

## Failure modes and invariants

- **Preference off:** nothing happens, with no log line.
- **Library does not link:** one warning under tag `PsdBoot`, no service start. Check `logcat -s PsdBoot` to see which `sourceDir` skipped.
- **Native check ordering:** the preference check runs first, so a device with autostart disabled never touches the library.
- **Local-network permission missing:** the receiver passes both gates, but `_startServer` fails and the service stops itself.
- **Other exceptions from `loadLibrary`:** only `UnsatisfiedLinkError` is treated as "does not link". Anything else would propagate out of `onReceive`.

## Tests

`PsdBootTest` is a JVM unit test with two cases. A loader that succeeds makes `nativeLoads` return true and must be asked for exactly `airplay_native`. A loader that throws `UnsatisfiedLinkError("dlopen failed: cannot locate symbol \"BIO_f_base64\" …")` makes it return false. `BootReceiver` itself has no unit test, so the preference check and the intent are verified only on a device.

## Changing this flow

- To add another pre-start condition, put it in `BootReceiver.onReceive` after the preference check and before `startForegroundService`, and keep it cheap and non-throwing. The receiver runs on the main thread during a boot broadcast.
- To change what starts, edit `AirPlayService.onStartCommand` for `ACTION_START_SERVER`. That action is only sent by `BootReceiver`.
- Keep the `PsdBoot` hook a one-line call site, to limit diffs against upstream. See [UxPlay patches and upstream sync](../operations/uxplay-patches-and-upstream-sync.md).
