---
type: testing guide
title: Unit Tests and CI
description: How the fork's JVM unit tests for the Psd* classes work, the test-first rule, and the GitHub workflows (psd-ci, security-scan, claude-review, openwiki, manual apk) with SHA pinning and Dependabot.
tags: [testing, ci, github-actions, unit-tests, dependabot, psd-fork]
verified:
  - by: openwiki/0.7.2
    at: 2026-12-21T08:15:36.132Z
sources:
  - id: openwiki-source-79b37831c9c81206da1d88ec
    resource: repo://.github/dependabot.yml
  - id: openwiki-source-f0c272c805cc690300fcaea4
    resource: repo://.github/workflows/apk.yml
  - id: openwiki-source-a2f4abc06f837a45024baadd
    resource: repo://.github/workflows/claude-review.yml
  - id: openwiki-source-6d3ac2bdfb0e76882a670989
    resource: repo://.github/workflows/openwiki.yml
  - id: openwiki-source-e63bde7e93caef957f70314b
    resource: repo://.github/workflows/psd-ci.yml
  - id: openwiki-source-2ec11422580d5c42b11b6396
    resource: repo://.github/workflows/security-scan.yml
  - id: openwiki-source-e119253b3c3737247dc63f2a
    resource: repo://.openwikiignore
  - id: openwiki-source-8037e2358a2c4f9b2c722a11
    resource: repo://AGENTS.md
  - id: openwiki-source-3bfcb28142050978edf94754
    resource: repo://app/build.gradle.kts
  - id: openwiki-source-fd9d626c5142293edd33cc58
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdBootTest.kt
  - id: openwiki-source-1287c86f482cc715163f38e7
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdConnectionLogTest.kt
  - id: openwiki-source-3e13d3a628e5857854d97826
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdLaunchTest.kt
  - id: openwiki-source-f52f21a4f1c101e185e35b58
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdNameTest.kt
  - id: openwiki-source-9c8d02d0b855a49efefe3493
    resource: repo://app/src/test/kotlin/io/github/jqssun/airplay/PsdPairingTest.kt
generated: { by: "openwiki/0.7.2", at: "2026-12-21T08:15:36.132Z" }
---

# Unit Tests and CI

The PSD fork keeps its own logic in small `Psd*` Kotlin classes (see [PSD Fork Customizations](../concepts/psd-fork-customizations.md)). These classes are written so they can be tested on a plain JVM, and the pull-request pipeline runs those tests plus several org-level checks. This page covers what the tests cover, how to run them, and what each workflow does.

## Running the unit tests

```
./gradlew testDebugUnitTest
```

- **No native build, no submodules.** `testDebugUnitTest` compiles the Kotlin and runs JVM tests only. It triggers no CMake task, so the UxPlay, OpenSSL and FFmpeg build is skipped. The native build is described in [Build and Native Toolchain](../operations/build-and-native-toolchain.md). `AGENTS.md` states the same: no native build, no submodules needed, and this is what `psd-ci` runs.
- **Toolchain needed:** JDK 21 and the Android SDK. AGP 9 and Gradle 9 run on JDK 21.
- The only test dependency declared in `app/build.gradle.kts` is `testImplementation(libs.junit)`. Tests use plain JUnit 4 (`org.junit.Test`, `Assert`), with no Android framework, Robolectric or mocking library.
- Tests live in `app/src/test/kotlin/io/github/jqssun/airplay/`, one file per `Psd*` class.

### Why the Psd classes are testable

Each class pushes Android and native dependencies out to its callers, so the test passes the values in directly:

- `PsdBoot.nativeLoads` takes the library loader as a lambda. The app passes `System.loadLibrary`, and tests pass their own.
- `PsdName.resolve` takes the typed name, system property, Settings value, serial, default and Wi-Fi MAC as plain arguments.
- `PsdPairing.advertiseLegacyPairing` takes the raw property string and a `requirePin` flag.
- `PsdLaunch.shouldLaunch` takes an `Event` and a launch-on-connect flag.
- `PsdConnectionLog.onNativeLog` takes the log level, message and a timestamp, so tests control time.

When you add new PSD behavior, keep this shape: put the decision in a pure function or class and leave the Android or JNI plumbing in the caller.

## What each test file pins down

| Test | Class under test | What it protects |
| --- | --- | --- |
| `PsdBootTest` | `PsdBoot` | A copy whose native library links starts, and loads `airplay_native`. A copy that throws `UnsatisfiedLinkError` (the image copy sharing the platform linker namespace, which gets BoringSSL without `BIO_f_base64`) skips the start instead of crashing. |
| `PsdNameTest` | `PsdName` | The AirPlay-name precedence: typed name, then `persist.psd.room_name`, then Settings.Global `psd_room_name`, then `PSD-<serial>`, then `PSD-<Wi-Fi MAC>`, then the upstream default. Also trimming, that a typed name equal to the default or blank counts as not typed, that `unknown` or blank serials are ignored, that placeholder or malformed MACs fall back to the default, and that the MAC is read from `/sys/class/net/wlan0/address`. See [Device Naming](../concepts/device-naming.md). |
| `PsdPairingTest` | `PsdPairing` | Only a trimmed `0` drops AirPlay feature bit 27 (mask `0x08000000` of `features1`). Unset, empty or any other value keeps it, and a required PIN always keeps it. See [Legacy Pairing Switch](../concepts/legacy-pairing-switch.md). |
| `PsdLaunchTest` | `PsdLaunch` | A bare connection never brings the receiver to the front. A PIN, mirror, video or audio event does, once per connected period, and never when launch-on-connect is off. |
| `PsdConnectionLogTest` | `PsdConnectionLog` | One summary line per sender connection built from UxPlay log lines, with step timings, `-` for steps that never happened, and end reasons such as `teardown`, `closed`, `error`, `timeout`, `reset`, `server-stop`, `server-disconnect`, `rejected-busy`, `evicted` and `unknown`. Immediate `fail` lines are covered too. See [Connection Logging and Privacy](../concepts/connection-logging-and-privacy.md). |

### Privacy invariants are tested

`PsdConnectionLogTest` treats the FERPA concern as a regression test, not only a design note:

- A device name placed in plist text, the User-Agent, the model, a timing-protocol error, a parse error, a pin line or a connection reset must never appear in any output line (the test asserts no "Jane" or "Doe"), and the model falls back to `unknown`.
- Only constant UxPlay error text is written. An unknown error line becomes `reason="uxplay error"`, and a known constant error such as an invalid `CSeq` is written without the trailing variable text.
- Loopback connections (`127.0.0.1`, `::1`) from the in-app video player are not logged.
- A full connection table (32 entries) evicts the oldest with a summary line ending `end=evicted`, and a reused socket closes the old connection first.

If you change what the connection log emits, update these tests first, because they are the guard that keeps names out of logs.

## Test-first rule

`AGENTS.md` sets two relevant rules: write a failing test before each feature or fix, and start every new code file with a 2-line `ABOUTME` comment (upstream files keep their headers). The test files follow it: each opens with two `// ABOUTME:` lines naming the class under test and the behavior covered. Test names are written as sentences in camelCase, such as `aDeviceNameInTheInputNeverReachesTheOutput`.

## GitHub workflows

All workflows live in `.github/workflows/`. PRs to `main` are the normal path, and `psd-ci`, `security-scan` and `claude-review` run on every PR.

```mermaid
flowchart TD
    PR["Pull request to main"] --> A["android job: testDebugUnitTest"]
    A --> R["psd-ci job: org reusable rollup"]
    PR --> S["security-scan: reusable"]
    PR --> C["claude-review: reusable or skip"]
    Sched["Monday schedule"] --> O["openwiki update"]
    Sched --> S
    Manual["workflow_dispatch"] --> Apk["apk.yml release build"]
```

The diagram shows which events trigger each workflow.

### `psd-ci.yml` (name: CI)

- Trigger: `pull_request` only. A check is not re-run after the merge.
- Job `android` ("android unit tests"): checks out with `submodules: recursive` and `persist-credentials: false`, then runs `JAVA_HOME="${JAVA_HOME_21_X64:?...}" ./gradlew testDebugUnitTest --no-daemon`. It fails fast if the runner has no JDK 21. The timeout is 30 minutes, and a concurrency group per PR number cancels the run when a newer push arrives.
- The submodule checkout is not needed by the unit tests today. The comment says it is kept shallow, as `.gitmodules` asks, for a future native build step.
- `assembleDebug` is deliberately left out of CI, because the native build covers three ABIs and would add a long build without a cache to every PR.
- Job `psd-ci` runs with `if: always()` and `needs: [android]`. It calls the org reusable `PSD401/.github/.github/workflows/reusable-psd-ci.yml`, passing `upstream-results: ${{ needs.android.result }}`, so it fails whenever the gradle job did not pass. `gate: "off"` turns off the reusable's own JS and Python stack, because the repo has no such stack. The runner is `vars.PSD_LINUX_RUNNER` or `github`.

### `security-scan.yml`

Calls `reusable-security-scan.yml`, which runs zizmor, gitleaks over the full history, the LICENSE check and dependency review. It is the only check that also runs on `push` to `main`. It also runs on a weekly schedule (Monday 09:00 UTC cron) and on `workflow_dispatch`. It passes `allowed_spdx: "GNU"`: the license step greps `LICENSE` for each space-separated word, and the GPL-3.0 file's title reads "GNU GENERAL PUBLIC LICENSE" and never spells "GPL-3.0". The fork keeps upstream's GPL-3.0.

### `claude-review.yml`

Runs on PR `opened`, `synchronize`, `ready_for_review` and `reopened`. The `claude-review` job calls `reusable-claude-review.yml` with the `BEDROCK_API_KEY` secret and needs `id-token: write`, which the caller must grant. A PR that Dependabot opened and pushed last, in this repo, goes to the second job instead. That job is also named `claude-review` and calls `reusable-claude-review-skip.yml`, a no-op, so the required check still reports. Dependabot-triggered callers cannot grant `id-token: write` to the reusable, which would give a `startup_failure`.

### `openwiki.yml`

The weekly OpenWiki update (Monday 08:00 UTC cron, plus `workflow_dispatch`) through `reusable-openwiki.yml` with `base_branch: main`. There is no push trigger, because the reusable skips push runs unless asked. The reusable owns the openwiki pin and model. The job only reads with `GITHUB_TOKEN`, and writes use the psd-automation App, via the `PSD_AUTOMATION_APP_PRIVATE_KEY` secret. `.openwikiignore` excludes `app/src/main/cpp/third_party/**` and `app/src/main/cpp/patches/**`, which are upstream code, so the wiki covers only the fork's own sources.

### `apk.yml` (Generate APK, manual)

Upstream's push trigger signed and published releases with the `STORE` and `LOCAL` signing secrets, which this fork does not hold. The fork changed the trigger to `workflow_dispatch` only, and kept the file rather than deleting it so upstream merges stay clean. When run by hand it:

1. Checks out with recursive submodules and reads `versionName` from `app/build.gradle.kts`.
2. Sets up Zulu JDK 21 with no Gradle cache, because a release build that restores a cache can be poisoned (a zizmor finding).
3. Runs `./gradlew assembleRelease bundleRelease` with `SOURCE_DATE_EPOCH` set from the last commit, decoding the keystore and `local.properties` from secrets and deleting them afterwards.
4. Publishes `app-release.apk` and `app-release.aab` to a GitHub release tagged `v<versionName>`, using the only `contents: write` permission in the repo (the workflow default is `permissions: {}`).

It therefore needs the secrets to be configured before it can succeed. The ordinary PR path never runs it.

## SHA pinning and Dependabot

- Every `uses:` is pinned to a full commit SHA with a version comment, such as `actions/checkout@3d3c42e... # v7.0.1`. This includes the PSD401 reusables, pinned by release tag SHA (`v1.19.1` for psd-ci, claude-review and openwiki, `v1.24.8` for security-scan).
- Permissions are least-privilege: top-level `contents: read` (or `{}` for `apk.yml`), with each job granting only what it needs. Checkouts set `persist-credentials: false`.
- `.github/dependabot.yml` runs weekly updates for three ecosystems: `github-actions` (the SHA pins), `gradle` (dependencies) and `gitsubmodule` (the native submodules under `app/src/main/cpp/third_party`). The first two use a 7-day `cooldown`.
- When bumping a reusable, the `uses:` SHA and the version comment must change together. Keep the pin style, since zizmor runs in `security-scan`.

## Practical guidance

- To check a change locally, run `./gradlew testDebugUnitTest`. You need neither `git submodule update --init` nor an NDK.
- A full APK, which needs submodules and the NDK, is a separate step (`./gradlew assembleDebug`) and is not part of CI. See [Build and Native Toolchain](../operations/build-and-native-toolchain.md) and [UxPlay Patches and Upstream Sync](../operations/uxplay-patches-and-upstream-sync.md).
- Changes that only touch native C code or UxPlay patches are not exercised by `psd-ci`.
- Do not put secrets, internal hostnames or panel serials in tests or fixtures. The tests use documentation addresses (`192.0.2.x`, the RFC 7042 MAC `00:00:5e:00:53:01`) and fake serials such as `775TL00TEST00001`, and the repo is public.
