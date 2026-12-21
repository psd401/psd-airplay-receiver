---
type: operations guide
title: UxPlay Patches and Upstream Sync
description: How PSD's numbered UxPlay patch series is applied by the applyUxplayPatches Gradle task, what each of the eight patches is for, the rules for submodules, and how to merge upstream main into the fork without rebasing.
tags: [uxplay, patches, submodules, gradle, upstream-sync, git, fork, hls]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-79b37831c9c81206da1d88ec
    resource: repo://.github/dependabot.yml
  - id: openwiki-source-ed77bc20b48d193bace3dde6
    resource: repo://.gitmodules
  - id: openwiki-source-8037e2358a2c4f9b2c722a11
    resource: repo://AGENTS.md
  - id: openwiki-source-3bfcb28142050978edf94754
    resource: repo://app/build.gradle.kts
  - id: openwiki-source-cacddbecf80ecf0d672a09a6
    resource: repo://app/src/main/cpp/android_raop_callbacks.c
  - id: openwiki-source-2292d00bcf70f3ad86b30688
    resource: repo://app/src/main/cpp/CMakeLists.txt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# UxPlay Patches and Upstream Sync

The receiver's protocol engine is UxPlay, vendored as a git submodule. PSD401 needs changes to it, mostly HLS playback and sender-compatibility fixes. The repo never edits the submodule. It keeps those changes as an ordered series of `.patch` files and re-applies them on every native build. This page covers that series, the submodule rules, and how to sync with the upstream app repo. For the rest of the fork's additions, see [PSD Fork Customizations](../concepts/psd-fork-customizations.md). For the build that triggers the patch step, see [Build and Native Toolchain](./build-and-native-toolchain.md). For the playback flow that depends on the HLS patches, see [HLS Video Playback and Download](../workflows/hls-video-playback.md).

> **Visibility note.** `.openwikiignore` excludes `app/src/main/cpp/patches/**` and the third-party sources from this wiki, so the patch bodies were not available when this page was written. The patch list below comes from the file names tracked in the repo and from the native callbacks that consume the patched hooks. Read the `.patch` files themselves before changing one.

## Rules

- **Never edit or commit inside `app/src/main/cpp/third_party/`.** That includes `UxPlay`, `libplist`, `openssl-cmake` and `ffmpeg`. A change to UxPlay is a new or amended patch under `app/src/main/cpp/patches/UxPlay/`.
- **Patches are numbered** (`0001-…` to `0008-…`). Application order is the sorted file name, so the numeric prefix is the order.
- **Keep PSD changes small and in their own files** where possible, so upstream merges stay clean. Patches follow the same idea for C code: the PSD-owned callbacks live in `android_raop_callbacks.c` and `native_bridge.cpp`, and the patch series is only for what cannot be done from outside UxPlay.
- **Never rebase or force-push `main`.** Upstream is synced by merge (see below).

## How the series is applied

The Gradle task `applyUxplayPatches` is registered in `app/build.gradle.kts`, and every task whose name starts with `configureCMake` depends on it. A native build therefore always runs it first.

```mermaid
flowchart TD
    A["configureCMake task starts"] --> B["list patches/UxPlay/*.patch, sorted"]
    B --> C["git apply --numstat on each patch"]
    C --> D["collect the distinct touched file paths"]
    D --> E["git checkout -- touched files"]
    E --> F["git apply --unidiff-zero each patch in order"]
    F --> G["CMake configures and compiles patched UxPlay"]
    C -.->|"git exits non-zero"| X["build fails with git output"]
    F -.->|"git exits non-zero"| X
```

The flow runs inside `third_party/UxPlay` through `git -C`. Key properties:

- **Idempotent.** Before applying anything, the task reverts every file any patch touches back to the pinned submodule commit. Re-running the build does not stack patches twice.
- **Order matters.** Patches are applied one after another on the same files, so each must apply cleanly on top of the previous ones. A patch written against pristine upstream that overlaps an earlier patch fails.
- **`--unidiff-zero`** lets patches carry zero lines of context. That makes patches small but also means they depend on exact line positions, so a UxPlay bump can break them.
- **Fail fast.** The helper `check`s each git exit code and raises a build error that includes git's output. A patch that no longer applies stops the build at configure time, not at link time.
- **The submodule is left dirty** after a build. That is expected. Do not commit it, and do not stage the submodule pointer by accident when you commit.
- The patch list is read with `listFiles` on `.patch` extension only, so anything else in that directory is ignored, and a missing directory would crash the task.

PR CI does not catch a broken patch. `psd-ci` runs only `./gradlew testDebugUnitTest`, which does not run native configuration. After touching `patches/`, `third_party/` or `CMakeLists.txt`, run `./gradlew assembleDebug -Pabis=arm64-v8a` locally with submodules initialised.

## The patch series

| Patch | Area |
| --- | --- |
| `0001-fix-hls-playlist-crash` | Fixes a crash while handling HLS playlists. |
| `0002-fix-uaf-on-playlist-refresh` | Fixes a use-after-free when a playlist is refreshed. |
| `0003-refresh-live-media-playlists-on-demand` | Refreshes live media playlists when the player asks for them. |
| `0004-video-sender-compat` | Compatibility for video senders. |
| `0005-signal-video-reset-on-abandoned-play-connection` | Reports a video reset when the `/play` connection is abandoned. |
| `0006-keep-session-on-ble-discovery-query` | Keeps the session alive when a BLE discovery query arrives. |
| `0007-hold-play-response-only-for-direct-urls` | Limits holding back the `/play` response to direct URLs. |
| `0008-report-mirror-size-on-every-codec-packet` | Reports the mirror video size on every codec packet. |

The descriptions are inferred from the patch file names only, so confirm details in the patch itself. By name, `0001` to `0003` concern HLS playlist handling, which the Media3 player reaches through UxPlay's httpd. The rest adjust sender-facing protocol behavior.

### How the patched hooks show up in PSD code

The patches change UxPlay, but PSD's callbacks in `android_raop_callbacks.c` consume the hooks. The patch bodies are not visible here, so the mapping from patch to callback below is an inference from the patch names. These are the places where a patch and the bridge are likely to need to stay in step:

- **Reset signalling (`0005`).** `_video_reset` handles `RESET_TYPE_HLS_SHUTDOWN`, `RESET_TYPE_HLS_EOS` (both stop playback) and `RESET_TYPE_HLS_CONN_CLOSED`. For the last one it stops only when the player is ready and `rate <= 0`, because a rate of 0 also occurs while buffering. `_conn_reset` forwards a connection reset reason to Kotlin.
- **Holding `/play` (`0007`).** `_video_wait_ready` blocks the `/play` response for at most 10 seconds until Kotlin pushes a ready snapshot, so self-driven senders such as macOS latch the real duration. `_video_play` clears the ready flag first.
- **Mirror size (`0008`).** `_video_set_codec_and_size` forwards the source and target size through `onVideoSize`, and returns `-1` to reject H.265 when it is disabled.
- **Playlist removal.** `on_video_playlist_remove` is answered from the current playback position (`_video_playlist_remove`).
- **Playback info.** `_video_acquire_playback_info` fills UxPlay's `playback_info_t` from the Kotlin-pushed snapshot on the httpd thread.

See [Native Bridge and Callbacks](../architecture/native-bridge-and-callbacks.md) for the full handshake. Treat any change to these callback signatures as a coordinated change with the patch that supplies the hook.

## Submodules

`.gitmodules` pins four shallow submodules under `app/src/main/cpp/third_party/`:

| Submodule | Upstream URL |
| --- | --- |
| `UxPlay` | `https://github.com/FDH2/UxPlay.git` |
| `libplist` | `https://github.com/libimobiledevice/libplist.git` |
| `openssl-cmake` | `https://github.com/viaduck/openssl-cmake.git` |
| `ffmpeg` | `https://github.com/FFmpeg/FFmpeg.git` |

All four are `shallow = true`, so initialise them with `git submodule update --init --depth 1`. Dependabot's `gitsubmodule` ecosystem proposes bumps weekly with a 7-day cooldown, alongside the `github-actions` and `gradle` ecosystems.

### Bumping UxPlay safely

A submodule bump moves the base the patches apply to, so a Dependabot PR for UxPlay is not safe to merge on a green unit-test check alone.

1. Check out the PR with submodules and run `./gradlew assembleDebug -Pabis=arm64-v8a`. `applyUxplayPatches` fails first if a patch no longer applies.
2. If a patch fails, fix it in place. Reset the patched files in the submodule, apply the patches before the broken one, edit the files, and regenerate that one patch against the new base. Keep its number, so the order does not change. If upstream UxPlay now includes the fix, delete the patch. Gaps in numbering are harmless, because the order is only the sorted file name.
3. New patches take the next number and must apply after all earlier ones.
4. Check `CMakeLists.txt`. The UxPlay source lists there are explicit, so a file added upstream is not compiled until it is listed.
5. Check that the C API the bridge uses (`raop_callbacks_t` fields such as `on_video_wait_ready`, `video_reset`, `report_client_request`) still exists with the same signatures.

## Syncing the app from upstream

The repo is a fork of `jqssun/android-airplay-server`. Both upstream and the fork (`psd401/psd-airplay-receiver`) use `main`. The sync procedure from `AGENTS.md`:

1. Add or fetch the upstream remote.
2. Branch off the fork's `main`.
3. **Merge** upstream `main` into that branch. Do not rebase.
4. Resolve conflicts, then run the unit tests and a native build.
5. Open a PR to `main`. `psd-ci`, `security-scan` and `claude-review` run on every PR.

Never rebase or force-push `main`. A merge keeps the PSD commits and their history intact, and it makes each sync a reviewable PR.

Where conflicts tend to come from:

- **`app/build.gradle.kts`** holds the `applyUxplayPatches` task and the `configureCMake*` dependency. Keep both when taking upstream edits to the file.
- **Hooks in upstream files.** `AirPlayService.kt`, `BootReceiver.kt`, `MainScreen.kt`, `RaopCallbackHandler.kt`, `native_bridge.cpp` and `android_raop_callbacks.c/.h` carry `PSD:` one-line call sites. See the leakage list in [PSD Fork Customizations](../concepts/psd-fork-customizations.md).
- **Submodule pointers.** If upstream moved a submodule to a different commit than the fork pins, re-run the patch build and follow the bump checklist above.
- **Workflows.** Upstream's `.github/workflows/apk.yml` signs and publishes releases with secrets PSD does not hold. Here it runs only by hand (`workflow_dispatch`), so keep that trigger when merging.
- **License.** It stays GPL-3.0. Do not relicense.

## Adding a new patch

1. Initialise the submodule and run a build once, so the earlier patches are applied in the working tree.
2. Edit only the needed UxPlay files in the submodule's working tree.
3. Export the diff of just your change as `NNNN-short-description.patch` (the next number) under `app/src/main/cpp/patches/UxPlay/`. Diff against the state with earlier patches applied, not against pristine upstream.
4. Revert the submodule worktree (`git -C app/src/main/cpp/third_party/UxPlay checkout -- .`). Never commit it.
5. Run `./gradlew assembleDebug -Pabis=arm64-v8a` to confirm the full series applies from a clean state. Per the repo rules, write a failing test first when the behavior can be tested on the JVM. UxPlay C changes cannot be unit-tested there, so put the testable decision logic in a `Psd*` Kotlin file and keep the patch minimal.
6. If the patch adds a log line that the bridge reads, check the privacy rules before forwarding it. A device name must never reach a log.
