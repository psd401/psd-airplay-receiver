# psd-airplay-receiver: AirPlay receiver for PSD401 classroom panels

PSD401's fork of [jqssun/android-airplay-server](https://github.com/jqssun/android-airplay-server): a Kotlin Android app over the UxPlay C library through JNI. PSD runs it on Promethean ActivPanel AP7-B75 classroom panels. Owner: GitHub user `reeseherber`.

## Upstream and syncing

- Remotes: upstream is `jqssun/android-airplay-server`, the fork is `psd401/psd-airplay-receiver`. Both use `main`.
- Sync by merging upstream `main` into a branch off the fork's `main` and opening a PR. Never rebase or force-push `main`.
- UxPlay changes go in numbered patch files under `app/src/main/cpp/patches/UxPlay/`. The `applyUxplayPatches` task in `app/build.gradle.kts` applies them before CMake configures. Never edit or commit inside a submodule under `app/src/main/cpp/third_party/`.
- Keep PSD changes small and in their own files where possible, so upstream merges stay clean.
- Upstream's `.github/workflows/apk.yml` signs and publishes releases with secrets PSD doesn't hold. Here it runs only by hand (`workflow_dispatch`).

## Build and test

- JDK 21. Android SDK with the NDK version named by `ndkVersion` in `app/build.gradle.kts`.
- `./gradlew testDebugUnitTest`: unit tests, no native build, no submodules needed. This is what `psd-ci` runs.
- `git submodule update --init --depth 1`, then `./gradlew assembleDebug`: the full APK, including the native UxPlay, OpenSSL and FFmpeg build for every ABI. Slow on first build.
- A panel has no USB device port, so install over network adb: `adb connect <panel>:5555`, then `adb install -r app/build/outputs/apk/debug/app-debug.apk`.

## Panel target

- Android 11 (API 30), HiSilicon Hi3751v811 SoC, 4K touch display. Input is fingers only: no pen, no remote.
- ABIs come from `allAbis` and the `abiFilters` in `app/build.gradle.kts`. Read them there before changing what the APK ships.

## Rules

- Every new code file starts with a 2-line `ABOUTME` comment. Leave upstream files' headers as they are.
- Write a failing test before each feature or fix.
- The repo is public. No secrets, signing keys, internal IPs, hostnames, panel serials or personal emails in files or commits. `local.properties` and `*.jks` stay out of git (`.gitignore`).
- The license stays GPL-3.0, upstream's `LICENSE`. Don't relicense or add MIT headers.
- Work through PRs to `main`. `psd-ci`, `security-scan` and `claude-review` run on every PR.

## CI

- `psd-ci.yml` runs the unit tests and rolls them into the org `psd-ci` check. `security-scan.yml`, `claude-review.yml` and `openwiki.yml` call the PSD401/.github reusables.
- Every `uses:` is pinned to a full commit SHA with a version comment. Dependabot keeps the pins, gradle dependencies and submodules current.
- `.openwikiignore` keeps the third-party sources and UxPlay patches out of the wiki.
