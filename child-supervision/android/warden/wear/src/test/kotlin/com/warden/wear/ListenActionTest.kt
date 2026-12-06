package com.warden.wear

import com.warden.ListenState
import com.warden.models.DeviceDto
import com.warden.wear.ui.ListenAction
import com.warden.wear.ui.listenAction
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The one-button rule on the watch's Listen screen.
 *
 * The phone learned this the expensive way: a button that leads only to a refusal is
 * worse than one that explains itself, and a live session must always offer Stop. The
 * watch is the surface where a parent has the least patience to read a paragraph, so the
 * label has to be the answer.
 */
class ListenActionTest {

    private fun child(
        micReady: Boolean = true,
        micState: String? = null,
        callCapture: Boolean = false,
    ) = DeviceDto(
        deviceId = "child-1",
        role = "child",
        label = "Child",
        online = true,
        micReady = micReady,
        micState = micState,
        callCapture = callCapture,
    )

    private val idle = ListenState()
    private val listening = ListenState(deviceId = "child-1", phase = ListenState.Phase.Listening)
    private val connecting = ListenState(deviceId = "child-1", phase = ListenState.Phase.Connecting)
    private val failed = ListenState(deviceId = "child-1", phase = ListenState.Phase.Failed)

    @Test
    fun `a live session always offers stop`() {
        // Even if the device has vanished from the list, the session exists and must be
        // endable.
        assertEquals(ListenAction.Stop, listenAction(listening, child()))
        assertEquals(ListenAction.Stop, listenAction(listening, null))
    }

    @Test
    fun `connecting is cancellable`() {
        assertEquals(ListenAction.Connecting, listenAction(connecting, child()))
    }

    @Test
    fun `the normal case is listen`() {
        assertEquals(ListenAction.Listen, listenAction(idle, child()))
    }

    @Test
    fun `a child whose phone cannot hold the microphone is unavailable`() {
        assertEquals(ListenAction.Unavailable, listenAction(idle, child(micReady = false)))
    }

    @Test
    fun `a child on a call is named as such`() {
        assertEquals(
            ListenAction.ChildOnCall,
            listenAction(idle, child(micState = "in_call")),
        )
    }

    @Test
    fun `call capture makes a call listenable`() {
        // The capability is a promise to try, not a promise of audio; the server still
        // decides, and the child reports call_blocked if Android silences it.
        assertEquals(
            ListenAction.Listen,
            listenAction(idle, child(micState = "in_call", callCapture = true)),
        )
    }

    @Test
    fun `another app's microphone is named as such`() {
        assertEquals(
            ListenAction.MicrophoneInUse,
            listenAction(idle, child(micState = "in_use")),
        )
    }

    @Test
    fun `call capture also permits an in-use microphone`() {
        assertEquals(
            ListenAction.Listen,
            listenAction(idle, child(micState = "in_use", callCapture = true)),
        )
    }

    @Test
    fun `a failed attempt can be retried while the microphone is available`() {
        assertEquals(ListenAction.Listen, listenAction(failed, child()))
    }

    @Test
    fun `a failed attempt is not offered while the microphone is unavailable`() {
        assertEquals(ListenAction.Unavailable, listenAction(failed, child(micReady = false)))
    }

    @Test
    fun `an unknown device offers nothing`() {
        assertEquals(ListenAction.Unavailable, listenAction(idle, null))
    }

    @Test
    fun `an older child with no live mic state keeps the mic_ready rule`() {
        // Pre-1.14 children report no mic_state. Reading that as "in a call" would block
        // every listen request against a perfectly good phone.
        assertEquals(ListenAction.Listen, listenAction(idle, child(micState = null)))
    }
}
