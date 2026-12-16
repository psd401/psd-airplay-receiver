// ABOUTME: JVM unit tests for PsdBoot, the PSD district check that BOOT_COMPLETED makes before it starts the receiver.
// ABOUTME: A copy whose native library does not link (the image copy, T-105) must skip the start instead of crashing.
package io.github.jqssun.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PsdBootTest {
    @Test fun aCopyWhoseLibraryLinksStarts() {
        val loaded = mutableListOf<String>()
        assertTrue(PsdBoot.nativeLoads { loaded += it })
        assertEquals(listOf("airplay_native"), loaded)
    }

    // the image copy shares the platform linker namespace and gets BoringSSL, which lacks BIO_f_base64
    @Test fun aCopyWhoseLibraryDoesNotLinkSkipsTheStart() {
        assertFalse(PsdBoot.nativeLoads {
            throw UnsatisfiedLinkError("dlopen failed: cannot locate symbol \"BIO_f_base64\" referenced by \"libairplay_native.so\"")
        })
    }
}
