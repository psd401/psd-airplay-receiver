// ABOUTME: JVM unit tests for PsdLaunch, the PSD district rule for when the receiver screen comes to the front.
// ABOUTME: A bare connection never does, nor does anything with no sender connected (boot, a watchdog start); a PIN or stream does, once per connected period.
package io.github.jqssun.airplay

import io.github.jqssun.airplay.PsdLaunch.Event
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdLaunchTest {
    @Test fun bareConnectionsNeverLaunch() {
        val l = PsdLaunch()
        repeat(3) { assertFalse(l.shouldLaunch(Event.CONNECTED, true)) }
        assertFalse(l.shouldLaunch(Event.ALL_DISCONNECTED, true))
        assertFalse(l.shouldLaunch(Event.CONNECTED, true))
    }

    @Test fun eachStreamKindOrPinLaunches() {
        for (e in listOf(Event.PIN, Event.MIRROR, Event.VIDEO, Event.AUDIO)) {
            val l = PsdLaunch()
            assertFalse(l.shouldLaunch(Event.CONNECTED, true))
            assertTrue(e.name, l.shouldLaunch(e, true))
        }
    }

    // a PIN, then the mirror it unlocks, then its audio: the screen is brought up once, so a Home tap mid-session sticks
    @Test fun launchesOncePerConnectedPeriod() {
        val l = PsdLaunch()
        assertEquals(listOf(false, true, false, false, false),
            listOf(Event.CONNECTED, Event.PIN, Event.MIRROR, Event.AUDIO, Event.CONNECTED).map { l.shouldLaunch(it, true) })
        assertFalse(l.shouldLaunch(Event.ALL_DISCONNECTED, true))
        assertFalse(l.shouldLaunch(Event.CONNECTED, true))
        assertTrue(l.shouldLaunch(Event.MIRROR, true))
    }

    // boot and the airplaywatch start run the service with no sender connected: nothing may raise the screen over Home
    @Test fun noLaunchWithoutAConnectedSender() {
        val l = PsdLaunch()
        for (e in listOf(Event.PIN, Event.MIRROR, Event.VIDEO, Event.AUDIO)) assertFalse(e.name, l.shouldLaunch(e, true))
        assertFalse(l.shouldLaunch(Event.CONNECTED, true))
        assertFalse(l.shouldLaunch(Event.ALL_DISCONNECTED, true))
        for (e in listOf(Event.PIN, Event.MIRROR, Event.VIDEO, Event.AUDIO)) assertFalse(e.name, l.shouldLaunch(e, true))
    }

    @Test fun launchOnConnectOffNeverLaunches() {
        val l = PsdLaunch()
        assertTrue(Event.entries.none { l.shouldLaunch(it, false) })
        assertFalse(l.shouldLaunch(Event.CONNECTED, true))
        assertTrue(l.shouldLaunch(Event.VIDEO, true))
    }
}
