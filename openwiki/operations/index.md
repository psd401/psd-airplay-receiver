# Files

- [Build and Native Toolchain](build-and-native-toolchain.md) - How the Android app and its native UxPlay, OpenSSL, FFmpeg and libplist code are built with Gradle and CMake, including ABI selection, build types (debug, release, sanitize), signing, submodules and installing the APK on classroom panels.
- [Debugging and Configuring on Panels](debugging-on-panels.md) - How to install the PSD build on a Promethean panel over network adb, read the psd-airplay logcat tag, change settings with SettingsReceiver broadcasts, set the PSD system properties, and what the panel hardware rules out.
- [UxPlay Patches and Upstream Sync](uxplay-patches-and-upstream-sync.md) - How PSD's numbered UxPlay patch series is applied by the applyUxplayPatches Gradle task, what each of the eight patches is for, the rules for submodules, and how to merge upstream main into the fork without rebasing.
