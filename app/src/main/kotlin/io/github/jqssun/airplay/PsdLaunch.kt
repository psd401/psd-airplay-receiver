// ABOUTME: PSD district build: decides when the receiver brings its screen to the front over PSD401 Home.
// ABOUTME: A PIN or stream from a connected sender does, once per connected period; a bare connection or a start with no sender (boot, airplaywatch) does not.
package io.github.jqssun.airplay

class PsdLaunch {
    enum class Event { CONNECTED, PIN, MIRROR, VIDEO, AUDIO, ALL_DISCONNECTED }

    private var launched = false
    // a PIN or stream only counts while a sender is connected, so the boot and watchdog starts never raise the screen
    private var connected = false

    // enabled is the launch_on_connect setting; callbacks arrive on native threads
    @Synchronized
    fun shouldLaunch(event: Event, enabled: Boolean): Boolean = when (event) {
        Event.CONNECTED -> {
            connected = true
            false
        }
        Event.ALL_DISCONNECTED -> {
            connected = false
            launched = false
            false
        }
        else -> (enabled && connected && !launched).also { if (it) launched = true }
    }
}
