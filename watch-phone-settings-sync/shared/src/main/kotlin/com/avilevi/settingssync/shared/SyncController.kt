package com.avilevi.settingssync.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What a device can actually do to its own system. The phone implements DND with
 * NotificationManager and has no local Sleep to set; the watch implements both with the
 * Wear SDK's ModeManager, with NotificationManager / Settings.Global fallbacks.
 */
interface DeviceEffects {
    fun readDnd(): Boolean?
    fun setDnd(value: Boolean): Boolean
    fun readSleep(): Boolean?
    fun setSleep(value: Boolean): Boolean
    fun canWriteDnd(): Boolean = true
    fun canWriteSleep(): Boolean = true

    /**
     * Extras tied to Sleep on this device. The phone uses this to enter grayscale
     * while the watch sleeps; the watch has nothing extra.
     */
    fun onSleepEnter() {}
    fun onSleepExit() {}
}

interface StateTransport {
    fun push(key: SettingKey, state: FieldState)
}

/**
 * The synchronisation state machine, identical on both devices.
 *
 * Values are last-writer-wins per field on a wall-clock timestamp; the state is stored
 * before the system is touched so the device's own change callback cannot echo the
 * change back as if a person had made it.
 *
 * Sleep is coupled to DND: entering sleep remembers the current DND value and turns
 * DND on; leaving sleep restores the remembered value — unless DND was changed by
 * someone while asleep, in which case their choice stands. Coupling writes carry
 * [Cause.SLEEP] so the other device can distinguish them from a real toggle.
 */
class SyncController(
    private val store: Store,
    private val effects: DeviceEffects,
    private val transport: StateTransport,
    val role: String,
    private val logger: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
) {
    companion object {
        const val ROLE_PHONE = "phone"
        const val ROLE_WATCH = "watch"

        private const val P_DND = "dnd"
        private const val P_SLEEP = "sleep"
        private const val P_SEEDED = "seeded"
        private const val P_PRE_SLEEP_DND = "pre_sleep_dnd"
        private const val P_DND_TOUCHED = "dnd_touched_in_sleep"

        /**
         * A DND change this soon after Sleep began is treated as part of the sleep
         * transition, not as a person touching DND. Wear's own bedtime mode can move
         * the effective DND filter; without this window that would be recorded as a
         * deliberate change and the wake-up restore would be skipped.
         */
        private const val SLEEP_TRANSITION_MS = 3_000L
    }

    private val _ui = MutableStateFlow(SyncUiState())
    val ui: StateFlow<SyncUiState> = _ui.asStateFlow()

    private var started = false
    private var dnd: FieldState? = readField(P_DND)
    private var sleep: FieldState? = readField(P_SLEEP)
    private var preSleepDnd: Boolean = store.getBoolean(P_PRE_SLEEP_DND, false)
    private var dndTouchedInSleep: Boolean = store.getBoolean(P_DND_TOUCHED, false)
    private var sleepSince: Long = 0L
    private var sleepWritable: Boolean = false

    private fun log(message: String) {
        logger("[$role] $message")
    }

    @Synchronized
    fun start() {
        if (started) return
        started = true

        if (dnd == null) {
            val actual = effects.readDnd() ?: false
            dnd = FieldState(actual, 0L, role, Cause.USER).also { writeField(P_DND, it) }
        }
        if (sleep == null) {
            val actual = effects.readSleep() ?: false
            sleep = FieldState(actual, 0L, role, Cause.USER).also { writeField(P_SLEEP, it) }
        }

        // First install only: converge on the natural owner of each setting. The phone
        // owns the starting DND value; the watch owns the starting bedtime state.
        if (!store.getBoolean(P_SEEDED, false)) {
            store.putBoolean(P_SEEDED, true)
            when (role) {
                ROLE_PHONE -> effects.readDnd()?.let {
                    publishField(SettingKey.DND, FieldState(it, clock(), role, Cause.USER))
                }
                ROLE_WATCH -> effects.readSleep()?.let {
                    publishField(SettingKey.SLEEP, FieldState(it, clock(), role, Cause.USER))
                }
            }
        }

        log("start dnd=${dnd?.value} sleep=${sleep?.value}")
        publishUi()
    }

    /** A change made by the person through our own UI. */
    @Synchronized
    fun userSetDnd(value: Boolean): Boolean {
        val ok = localDnd(value, Cause.USER, publish = true, applyToSystem = true)
        log("userSetDnd($value) -> $ok")
        return ok
    }

    @Synchronized
    fun userSetSleep(value: Boolean): Boolean {
        val ok = localSleep(value, Cause.USER, publish = true, applyLocal = role == ROLE_WATCH)
        log("userSetSleep($value) -> $ok")
        return ok
    }

    /**
     * What the system says right now. Called from the DND listener / mode observers and
     * on resume. Values that match the stored state are no-ops, which is what keeps the
     * app's own writes from being echoed back to the peer.
     */
    @Synchronized
    fun refreshFromSystem() {
        if (!started) return

        val actualDnd = effects.readDnd()
        if (actualDnd != null && actualDnd != dnd?.value) {
            val partOfSleep = sleep?.value == true &&
                sleepSince > 0L && clock() - sleepSince < SLEEP_TRANSITION_MS
            log("system dnd=$actualDnd stored=${dnd?.value} partOfSleep=$partOfSleep")
            localDnd(
                actualDnd,
                if (partOfSleep) Cause.SLEEP else Cause.USER,
                publish = true,
                applyToSystem = false,
            )
        }

        val actualSleep = effects.readSleep()
        if (actualSleep != null && actualSleep != sleep?.value) {
            log("system sleep=$actualSleep stored=${sleep?.value}")
            localSleep(actualSleep, Cause.USER, publish = true, applyLocal = false)
        }

        publishUi()
    }

    /** A DataItem from the other device. The remote state is kept verbatim. */
    @Synchronized
    fun applyRemoteDnd(remote: FieldState) {
        if (!remote.isNewerThan(dnd)) {
            log("remoteDnd ignored value=${remote.value} ts=${remote.ts} local=${dnd?.ts}")
            return
        }

        // A coupling write that arrives after sleep has already ended must not flip DND.
        val s = sleep
        if (remote.cause == Cause.SLEEP && s != null && !s.value && s.ts > remote.ts) {
            log("remoteDnd stale sleep-coupling ignored")
            return
        }

        log("remoteDnd applied value=${remote.value} cause=${remote.cause} origin=${remote.origin}")
        dnd = remote
        writeField(P_DND, remote)
        effects.setDnd(remote.value)
        if (remote.cause == Cause.USER && sleep?.value == true) markDndTouched()
        publishUi()
    }

    @Synchronized
    fun applyRemoteSleep(remote: FieldState) {
        if (!remote.isNewerThan(sleep)) {
            log("remoteSleep ignored value=${remote.value} ts=${remote.ts} local=${sleep?.ts}")
            return
        }

        log("remoteSleep applying value=${remote.value} cause=${remote.cause} origin=${remote.origin}")
        val was = sleep?.value ?: false
        sleep = remote
        writeField(P_SLEEP, remote)

        var applied = true
        if (role == ROLE_WATCH) applied = effects.setSleep(remote.value)

        if (applied) {
            if (!was && remote.value) enterSleep()
            if (was && !remote.value) exitSleep()
        }

        publishUi()

        // The watch could not enter or leave bedtime. Tell the phone the truth rather
        // than leaving it showing a state the watch does not have. If the sleep state
        // cannot be read back, the previous value stands: a failed write changed
        // nothing.
        if (!applied) {
            val correctedValue = effects.readSleep() ?: was
            if (correctedValue != remote.value) {
                log("remoteSleep not applied; correcting to $correctedValue")
                val corrected = FieldState(correctedValue, clock(), role, Cause.USER)
                sleep = corrected
                writeField(P_SLEEP, corrected)
                transport.push(SettingKey.SLEEP, corrected)
                publishUi()
            }
        }
    }

    @Synchronized
    fun setPeerConnected(connected: Boolean) {
        if (_ui.value.peerConnected == connected) return
        publishUi(peerConnected = connected)
    }

    /**
     * Published by the watch. On the phone this is what enables the Sleep switch:
     * the phone can always *ask*, but the watch decides whether Bedtime Mode can
     * actually be written.
     */
    @Synchronized
    fun setSleepWritable(writable: Boolean) {
        if (sleepWritable == writable) return
        sleepWritable = writable
        log("sleepWritable=$writable")
        publishUi()
    }

    fun canWriteSleep(): Boolean = effects.canWriteSleep()

    // ── internals ────────────────────────────────────────────────────────────

    private fun localDnd(
        value: Boolean,
        cause: Cause,
        publish: Boolean,
        applyToSystem: Boolean,
    ): Boolean {
        val previous = dnd
        val state = FieldState(value, clock(), role, cause)
        dnd = state
        writeField(P_DND, state)

        var ok = true
        if (applyToSystem) ok = effects.setDnd(value)

        if (!ok) {
            val actual = effects.readDnd() ?: previous?.value ?: value
            val reverted = FieldState(actual, clock(), role, Cause.USER)
            dnd = reverted
            writeField(P_DND, reverted)
            publishUi()
            return false
        }

        if (publish) transport.push(SettingKey.DND, state)
        if (cause == Cause.USER && sleep?.value == true) markDndTouched()
        publishUi()
        return true
    }

    private fun localSleep(
        value: Boolean,
        cause: Cause,
        publish: Boolean,
        applyLocal: Boolean,
    ): Boolean {
        val previous = sleep
        val was = previous?.value ?: false
        val state = FieldState(value, clock(), role, cause)
        sleep = state
        writeField(P_SLEEP, state)

        var ok = true
        if (applyLocal) ok = effects.setSleep(value)

        if (!ok) {
            val actual = effects.readSleep() ?: previous?.value ?: value
            val reverted = FieldState(actual, clock(), role, Cause.USER)
            sleep = reverted
            writeField(P_SLEEP, reverted)
            publishUi()
            return false
        }

        if (!was && value) enterSleep()
        if (was && !value) exitSleep()

        if (publish) transport.push(SettingKey.SLEEP, state)
        publishUi()
        return true
    }

    private fun enterSleep() {
        preSleepDnd = dnd?.value ?: effects.readDnd() ?: false
        dndTouchedInSleep = false
        sleepSince = clock()
        store.putBoolean(P_PRE_SLEEP_DND, preSleepDnd)
        store.putBoolean(P_DND_TOUCHED, false)
        log("enterSleep preDnd=$preSleepDnd")
        if (!preSleepDnd) sleepSetDnd(true)
        effects.onSleepEnter()
    }

    private fun exitSleep() {
        log("exitSleep touched=$dndTouchedInSleep restore=$preSleepDnd")
        if (!dndTouchedInSleep) sleepSetDnd(preSleepDnd)
        dndTouchedInSleep = false
        sleepSince = 0L
        store.putBoolean(P_DND_TOUCHED, false)
        effects.onSleepExit()
    }

    /** Sleep's own DND writes are tagged so they never count as a user's DND choice. */
    private fun sleepSetDnd(value: Boolean) {
        if (dnd?.value == value) return
        localDnd(value, Cause.SLEEP, publish = true, applyToSystem = true)
    }

    private fun markDndTouched() {
        if (dndTouchedInSleep) return
        dndTouchedInSleep = true
        store.putBoolean(P_DND_TOUCHED, true)
    }

    private fun publishField(key: SettingKey, state: FieldState) {
        when (key) {
            SettingKey.DND -> {
                dnd = state
                writeField(P_DND, state)
            }
            SettingKey.SLEEP -> {
                sleep = state
                writeField(P_SLEEP, state)
            }
        }
        transport.push(key, state)
    }

    private fun publishUi(peerConnected: Boolean = _ui.value.peerConnected) {
        _ui.value = SyncUiState(
            dnd = dnd?.value ?: false,
            sleep = sleep?.value ?: false,
            peerConnected = peerConnected,
            canWriteDnd = effects.canWriteDnd(),
            canWriteSleep = effects.canWriteSleep(),
            sleepWritable = sleepWritable,
        )
    }

    private fun readField(key: String): FieldState? {
        val origin = store.getString("${key}_origin") ?: return null
        return FieldState(
            value = store.getBoolean("${key}_value", false),
            ts = store.getLong("${key}_ts", 0L),
            origin = origin,
            cause = runCatching { Cause.valueOf(store.getString("${key}_cause") ?: Cause.USER.name) }
                .getOrDefault(Cause.USER),
        )
    }

    private fun writeField(key: String, state: FieldState) {
        store.putString("${key}_origin", state.origin)
        store.putLong("${key}_ts", state.ts)
        store.putBoolean("${key}_value", state.value)
        store.putString("${key}_cause", state.cause.name)
    }
}
