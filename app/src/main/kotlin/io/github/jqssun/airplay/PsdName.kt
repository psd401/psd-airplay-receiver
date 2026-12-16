// ABOUTME: PSD district build: picks the AirPlay name from OS-level values so imaged panels need no taps.
// ABOUTME: Order: name typed in the app, persist.psd.room_name, Settings.Global psd_room_name, PSD-<serial>, PSD-<wlan0 MAC>, default.
package io.github.jqssun.airplay

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import java.io.File

object PsdName {
    const val ROOM_PROP = "persist.psd.room_name"
    const val ROOM_SETTING = "psd_room_name"
    const val SERIAL_PREFIX = "PSD-"
    // priv_app may read sysfs_net (AOSP android-11.0.0_r1 priv_app.te:85-86); bionic hides the MAC from apps targeting R+
    const val WIFI_MAC_PATH = "/sys/class/net/wlan0/address"
    private val MAC = Regex("[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}")

    // a typed name equal to the upstream default counts as not typed: upstream stores no "unset" marker
    fun resolve(typed: String?, roomProp: String?, roomSetting: String?, serial: String?, default: String,
                wifiMac: String? = null): String {
        typed.clean()?.takeIf { it != default }?.let { return it }
        roomProp.clean()?.let { return it }
        roomSetting.clean()?.let { return it }
        serial.clean()?.takeIf { !it.equals("unknown", ignoreCase = true) }?.let { return SERIAL_PREFIX + it }
        // the whole MAC, so no two panels share the fallback name (AIR-11)
        macHex(wifiMac)?.let { return SERIAL_PREFIX + it }
        return default
    }

    fun resolve(context: Context, typed: String, default: String): String =
        resolve(typed, prop(ROOM_PROP), runCatching { Settings.Global.getString(context.contentResolver, ROOM_SETTING) }.getOrNull(), serial(), default, wifiMac())

    fun wifiMac(file: File = File(WIFI_MAC_PATH)): String? = runCatching { file.readText() }.getOrNull()

    // colon-separated sysfs address -> 12 upper-case hex digits; null for a malformed, all-zero or Android placeholder address
    private fun macHex(mac: String?): String? = mac.clean()?.takeIf { MAC.matches(it) }?.replace(":", "")?.uppercase()
        ?.takeIf { it != "000000000000" && it != "020000000000" }

    private fun String?.clean() = this?.trim()?.takeIf { it.isNotEmpty() }

    // getprop subprocess: public API on every SDK level; SELinux still decides what an app may read
    internal fun prop(key: String): String? = runCatching {
        val p = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
        p.inputStream.bufferedReader().use { it.readText() }.also { p.waitFor() }
    }.getOrNull()

    // Build.getSerial needs READ_PHONE_STATE (API 26-28) or READ_PRIVILEGED_PHONE_STATE (API 29+)
    @SuppressLint("HardwareIds", "MissingPermission")
    private fun serial(): String? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Build.getSerial() else @Suppress("DEPRECATION") Build.SERIAL
    }.getOrNull().clean()?.takeIf { !it.equals("unknown", ignoreCase = true) } ?: prop("ro.serialno")
}
