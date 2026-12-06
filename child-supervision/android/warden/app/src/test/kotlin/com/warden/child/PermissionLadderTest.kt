package com.warden.child

import android.Manifest
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The onboarding order.
 *
 * Each step depends on the one before it, so a reordering is not a cosmetic change:
 * background location cannot be granted before foreground location, and the microphone
 * re-arm can only happen once the service exists. Testing the sequence pins that down
 * where a reader of the code might not notice it.
 */
@RunWith(RobolectricTestRunner::class)
class PermissionLadderTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    @Test
    fun `the child ladder is in the order the platform requires`() {
        val ids = PermissionLadder.childLadder(ctx).map { it.id }

        assertEquals(
            listOf(
                "notifications",
                "location_foreground",
                "microphone",
                "location_background",
                "notification_policy",
                "battery",
                "accessibility_call_capture",
                "oem_autostart",
                "enable",
            ),
            ids
        )
    }

    @Test
    fun `notifications come first`() {
        // Without POST_NOTIFICATIONS the foreground-service notification AND the
        // "restore listening" prompt are both invisible, which turns every later
        // failure into a silent one.
        assertEquals("notifications", PermissionLadder.childLadder(ctx).first().id)
    }

    @Test
    fun `background location comes after foreground location`() {
        val ids = PermissionLadder.childLadder(ctx).map { it.id }
        assertTrue(
            "on API 30+ background location is only reachable once foreground is granted",
            ids.indexOf("location_background") > ids.indexOf("location_foreground")
        )
    }

    @Test
    fun `arming the service is the last step`() {
        // It must be the last thing, and it must happen with the screen open — it is the
        // only moment Android permits acquiring the microphone type.
        val last = PermissionLadder.childLadder(ctx).last()
        assertEquals("enable", last.id)
        assertEquals(StepAction.EnableMonitoring, last.action)
    }

    @Test
    fun `foreground location requests fine and coarse together`() {
        // Asking for fine alone on Android 12+ yields an approximate-only grant, which
        // then contaminates the background grant.
        val step = PermissionLadder.childLadder(ctx).first { it.id == "location_foreground" }
        val permissions = (step.action as StepAction.Runtime).permissions

        assertTrue(permissions.contains(Manifest.permission.ACCESS_FINE_LOCATION))
        assertTrue(permissions.contains(Manifest.permission.ACCESS_COARSE_LOCATION))
    }

    @Test
    fun `background location is a runtime request, not a settings jump`() {
        // Requesting it on API 30+ is what opens the settings page; hard-coding a
        // settings Intent would break the case where the OS still offers the dialog.
        val step = PermissionLadder.childLadder(ctx).first { it.id == "location_background" }
        val action = step.action

        assertTrue("expected a Runtime action", action is StepAction.Runtime)
        assertEquals(
            listOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION),
            (action as StepAction.Runtime).permissions
        )
    }

    @Test
    fun `the manufacturer autostart step is optional`() {
        // A parent must be able to finish onboarding without it; it is recommended, not
        // required, and trapping someone on an OEM screen they cannot find is worse than
        // skipping it.
        val step = PermissionLadder.childLadder(ctx).first { it.id == "oem_autostart" }
        assertFalse(step.isRequired)
    }

    @Test
    fun `the accessibility call-capture step is optional`() {
        // Listening during a call is a bonus, not a requirement for monitoring. A
        // parent who cannot find the accessibility toggle (or whose Android build
        // greys it out) must still be able to finish onboarding.
        val step = PermissionLadder.childLadder(ctx)
            .first { it.id == "accessibility_call_capture" }
        assertFalse(step.isRequired)
    }

    @Test
    fun `every other child step is required`() {
        val optional = PermissionLadder.childLadder(ctx).filter { !it.isRequired }.map { it.id }
        assertEquals(listOf("accessibility_call_capture", "oem_autostart"), optional)
    }

    @Test
    fun `every step has both languages and a rationale`() {
        // A missing translation is invisible until a Hebrew-speaking parent hits that
        // one screen, so it is worth asserting mechanically.
        for (step in PermissionLadder.childLadder(ctx) + PermissionLadder.parentLadder()) {
            assertTrue("${step.id} has no Hebrew title", step.titleHe.isNotBlank())
            assertTrue("${step.id} has no English title", step.titleEn.isNotBlank())
            assertTrue("${step.id} has no Hebrew rationale", step.rationaleHe.isNotBlank())
            assertTrue("${step.id} has no English rationale", step.rationaleEn.isNotBlank())
        }
    }

    @Test
    fun `the parent ladder asks for almost nothing`() {
        // A parent's own phone needs no location, no microphone and no service — asking
        // for them would be both alarming and pointless.
        val steps = PermissionLadder.parentLadder()

        assertEquals(1, steps.size)
        assertEquals("notifications", steps.single().id)
        assertFalse(steps.single().isRequired)

        val permissions = (steps.single().action as StepAction.Runtime).permissions
        assertFalse(permissions.contains(Manifest.permission.ACCESS_FINE_LOCATION))
        assertFalse(permissions.contains(Manifest.permission.RECORD_AUDIO))
    }

    @Test
    fun `the ladder is buildable without any permission granted`() {
        // Guard against a step whose construction itself throws on a fresh install.
        // Robolectric starts with nothing granted, so this is the fresh-install case.
        val steps = PermissionLadder.childLadder(ctx)
        assertEquals(9, steps.size)

        // And every isSatisfied check answers rather than throwing.
        for (step in steps) {
            step.isSatisfied(ctx)
        }
    }
}
