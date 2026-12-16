// ABOUTME: PSD district build: the check BootReceiver makes before it starts the receiver at boot.
// ABOUTME: The image copy cannot link libairplay_native (T-105), so it skips the start instead of crashing; psd-firstboot.sh starts the /data copy.
package io.github.jqssun.airplay

object PsdBoot {
    // load is System.loadLibrary in the app; tests pass their own
    fun nativeLoads(load: (String) -> Unit = System::loadLibrary): Boolean = try {
        load("airplay_native")
        true
    } catch (e: UnsatisfiedLinkError) {
        false
    }
}
