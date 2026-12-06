package com.warden.audio

import android.media.AudioManager
import android.media.MediaRecorder
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The microphone-state decision.
 *
 * This is the rule that stops a parent from opening a session that will only
 * produce silence. It has no Android calls in it, so there is no excuse for not
 * pinning down the cases — especially the one where the app's own recording looks
 * like "another app" and would end every session after a second.
 */
class MicStateTest {

    private fun recording(
        id: Int = 1,
        source: Int = MediaRecorder.AudioSource.MIC,
        silenced: Boolean = false,
    ) = RecordingView(id, source, silenced)

    @Test
    fun `a call wins over every other signal`() {
        assertEquals(
            MicState.IN_CALL,
            MicStateRule.evaluate(AudioManager.MODE_IN_CALL, listOf(recording()), null),
        )
        // VoIP apps use MODE_IN_COMMUNICATION; this is what covers WhatsApp.
        assertEquals(
            MicState.IN_CALL,
            MicStateRule.evaluate(AudioManager.MODE_IN_COMMUNICATION, emptyList(), null),
        )
    }

    @Test
    fun `a normal mode with no recordings is free`() {
        assertEquals(
            MicState.FREE,
            MicStateRule.evaluate(AudioManager.MODE_NORMAL, emptyList(), null),
        )
    }

    @Test
    fun `another recording means in use`() {
        assertEquals(
            MicState.IN_USE,
            MicStateRule.evaluate(AudioManager.MODE_NORMAL, listOf(recording(id = 7)), null),
        )
    }

    @Test
    fun `our own recording is not another app`() {
        assertEquals(
            MicState.FREE,
            MicStateRule.evaluate(AudioManager.MODE_NORMAL, listOf(recording(id = 42)), 42),
        )
    }

    @Test
    fun `an anonymised own recording is subtracted rather than reported busy`() {
        // A non-privileged caller may not get the real session id of a recording.
        // When we know we are recording, one unmatched config is ours.
        assertEquals(
            MicState.FREE,
            MicStateRule.evaluate(AudioManager.MODE_NORMAL, listOf(recording(id = 0)), 42),
        )
    }

    @Test
    fun `a real recording alongside ours is still in use`() {
        val recordings = listOf(recording(id = 42), recording(id = 7))
        assertEquals(MicState.IN_USE, MicStateRule.evaluate(AudioManager.MODE_NORMAL, recordings, 42))
    }

    @Test
    fun `silenced recordings are ignored`() {
        // Another app that the policy has already muted is not holding the mic.
        assertEquals(
            MicState.FREE,
            MicStateRule.evaluate(AudioManager.MODE_NORMAL, listOf(recording(silenced = true)), null),
        )
    }

    @Test
    fun `the hotword source does not make the phone look permanently busy`() {
        assertEquals(
            MicState.FREE,
            MicStateRule.evaluate(AudioManager.MODE_NORMAL, listOf(recording(source = 1999)), null),
        )
    }

    @Test
    fun `virtual call sources are ignored`() {
        val virtual = listOf(
            recording(id = 1, source = MediaRecorder.AudioSource.VOICE_CALL),
            recording(id = 2, source = MediaRecorder.AudioSource.VOICE_UPLINK),
            recording(id = 3, source = MediaRecorder.AudioSource.VOICE_DOWNLINK),
            recording(id = 4, source = MediaRecorder.AudioSource.REMOTE_SUBMIX),
        )
        assertEquals(MicState.FREE, MicStateRule.evaluate(AudioManager.MODE_NORMAL, virtual, null))
    }
}
