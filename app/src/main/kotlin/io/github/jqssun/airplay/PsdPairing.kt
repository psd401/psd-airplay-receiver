// ABOUTME: PSD district build: opt-in switch that advertises AirPlay without feature bit 27 ("supports legacy pairing").
// ABOUTME: With the bit off a sender skips /pair-setup and /pair-verify; set persist.psd401.airplay.legacy_pairing=0 to try it.
package io.github.jqssun.airplay

object PsdPairing {
    const val PROP = "persist.psd401.airplay.legacy_pairing"
    const val LEGACY_PAIRING_BIT = 27
    const val LEGACY_PAIRING_MASK = 1L shl LEGACY_PAIRING_BIT

    // only "0" drops the bit; unset or anything else keeps today's advertisement.
    // A PIN needs pair-setup-pin and pair-verify, so UxPlay keeps the bit on with -pin (uxplay.cpp) and so do we.
    fun advertiseLegacyPairing(prop: String?, requirePin: Boolean): Boolean =
        requirePin || prop?.trim() != "0"

    fun advertiseLegacyPairing(requirePin: Boolean): Boolean =
        advertiseLegacyPairing(PsdName.prop(PROP), requirePin)
}
