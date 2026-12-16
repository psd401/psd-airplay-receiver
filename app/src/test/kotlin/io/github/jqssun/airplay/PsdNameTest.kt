// ABOUTME: JVM unit tests for PsdName.resolve, the PSD district rule that picks the AirPlay name.
// ABOUTME: Covers precedence: typed name, persist.psd.room_name, Settings.Global psd_room_name, PSD-<serial>, default.
package io.github.jqssun.airplay

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
