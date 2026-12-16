// ABOUTME: JVM unit tests for PsdPairing, the opt-in switch that drops AirPlay feature bit 27 (supports legacy pairing).
// ABOUTME: Covers the prop values that turn it on, that a PIN keeps the bit, and that the bit is mask 0x08000000 of features1.
package io.github.jqssun.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdPairingTest {
    @Test fun unsetPropKeepsTodaysBehavior() {
        assertTrue(PsdPairing.advertiseLegacyPairing(null, requirePin = false))
        assertTrue(PsdPairing.advertiseLegacyPairing("", requirePin = false))
        assertTrue(PsdPairing.advertiseLegacyPairing("\n", requirePin = false))
    }

    @Test fun anyValueButZeroKeepsTodaysBehavior() {
        for (v in listOf("1", "true", "false", "00", "off", "no", " 1 "))
            assertTrue(v, PsdPairing.advertiseLegacyPairing(v, requirePin = false))
    }

    // getprop prints the value with a trailing newline
    @Test fun zeroDropsTheBit() {
        assertFalse(PsdPairing.advertiseLegacyPairing("0", requirePin = false))
        assertFalse(PsdPairing.advertiseLegacyPairing("0\n", requirePin = false))
        assertFalse(PsdPairing.advertiseLegacyPairing(" 0 ", requirePin = false))
    }

    // PIN entry is pair-setup-pin plus pair-verify, so UxPlay turns bit 27 on whenever -pin is set (uxplay.cpp)
    @Test fun requirePinKeepsTheBit() {
        assertTrue(PsdPairing.advertiseLegacyPairing("0", requirePin = true))
        assertTrue(PsdPairing.advertiseLegacyPairing(null, requirePin = true))
    }

    @Test fun bitIsMask0x08000000OfFeatures1() {
        assertEquals(27, PsdPairing.LEGACY_PAIRING_BIT)
        assertEquals(0x08000000L, PsdPairing.LEGACY_PAIRING_MASK)
        // UxPlay lib/dnssdint.h FEATURES_1, and its commented "bit 27 OFF" alternative
        assertEquals(0x527FFEE6L, 0x5A7FFEE6L and PsdPairing.LEGACY_PAIRING_MASK.inv())
    }
}
