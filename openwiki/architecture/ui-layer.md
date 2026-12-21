---
type: architecture
title: UI Layer (Compose, TV focus, Gestures)
description: How the single-activity Jetpack Compose UI is wired to AirPlayService through a Hilt ViewModel, how it chooses between idle, mirroring, audio and AirPlay-video screens, and how touch gestures and Android TV D-pad focus are handled.
tags: [ui, compose, android-tv, gestures, hilt, viewmodel, picture-in-picture, settings, logs]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-186e96b8d6739f3745947903
    resource: repo://app/src/main/AndroidManifest.xml
  - id: openwiki-source-8b30ba60bbf25c283bd6279c
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/AirPlayApp.kt
  - id: openwiki-source-5d530a3f0a96eb5ea713b620
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/MainActivity.kt
  - id: openwiki-source-28a8f2adca4f71b9bcf717c2
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/gestures/GestureDetectors.kt
  - id: openwiki-source-bed71acb4195490f495763d7
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/gestures/GestureStates.kt
  - id: openwiki-source-64ab63ab3413e1450ee755c1
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/gestures/GestureUi.kt
  - id: openwiki-source-49edd98bf84dfaf6086c2cbf
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/LogsScreen.kt
  - id: openwiki-source-7f34b534370bd9ac4dbeb2d4
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/MainScreen.kt
  - id: openwiki-source-b9daa2bdaee39560f7632c32
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/SettingsScreen.kt
  - id: openwiki-source-de4c35c22fe55c5062dd0bb3
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/Tv.kt
  - id: openwiki-source-5ab66c4bc0961f204e3e8f96
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/TvFocus.kt
  - id: openwiki-source-0ee5e07f4713b4495a7969f9
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/VideoControls.kt
  - id: openwiki-source-b6c23cb5ec00d06d849aeb57
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/ui/VideoSurfaceView.kt
  - id: openwiki-source-de028f5fb52286a85aadd4ac
    resource: repo://app/src/main/kotlin/io/github/jqssun/airplay/viewmodel/MainViewModel.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# UI Layer (Compose, TV focus, Gestures)

The UI is a single-activity Jetpack Compose app. `MainActivity` hosts one root composable, `MainScreen`, which reads everything it displays from `MainViewModel`. The ViewModel is a thin, polled mirror of state owned by `AirPlayService`. See [AirPlay Service Lifecycle](./airplay-service-lifecycle.md) for the service itself and [Settings and Prefs](../concepts/settings-and-prefs.md) for the preference definitions that the settings screen edits.

## Responsibilities and ownership

| Piece | Role |
| --- | --- |
| `MainActivity` (`@AndroidEntryPoint`) | Binds to `AirPlayService`, requests permissions, owns Picture-in-Picture (PiP), keep-screen-on and the auto-stop rule, and calls `setContent`. |
| `MainViewModel` (`@HiltViewModel`) | Holds UI-facing `StateFlow`s, forwards user intents to the bound service, and owns the log buffer and preference flows. |
| `MainScreen` and `ui/*` | Stateless-ish composables that choose a screen and render it. Transient UI state, such as fullscreen, overlay visibility and lock, lives in `remember` inside `MainScreen`. |
| `ui/gestures/*` | Pointer detectors and small state holder classes for the AirPlay video player. |
| `Tv.kt`, `TvFocus.kt` | Android TV detection and D-pad focus helpers. |

`AirPlayApp` is the `@HiltAndroidApp` application class. The ViewModel is obtained with `by viewModels()` in the activity, and it takes `Application` through `@Inject`. The service is not Hilt-injected into the ViewModel. It is handed over through an explicit `ServiceConnection`.

## Service binding and state sync

`MainActivity.onCreate` does the following:

1. It enables edge-to-edge and requests any missing `POST_NOTIFICATIONS` (API 33+) and `ACCESS_LOCAL_NETWORK` permissions.
2. It calls `bindService(..., BIND_AUTO_CREATE)`.
3. It starts coroutines under `repeatOnLifecycle(STARTED)`.
4. It calls `setContent { AirPlayTheme { MainScreen(...) } }`.

When the connection is established, the activity installs `logCallback` and `pinCallback` on the service. It then calls `viewModel.bindService(svc)`, refreshes the foreground service if the server is already `RUNNING`, and runs `_autoStart()`. `_autoStart()` starts the server only when `Prefs.AUTO_START` is set, the server is `STOPPED`, and local-network access is held. On `onDestroy` the callbacks are cleared only if they are still the activity's own, which avoids clobbering a newer activity instance.

State flows service to UI by polling, not by direct flow collection. While the activity is `STARTED`, a loop calls `viewModel.updateFromService()` every 200 ms. That method copies the service's server state, connection count, video aspect and resolution, audio-only flag, mirroring flag, track info, client volume and AirPlay-video playback snapshot into the ViewModel's own `MutableStateFlow`s. It collects debug info only when `Prefs.DEBUG_ENABLED` is on.

Intents go the other way through ViewModel methods such as `startServer`, `stopServer`, `toggleVideoPlayPause`, `seekVideoBy`, `setVideoSpeed`, `stopVideoPlayback` and `toggleVideoDownload`. Each forwards to `service?.…`, so every call is a silent no-op while the service is unbound.

Video surfaces cross the same boundary. `VideoSurfaceView` reports `Surface` creation and destruction. The ViewModel passes them to `setVideoSurface` and `clearVideoSurface` for mirroring, and to `setVideoPlaybackSurface` and `clearVideoPlaybackSurface` for AirPlay video playback. `VideoSurfaceView` is one shared `AndroidView(SurfaceView)` wrapper used by both paths. It calls `onSurfaceAvailable` from both `surfaceCreated` and `surfaceChanged`. It applies `aspectRatio` unless `applyAspectRatio = false`, in which case the caller sizes it.

### Local-network permission state

`LocalNetworkAccess` (`GRANTED`, `ASK`, `SETTINGS`) is computed in `_syncLocalNetwork` on every `onStart` and after a permission result. The check runs only on newer SDKs, at `CINNAMON_BUN` or later, so it is a no-op on older devices and the state defaults to `GRANTED`. The overview button then reads "Allow" or "Open settings" instead of Start while the server is not running. When access becomes granted, `_autoStart()` fires.

### Activity-level policies

- **Keep screen on.** `FLAG_KEEP_SCREEN_ON` is set only when `Prefs.KEEP_SCREEN_ON` is true and there is at least one connection.
- **Auto-stop.** `onStop` stops the server only if `Prefs.RUN_IN_BACKGROUND` is off, the stop is not a configuration change, the server is `RUNNING` and there are zero connections. The code comments say "never stop mid-session", so an active session is never killed this way.
- **Picture-in-Picture.**
  - The manifest declares `supportsPictureInPicture` and handles most configuration changes itself, with `launchMode="singleTop"`.
  - The PiP aspect ratio comes from the AirPlay-video aspect when video playback is active, otherwise from the mirroring aspect. It is clamped to a ratio between 1/1000 and 2.39.
  - On API 31+ `setAutoEnterEnabled` is kept current by a flow `combine` over server state, connections and aspects.
  - Below API 31, `onUserLeaveHint` enters PiP manually.
  - Auto-PiP applies only when the server is `RUNNING` and `connectionCount > 0`.
  - `isInPip` is a Compose state that `MainScreen` reads to render only the surface.

## Screen selection in `MainScreen`

`MainScreen` is a priority ladder, not a navigation graph.

```mermaid
flowchart TD
    A["MainScreen"] --> B{"videoPlaybackActive or videoSessionPending"}
    B -- yes --> C{"isInPip"}
    C -- yes --> C1["Surface only"]
    C -- no --> C2["AirPlay video player with overlay and gestures"]
    B -- no --> D{"isInPip"}
    D -- yes --> D1["Mirroring surface only"]
    D -- no --> E{"fullscreen"}
    E -- yes --> F["FullscreenVideo"]
    E -- no --> G["Scaffold with tabs Overview, Logs, Settings"]
    G --> H["PIN AlertDialog when pinCode is set"]
```

The diagram shows which top-level UI `MainScreen` renders. It checks the AirPlay video session first, then PiP, then fullscreen mirroring, and finally the tabbed shell.

- **Tabs.** `Tab { OVERVIEW, LOGS, SETTINGS }` is local `remember` state in a Material 3 `NavigationBar`. There is also an `AudioMiniController` above the bar when `audioOnly`, connections are present and the user is off the Overview tab. Tapping it returns to Overview.
- **Overview.**
  - A rounded content area shows one of the following:
    - the now-playing view (cover art, track info, DACP transport, server and client volume sliders), when the sender is in audio-only mode;
    - the mirroring surface, when the server is running and either mirroring is active or `Prefs.IDLE_PREVIEW` is on;
    - a status icon with text for stopped, error, waiting-for-connection or local-network-needed.
  - A card below it shows the resolved server name, a coloured status line and a Start/Stop/Allow button.
  - The content area can also show a debug overlay and a transient resolution label.
- **PIN dialog.** When the service calls `pinCallback`, `MainViewModel.pinCode` becomes non-null and `MainScreen` shows an `AlertDialog`. Fullscreen is exited while a PIN is shown so the dialog is not hidden.
- **Logs.** `LogsScreen` renders `viewModel.logs` in a selectable monospace `LazyColumn` that auto-scrolls to the last item, with export (share intent through a `FileProvider`) and clear actions. The ViewModel caps the buffer at 9999 lines, persists it to `airplay_logs.txt` in `filesDir` on every append, and reloads it on construction.
- **Settings.** `SettingsScreen` is a scrollable column of `viewModel.pref(Prefs.X)` collectors, with writes through `viewModel.set(Prefs.X, value)`. The `pref()` flows are cached `stateIn` conversions of `SharedPreferences` change observation. Sections are Server, Connection, Display, Decode and Developer. The advertise toggles, codec and decoder tuning and audio-buffer options only appear when `Prefs.DEVELOPER_OPTIONS` is on.
  - Text fields commit on Done or on focus loss, and only when the value is valid for the preference's integer `range`. Invalid entries show an error and are not saved.
  - Resolution uses preset chips plus a custom width and height pair.
  - "Launch on connect" needs the overlay permission (`canDrawOverlays` on API 29+). Turning it on without the permission opens the overlay settings screen, or app settings if that screen is missing. The permission is re-checked on `ON_RESUME`.
  - The audio-latency, adaptive-step and cushion controls swap between each other depending on the `AUDIO_AUTO_BUFFER` and `AUDIO_LATENCY_MS` values.

### Fullscreen rules for mirroring

These rules are set by `LaunchedEffect`s in `MainScreen`:

- Auto-fullscreen triggers only on the rising edge of `mirroringActive`. It requires `Prefs.AUTO_FULLSCREEN`, no PIN dialog, and neither audio-only nor AirPlay-video playback. This avoids going fullscreen on the connection count alone, because the session kind is not known until mirroring reports a size.
- Fullscreen is cleared when connections drop to 0 and when AirPlay video playback starts, so it cannot fall through to a stale state later. A manual fullscreen entered over the idle preview is deliberately kept.
- System bars are hidden in fullscreen or on the video screen, with transient-by-swipe behaviour. They are shown again otherwise.
- `FullscreenVideo` hides its PiP and exit buttons 8 s after the last tap.

The code comments warn against `movableContentOf` for the mirroring surface, because reparenting an `AndroidView` across subcompositions crashes. The `video` lambda is therefore recomposed in place in each location.

## AirPlay video player screen

When the service reports an AirPlay video session (`videoPlaybackActive`) or a pending one (`videoSessionPending`), `MainScreen` takes over the whole window as a custom player.

- **Overlay timing.** `videoOverlayTick` from the ViewModel drives visibility. Tick `0` means a fresh session with the overlay hidden. A non-zero tick shows it and, if playing and not scrubbing or downloading, hides it after `VIDEO_OVERLAY_HIDE_MS` (4 s). A pending session keeps the overlay pinned. `MainViewModel.updateFromService` resets tick, speed, skip-silence and scrub state whenever `videoPlaySeq` changes, which covers back-to-back `/play` requests.
- **Optimistic state.**
  - `toggleVideoPlayPause` sets `_videoPlaying` immediately and records the time.
  - For the next 700 ms (`VIDEO_ACTION_SYNC_HOLD_MS`), polled snapshots do not overwrite the playing state, speed or skip-silence, so the icon does not flicker.
  - Scrubbing keeps showing the scrub target until the reported position is within 2 s of it, or 3 s have passed.
- **Orientation.** The activity requests sensor-portrait or sensor-landscape from the video aspect ratio. A manual rotate overrides it until the next video, and the orientation is reset on dispose. Brightness override is cleared on dispose too, because the app has only one activity.
- **Content scaling.** `VideoContentFrame` sizes the surface per `VideoContentScale` (`BEST_FIT`, `STRETCH`, `CROP`, `HUNDRED_PERCENT`) with `requiredSize`, then applies pinch zoom through `graphicsLayer`.
- **Controls.**
  - The top bar has back, title, speed selector, copy URL and download (with progress).
  - The bottom bar has position and duration (tap to toggle remaining time), a seekbar, lock, content scale and PiP when `FEATURE_PICTURE_IN_PICTURE` is present.
  - A locked state hides everything except an unlock button.
  - `BackHandler` stops playback.

## Touch gestures

`VideoPlayerGestures` is a full-size transparent `Box` that stacks independent `pointerInput` blocks. All but the tap block are skipped when the player is not active or the controls are locked.

| Gesture | Handler | Behaviour |
| --- | --- | --- |
| Single tap | `detectTapGestures` | Toggles the overlay. Ignored while a double-tap seek accumulation is showing. |
| Double tap | `TapGestureState` | Zones are left 35% (back 10 s), right 35% (forward 10 s) and middle (play/pause). Repeats accumulate into `seekMillis`. A direction flip restarts the total. The indicator clears after 750 ms. Does nothing until the duration is known. |
| Horizontal drag | `detectHorizontalDragGestures`, `SeekGestureState` | Scrubs at 50 ms per dragged pixel. Shares scrub state with the seekbar. Goes through `startVideoScrub`, `scrubVideoTo` and `endVideoScrub`. |
| Vertical drag | `detectVerticalDragGestures`, `VolumeAndBrightnessGestureState` | The left half changes window brightness and the right half changes `STREAM_MUSIC` volume (the device volume, not the sender's). |
| Pinch | `detectZoomGestures`, `ZoomState` | Zoom is limited to 0.25×–4× and is disabled until the duration is known. |

`GestureDetectors.kt` has custom detectors that differ from the stock Compose ones in a way that matters for coexistence. The drag detectors start only when exactly one pointer is down. The zoom detector gives up as soon as any change is consumed or the pointer count is not exactly two. These two rules stop pinch and drag from fighting. Once past touch slop, each detector consumes the changes it handles.

Gesture helpers are `@Stable` classes created with `remember` in `MainScreen`:

- `ServerVolumeState` listens for `VolumeBroadcast.ACTION` so its indicator follows hardware volume keys, and it shows the system volume UI when a headset is the output.
- `BrightnessState` writes `screenBrightness` on the window, and `clearOverride()` restores it.
- `ZoomState` also cycles content-scale modes and resets on a fresh session.

The audio now-playing view uses `HoldScanButton`. It sends DACP `beginff` or `beginrew` on press and `playresume` on release, through `audioScanBegin` and `audioScanEnd`.

## Android TV focus handling

`isTvDevice()` is true when `FEATURE_LEANBACK` is present or the UI mode is television. The manifest registers `LEANBACK_LAUNCHER` and a banner. TV support does not use a separate UI. The same composables run on both, with D-pad aids layered on.

- **`dpadFocus(shape)`** draws a 2 dp primary-colour border around the focused element. It is applied to nearly every interactive control, such as nav items, chips, switches, icon buttons and sliders.
- **`dpadAdjust(onLeft, onRight)`** intercepts D-pad keys in the preview phase for sliders. Left and right step the value. Up and down are forwarded to `FocusManager.moveFocus`, so the slider does not trap vertical navigation.
- **`focusRing`** (in `TvFocus.kt`) is the circular variant used by `PlayerButton`.
- **`requestFocusUntilLanded`** retries `requestFocus()` once per frame, for up to 10 attempts by default, until a caller-supplied predicate confirms that focus landed. Focus can only land after the target is composed. The overview screen uses `isTv()` to put initial focus on the Start/Stop button.
- **`handlePlayerKeyEvent`** is the decision table for the video player's root key handler. It acts only on `KeyDown`.
  - *Locked:* centre or Enter unlocks if the controls are visible, otherwise it shows them. Any other key shows the controls and is not consumed.
  - *Controls hidden:* left and right seek by 10 s and feed an accumulated "+Ns" indicator that clears after 1 s. Centre and Up/Down reveal the controls.
  - *Controls visible:* navigation goes to normal Compose focus, and centre toggles play/pause only when the play/pause button is focused.
  - *Media keys:* play, pause, play/pause, fast-forward, rewind and stop work in any unlocked state. Stop ends the video session.
  - When the controls become visible, focus moves to the play/pause button, or to the unlock button when locked. When they hide, focus returns to the root focusable so key events keep arriving. While the speed selector is open, the root handler stands down.

## Invariants and gotchas

- ViewModel flows can be up to roughly 200 ms stale, apart from the optimistic video-transport fields described above.
- Actions that need the service silently do nothing when it is unbound (`service?.`).
- `setVideoPlaying` returns early unless `videoPlaybackActive` is true, because a pending session has no local media yet.
- Seek, scrub and zoom gestures are gated on `videoDurationMs > 0`, so they cannot act before the timeline exists.
- The `remember`ed `SurfaceHolder.Callback` in `VideoSurfaceView` captures the lambdas passed at first composition. Callers pass ViewModel-backed lambdas that stay valid.
- Adding a setting means adding a `Pref` (see [Settings and Prefs](../concepts/settings-and-prefs.md)), a `collectAsState` and a `SettingSwitch`, `SettingChips` or `SettingTextField` row in `SettingsScreen`, and the strings. Use `dpadFocus` on any new control so it stays usable on TV.

## Testing

There are no UI or instrumentation tests. The only unit tests under `app/src/test` cover the `Psd*` helpers, so the UI behaviour above is verified by reading and manual use.
