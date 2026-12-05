package com.avilevi.settingssync.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncControllerTest {

    private class MemoryStore : Store {
        private val map = mutableMapOf<String, Any>()
        override fun getString(key: String): String? = map[key] as? String
        override fun putString(key: String, value: String) { map[key] = value }
        override fun getLong(key: String, default: Long): Long = map[key] as? Long ?: default
        override fun putLong(key: String, value: Long) { map[key] = value }
        override fun getBoolean(key: String, default: Boolean): Boolean =
            map[key] as? Boolean ?: default
        override fun putBoolean(key: String, value: Boolean) { map[key] = value }
    }

    private class FakeEffects : DeviceEffects {
        var dnd = false
        var sleep = false
        var canDnd = true
        var canSleep = true
        var sleepEnterCalls = 0
        var sleepExitCalls = 0
        override fun readDnd(): Boolean? = dnd
        override fun setDnd(value: Boolean): Boolean {
            if (!canDnd) return false
            dnd = value
            return true
        }
        override fun readSleep(): Boolean? = sleep
        override fun setSleep(value: Boolean): Boolean {
            if (!canSleep) return false
            sleep = value
            return true
        }
        override fun canWriteDnd(): Boolean = canDnd
        override fun canWriteSleep(): Boolean = canSleep
        override fun onSleepEnter() { sleepEnterCalls++ }
        override fun onSleepExit() { sleepExitCalls++ }
    }

    private class FakeTransport : StateTransport {
        val pushes = mutableListOf<Pair<SettingKey, FieldState>>()
        override fun push(key: SettingKey, state: FieldState) {
            pushes += key to state
        }
        fun last(key: SettingKey): FieldState? = pushes.lastOrNull { it.first == key }?.second
        fun count(key: SettingKey): Int = pushes.count { it.first == key }
    }

    private lateinit var prefs: MemoryStore
    private lateinit var effects: FakeEffects
    private lateinit var transport: FakeTransport
    private var now = 1_000L

    private fun controller(role: String): SyncController {
        prefs = MemoryStore()
        effects = FakeEffects()
        transport = FakeTransport()
        return SyncController(prefs, effects, transport, role) { now }.also { it.start() }
    }

    @Test
    fun phoneSeedsItsDndOnFirstRun() {
        val c = controller(SyncController.ROLE_PHONE)
        assertEquals(SettingKey.DND, transport.pushes.single().first)
        assertFalse(c.ui.value.dnd)
    }

    @Test
    fun watchSeedsItsBedtimeOnFirstRun() {
        effects = FakeEffects().apply { sleep = true }
        prefs = MemoryStore()
        transport = FakeTransport()
        SyncController(prefs, effects, transport, SyncController.ROLE_WATCH) { now }.start()

        val push = transport.pushes.single()
        assertEquals(SettingKey.SLEEP, push.first)
        assertTrue(push.second.value)
    }

    @Test
    fun userDndChangeIsPublished() {
        val c = controller(SyncController.ROLE_PHONE)
        now += 10
        assertTrue(c.userSetDnd(true))

        assertTrue(effects.dnd)
        assertTrue(c.ui.value.dnd)
        val last = transport.last(SettingKey.DND)!!
        assertTrue(last.value)
        assertEquals(Cause.USER, last.cause)
        assertEquals("phone", last.origin)
    }

    @Test
    fun newerRemoteWinsAndOlderRemoteIsIgnored() {
        val c = controller(SyncController.ROLE_PHONE)
        now = 2_000
        c.applyRemoteDnd(FieldState(true, ts = now + 1, origin = "watch"))
        assertTrue(c.ui.value.dnd)
        assertTrue(effects.dnd)

        c.applyRemoteDnd(FieldState(false, ts = 1_999, origin = "watch"))
        assertTrue(c.ui.value.dnd)
        assertTrue(effects.dnd)
    }

    @Test
    fun applyingRemoteDoesNotEchoBack() {
        val c = controller(SyncController.ROLE_PHONE)
        val before = transport.count(SettingKey.DND)
        c.applyRemoteDnd(FieldState(true, ts = now + 5, origin = "watch"))
        assertEquals(before, transport.count(SettingKey.DND))
    }

    @Test
    fun sleepOnTurnsDndOnAndSleepOffRestoresIt() {
        val c = controller(SyncController.ROLE_PHONE)
        assertFalse(effects.dnd)

        now += 10
        c.userSetSleep(true)
        assertTrue(effects.dnd)
        assertEquals(Cause.SLEEP, transport.last(SettingKey.DND)!!.cause)
        assertTrue(transport.last(SettingKey.DND)!!.value)

        now += 10
        c.userSetSleep(false)
        assertFalse(effects.dnd)
        assertEquals(Cause.SLEEP, transport.last(SettingKey.DND)!!.cause)
        assertFalse(transport.last(SettingKey.DND)!!.value)
    }

    @Test
    fun sleepOffLeavesDndAloneWhenTheUserChangedItWhileAsleep() {
        val c = controller(SyncController.ROLE_PHONE)

        now += 10
        c.userSetSleep(true)
        assertTrue(effects.dnd)

        now += 10
        c.userSetDnd(false)          // deliberate choice during sleep
        assertFalse(effects.dnd)

        now += 10
        c.userSetSleep(false)
        assertFalse(effects.dnd)     // not restored to sleep's "on"
        assertEquals(Cause.USER, transport.last(SettingKey.DND)!!.cause)
    }

    @Test
    fun systemDndChangeIsPublishedAsUserIntent() {
        val c = controller(SyncController.ROLE_PHONE)
        effects.dnd = true          // e.g. Samsung's quick panel
        now += 10
        c.refreshFromSystem()

        assertTrue(c.ui.value.dnd)
        assertTrue(transport.last(SettingKey.DND)!!.value)
        assertEquals(Cause.USER, transport.last(SettingKey.DND)!!.cause)
    }

    @Test
    fun watchAppliesRemoteSleepToItsOwnBedtimeWithoutEchoing() {
        val c = controller(SyncController.ROLE_WATCH)
        val before = transport.count(SettingKey.SLEEP)
        now += 10
        c.applyRemoteSleep(FieldState(true, now, "phone"))

        assertTrue(effects.sleep)
        assertTrue(c.ui.value.sleep)
        // The watch applied the phone's state and did not invent one of its own.
        assertEquals(before, transport.count(SettingKey.SLEEP))
    }

    @Test
    fun failedWatchBedtimeIsCorrectedBack() {
        val c = controller(SyncController.ROLE_WATCH)
        effects.canSleep = false
        now += 10
        c.applyRemoteSleep(FieldState(true, now, "phone"))

        assertFalse(c.ui.value.sleep)
        val corrected = transport.last(SettingKey.SLEEP)!!
        assertFalse(corrected.value)
        assertEquals("watch", corrected.origin)
    }

    @Test
    fun sleepTransitionsRunTheDeviceExtras() {
        val c = controller(SyncController.ROLE_PHONE)
        now += 10
        c.userSetSleep(true)
        now += 10
        c.userSetSleep(false)

        assertEquals(1, effects.sleepEnterCalls)
        assertEquals(1, effects.sleepExitCalls)
    }

    @Test
    fun sleepWritableIsExposedToThePhoneUi() {
        val c = controller(SyncController.ROLE_PHONE)
        assertFalse(c.ui.value.sleepWritable)
        c.setSleepWritable(true)
        assertTrue(c.ui.value.sleepWritable)
    }

    @Test
    fun failedLocalSleepDoesNotPublish() {
        val c = controller(SyncController.ROLE_WATCH)
        effects.canSleep = false
        val before = transport.count(SettingKey.SLEEP)
        now += 10

        assertFalse(c.userSetSleep(true))
        assertFalse(c.ui.value.sleep)
        assertEquals(before, transport.count(SettingKey.SLEEP))
    }
}
