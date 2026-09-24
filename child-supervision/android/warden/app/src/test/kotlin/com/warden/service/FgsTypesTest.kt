package com.warden.service

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Guards the single most load-bearing constant in the app.
 *
 * Android validates a foreground service's type set once, at `startForeground()`, and a
 * `microphone` type can never be added to a running service afterwards — only removed.
 * If `FULL` ever stops including it, remote listen-in is dead until someone opens the
 * app on the child's phone, and nothing in the running system reports why.
 *
 * These are cheap assertions guarding an expensive failure.
 */
class FgsTypesTest {

    @Test
    fun `FULL carries every type the service will ever need`() {
        assertTrue("location", FgsTypes.FULL and FgsTypes.LOCATION != 0)
        assertTrue("microphone", FgsTypes.FULL and FgsTypes.MICROPHONE != 0)
        assertTrue("specialUse", FgsTypes.FULL and FgsTypes.SPECIAL_USE != 0)
    }

    @Test
    fun `DEGRADED excludes the microphone and keeps the rest`() {
        // This is the set used by the boot receiver, the post-update receiver, a sticky
        // restart and the watchdog — every path Android refuses a microphone start from.
        // Asking for the microphone here would throw and cost location as well.
        assertFalse(
            "DEGRADED must not request the microphone — the platform refuses it and the " +
                "whole service would fail to start",
            FgsTypes.DEGRADED and FgsTypes.MICROPHONE != 0
        )

        assertTrue("location", FgsTypes.DEGRADED and FgsTypes.LOCATION != 0)
        assertTrue("specialUse", FgsTypes.DEGRADED and FgsTypes.SPECIAL_USE != 0)
    }

    @Test
    fun `FULL and DEGRADED differ only by the microphone`() {
        val difference = FgsTypes.FULL xor FgsTypes.DEGRADED
        assertEquals(
            "the only difference between an armed service and a degraded one is the " +
                "microphone type",
            FgsTypes.MICROPHONE,
            difference
        )
    }

    @Test
    fun `hasMic tracks the microphone bit`() {
        assertTrue(FgsTypes.hasMic(FgsTypes.FULL))
        assertFalse(FgsTypes.hasMic(FgsTypes.DEGRADED))
        assertFalse(FgsTypes.hasMic(0))
    }

    @Test
    fun `the constants match the platform values`() {
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION, FgsTypes.LOCATION)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, FgsTypes.MICROPHONE)
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, FgsTypes.SPECIAL_USE)
    }

    @Test
    fun `FULL matches the foregroundServiceType declared in the manifest`() {
        // The manifest is where the platform reads the allowed set from, so if these two
        // ever disagree, `startForeground` throws at runtime with a message that does
        // not mention the real cause.
        //
        // 0x40000088 is what `aapt2 dump xmltree --file AndroidManifest.xml` reports for
        // the built APK, and `build-and-publish.sh` prints it on every release. If this
        // assertion fails, one of the two has been changed without the other.
        val expectedFromManifest = 0x40000088
        assertEquals(
            "MonitorService's android:foregroundServiceType and FgsTypes.FULL have diverged",
            expectedFromManifest,
            FgsTypes.FULL
        )
    }

    @Test
    fun `specialUse is included because it is the only type without a time cap`() {
        // dataSync would be limited to 6h in any 24h window on Android 15+, which would
        // silently stop monitoring partway through a day. This assertion is really a
        // note-to-self that survives refactoring.
        assertTrue(FgsTypes.FULL and FgsTypes.SPECIAL_USE != 0)
    }

    @Test
    fun `describe renders a readable type set`() {
        assertEquals("none", FgsTypes.describe(0))
        assertEquals("location", FgsTypes.describe(FgsTypes.LOCATION))
        assertEquals("microphone", FgsTypes.describe(FgsTypes.MICROPHONE))
        assertEquals("location|microphone|specialUse", FgsTypes.describe(FgsTypes.FULL))
        assertEquals("location|specialUse", FgsTypes.describe(FgsTypes.DEGRADED))
    }
}
