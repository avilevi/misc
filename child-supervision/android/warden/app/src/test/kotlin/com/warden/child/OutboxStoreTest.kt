package com.warden.child

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.warden.models.LocationPointDto
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The durable queue behind offline location reporting.
 *
 * This is what makes a dead zone survivable: a fix is written here before anything is
 * sent and only deleted once the socket has accepted it. If ordering, deletion or
 * pruning is wrong, the failure shows up as a child whose trail has holes in it — days
 * later, in the field, with no obvious cause.
 */
@RunWith(RobolectricTestRunner::class)
class OutboxStoreTest {

    private lateinit var ctx: Context
    private lateinit var store: OutboxStore

    private var clock = 1_700_000_000_000L

    @Before
    fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        ctx.deleteDatabase("warden_outbox.db")
        store = OutboxStore(ctx)
    }

    @After
    fun tearDown() {
        store.close()
        ctx.deleteDatabase("warden_outbox.db")
    }

    private fun point(lat: Double = 32.0, lon: Double = 34.0, ageMs: Long = 0) =
        LocationPointDto(
            capturedAt = clock - ageMs,
            lat = lat,
            lon = lon,
            accuracyM = 10.0,
            speedMps = 1.5,
            bearingDeg = 90.0,
            batteryPct = 77,
            isCharging = false,
        )

    @Test
    fun `an empty queue is empty`() {
        assertEquals(0, store.count())
        assertTrue(store.peek(10).isEmpty())
    }

    @Test
    fun `enqueued points come back`() {
        store.enqueue(point(lat = 32.1))
        store.enqueue(point(lat = 32.2))

        val queued = store.peek(10)
        assertEquals(2, queued.size)
        assertEquals(32.1, queued[0].second.lat, 0.0001)
        assertEquals(32.2, queued[1].second.lat, 0.0001)
    }

    @Test
    fun `every field survives the round trip`() {
        // The queue is written to SQLite and read back, so a missing column binding
        // would silently drop, say, the battery reading from every offline fix.
        store.enqueue(point())

        val restored = store.peek(1).single().second
        assertEquals(clock, restored.capturedAt)
        assertEquals(32.0, restored.lat, 0.0001)
        assertEquals(34.0, restored.lon, 0.0001)
        assertEquals(10.0, restored.accuracyM!!, 0.0001)
        assertEquals(1.5, restored.speedMps!!, 0.0001)
        assertEquals(90.0, restored.bearingDeg!!, 0.0001)
        assertEquals(77, restored.batteryPct)
        assertEquals(false, restored.isCharging)
    }

    @Test
    fun `null fields survive the round trip`() {
        store.enqueue(
            LocationPointDto(capturedAt = clock, lat = 1.0, lon = 2.0)
        )

        val restored = store.peek(1).single().second
        assertEquals(null, restored.accuracyM)
        assertEquals(null, restored.speedMps)
        assertEquals(null, restored.batteryPct)
        assertEquals(null, restored.isCharging)
    }

    @Test
    fun `peek returns points in capture order, oldest first`() {
        // Order matters: the trail is drawn from this, and a flush replays it. Returning
        // them out of order would draw the child's route backwards.
        store.enqueue(point(lat = 3.0, ageMs = 0))
        store.enqueue(point(lat = 1.0, ageMs = 20_000))
        store.enqueue(point(lat = 2.0, ageMs = 10_000))

        val order = store.peek(10).map { it.second.lat }
        assertEquals(listOf(1.0, 2.0, 3.0), order)
    }

    @Test
    fun `peek honours the limit`() {
        repeat(10) { store.enqueue(point(ageMs = it * 1000L)) }
        assertEquals(3, store.peek(3).size)
    }

    @Test
    fun `deleting removes exactly the rows named`() {
        repeat(5) { store.enqueue(point(ageMs = it * 1000L)) }

        val first = store.peek(10).take(2)
        store.delete(first.map { it.first })

        val remaining = store.peek(10)
        assertEquals(3, remaining.size)
        assertEquals(0, store.count() - remaining.size)
        // And the survivors are the ones that were not named.
        assertTrue(remaining.none { it.first == first[0].first })
        assertTrue(remaining.none { it.first == first[1].first })
    }

    @Test
    fun `deleting an empty list is harmless`() {
        store.enqueue(point())
        store.delete(emptyList())
        assertEquals(1, store.count())
    }

    @Test
    fun `the queue survives being reopened`() {
        // The whole point is durability across a process death — if this fails the
        // outbox is just an expensive in-memory list.
        store.enqueue(point(lat = 32.5))
        store.close()

        val reopened = OutboxStore(ctx)
        try {
            assertEquals(1, reopened.count())
            assertEquals(32.5, reopened.peek(1).single().second.lat, 0.0001)
        } finally {
            reopened.close()
        }
    }

    @Test
    fun `the queue is bounded, dropping the oldest first`() {
        // A phone offline for a week would otherwise accumulate tens of thousands of
        // rows. Past the cap the oldest fixes are worth less than the disk they take.
        //
        // A small cap here rather than the real 20,000: the behaviour under test is
        // "what gets dropped", and inserting twenty thousand rows to observe it would
        // make the suite slow enough that people stop running it.
        store.close()
        val capped = OutboxStore(ctx, maxRows = 10)

        try {
            // 15 points, one minute apart, newest last.
            for (i in 1..15) {
                capped.enqueue(point(lat = i.toDouble(), ageMs = (15 - i).toLong() * 60_000L))
            }

            val count = capped.count()
            assertTrue("queue should be capped near 10, was $count", count <= 10)

            // The newest points survived and the oldest were dropped.
            val surviving = capped.peek(100)
            assertTrue("something survived", surviving.isNotEmpty())
            assertTrue(
                "the oldest points should have been dropped, lowest surviving lat=${surviving.first().second.lat}",
                surviving.first().second.lat >= 6.0
            )
            assertEquals(
                "and the newest point is still there",
                15.0,
                surviving.last().second.lat,
                0.0001
            )
        } finally {
            capped.close()
        }
    }
}
