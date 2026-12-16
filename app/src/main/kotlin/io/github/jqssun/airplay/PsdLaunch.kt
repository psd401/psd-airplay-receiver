// ABOUTME: PSD district build: decides when the receiver brings its screen to the front over PSD401 Home.
// ABOUTME: A PIN or a mirror, video or audio stream does, once per connected period; a bare connection (a port probe, a sender's /info fetch) does not.
package io.github.jqssun.airplay

class PsdLaunch {
    enum class Event { CONNECTED, PIN, MIRROR, VIDEO, AUDIO, ALL_DISCONNECTED }

    private var launched = false

    // enabled is the launch_on_connect setting; callbacks arrive on native threads
    @Synchronized
    fun shouldLaunch(event: Event, enabled: Boolean): Boolean = when (event) {
        Event.CONNECTED -> false
        Event.ALL_DISCONNECTED -> {
            launched = false
            false
        }
        else -> (enabled && !launched).also { if (it) launched = true }
    }
}
