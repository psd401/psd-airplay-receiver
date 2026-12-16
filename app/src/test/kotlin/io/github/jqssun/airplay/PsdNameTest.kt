// ABOUTME: JVM unit tests for PsdName.resolve, the PSD district rule that picks the AirPlay name.
// ABOUTME: Covers precedence: typed name, persist.psd.room_name, Settings.Global psd_room_name, PSD-<serial>, PSD-<Wi-Fi MAC>, default.
package io.github.jqssun.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class PsdNameTest {
    private val def = "Android AirPlay"

    @Test fun typedNameWins() =
        assertEquals("Room 12", PsdName.resolve("Room 12", "Prop", "Setting", "775TL00TEST00001", def))

    @Test fun typedNameEqualToDefaultCountsAsNotTyped() =
        assertEquals("Prop", PsdName.resolve(def, "Prop", "Setting", "775TL00TEST00001", def))

    @Test fun blankTypedNameCountsAsNotTyped() =
        assertEquals("Prop", PsdName.resolve("  ", "Prop", "Setting", "775TL00TEST00001", def))

    @Test fun propertyBeatsSetting() =
        assertEquals("Prop", PsdName.resolve(null, "Prop", "Setting", "775TL00TEST00001", def))

    @Test fun settingUsedWhenPropertyBlank() =
        assertEquals("Setting", PsdName.resolve(def, " ", "Setting", "775TL00TEST00001", def))

    @Test fun serialUsedWhenNoRoomName() =
        assertEquals("PSD-775TL00TEST00001", PsdName.resolve(def, "", null, "775TL00TEST00001", def))

    @Test fun unknownSerialIsIgnored() =
        assertEquals(def, PsdName.resolve(def, null, null, "unknown", def))

    @Test fun upstreamDefaultWhenNothingSet() =
        assertEquals(def, PsdName.resolve(null, null, null, null, def))

    @Test fun valuesAreTrimmed() =
        assertEquals("Room 7", PsdName.resolve(def, "  Room 7\n", null, null, def))

    // sysfs prints the address lower case with a trailing newline
    private val mac = "00:00:5e:00:53:01\n"  // RFC 7042 documentation address

    @Test fun wifiMacUsedWhenNoSerial() =
        assertEquals("PSD-00005E005301", PsdName.resolve(def, null, null, null, def, mac))

    @Test fun wifiMacUsedWhenSerialUnknownOrBlank() {
        assertEquals("PSD-00005E005301", PsdName.resolve(def, null, null, "unknown", def, mac))
        assertEquals("PSD-00005E005301", PsdName.resolve(def, null, null, " ", def, mac))
    }

    @Test fun twoPanelsWithoutSerialsGetDifferentNames() =
        assertEquals(listOf("PSD-00005E005301", "PSD-00005E005302"),
            listOf(mac, "00:00:5e:00:53:02").map { PsdName.resolve(def, null, null, null, def, it) })

    @Test fun serialBeatsWifiMac() =
        assertEquals("PSD-775TL00TEST00001", PsdName.resolve(def, null, null, "775TL00TEST00001", def, mac))

    @Test fun roomNameBeatsWifiMac() =
        assertEquals("Room 204", PsdName.resolve(def, null, "Room 204", null, def, mac))

    // Android hands apps an all-zero address with first octet 02 in place of a hidden MAC; built here from octets
    private fun octets(vararg o: String) = o.joinToString(":")
    @Test fun placeholderOrMalformedWifiMacFallsBackToDefault() {
        for (bad in listOf(octets("02", "00", "00", "00", "00", "00"), octets("00", "00", "00", "00", "00", "00"), "", "00:00:5e:00:53", "00-00-5e-00-53-01", null))
            assertEquals(def, PsdName.resolve(def, null, null, null, def, bad))
    }

    @Test fun wifiMacIsReadFromTheInterfaceAddressFile() {
        val f = File.createTempFile("address", null).apply { deleteOnExit(); writeText(mac) }
        assertEquals(mac, PsdName.wifiMac(f))
    }

    @Test fun missingInterfaceAddressFileGivesNoMac() =
        assertNull(PsdName.wifiMac(File("/nonexistent/sys/class/net/wlan0/address")))

    @Test fun wifiMacPathIsWlan0() =
        assertEquals("/sys/class/net/wlan0/address", PsdName.WIFI_MAC_PATH)
}
