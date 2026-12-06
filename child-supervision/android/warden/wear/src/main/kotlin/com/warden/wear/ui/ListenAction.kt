package com.warden.wear.ui

import com.warden.ListenState
import com.warden.models.DeviceDto

/**
 * What the one big button on the watch's Listen screen should be.
 *
 * Pulled out of the composable and made pure so it can be tested on the JVM. The rule
 * mirrors the phone's `DeviceDto.canAttemptListen`, and the failure it prevents is the
 * same one: offering a button that leads only to a refusal, or hiding the fact that the
 * child is on a call behind a label that just says "Listen".
 */
enum class ListenAction {
    Listen,
    Stop,
    Connecting,
    ChildOnCall,
    MicrophoneInUse,
    Unavailable,
}

fun listenAction(state: ListenState, device: DeviceDto?): ListenAction = when {
    // A live session outranks device state: stopping must always be possible.
    state.phase == ListenState.Phase.Listening -> ListenAction.Stop
    state.phase == ListenState.Phase.Connecting -> ListenAction.Connecting

    device == null || !device.micReady -> ListenAction.Unavailable
    device.micInCall && !device.callCapture -> ListenAction.ChildOnCall
    device.micInUse && !device.callCapture -> ListenAction.MicrophoneInUse
    else -> ListenAction.Listen
}
