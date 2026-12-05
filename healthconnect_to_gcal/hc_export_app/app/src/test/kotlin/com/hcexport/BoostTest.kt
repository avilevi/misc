package com.hcexport

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Boost member-web payload shapes this app depends on. The fixtures mirror
 * the live Power-Club listing and class-info responses (abridged).
 */
class BoostTest {

    private val listing = JSONObject(
        """
        {
          "id": 27432365,
          "startDate": "2026-12-01",
          "startTime": "18:30:00",
          "endTime": "20:00:00",
          "className": "הרמת משקולות בוגרים 18+",
          "guideName": "שירי מילר",
          "brandName": "מועדון ענפי הכוח - רעננה",
          "maxClient": 10,
          "clientRegister": 5,
          "isClientRegistered": false,
          "registrationStatus": 0,
          "waitingListAvailability": true,
          "purchaseAmount": "35.00",
          "section": {"Title": "WEIGHTLIFTING"},
          "isCancelSwitchable": false
        }
        """.trimIndent()
    )

    private val info = JSONObject(
        """
        {
          "id": 27432365,
          "name": "הרמת משקולות בוגרים 18+",
          "start_date": "2026-12-01 18:30:00",
          "end_date": "2026-12-01 20:00:00",
          "coach": "שירי מילר",
          "instructors": [
            {"id": 42763, "name": "שירי מילר",
             "image": "https://login.boostapp.co.il/camera/uploads/small/42763.jpg"}
          ],
          "company_name": "מועדון ענפי הכוח - ניקול רובינוביץ'",
          "address": "המסגר 4, רעננה, ישראל",
          "phone": "055-5639904",
          "price": "35.00",
          "is_class_full": false,
          "user_registration_status": 3,
          "user_registration_id": 987654,
          "registered": 4,
          "registered_max": 10,
          "registered_list": [
            {"id": 1, "name": "ניתאי מסיקה",
             "image": "https://login.boostapp.co.il/camera/uploads/small/1.jpg"},
            {"id": 2, "name": "Abed Abo Jafar", "image": null},
            {"id": 432472528, "name": "אבי לוי", "image": null}
          ],
          "registered_list_waitings": [
            {"id": 3, "name": "דנה כהן", "image": null}
          ],
          "registration_waiting_list_clients_registered": 1,
          "user_registered": true,
          "user_registered_as_waiting": false,
          "cancellation": {
            "code": 3,
            "isLateCancellation": true,
            "cancelDate": "2026-12-01",
            "cancelTime": "15:30"
          },
          "registration_waiting_list_availability": true,
          "unorderable": false,
          "maxClient": 10,
          "clientRegister": 5
        }
        """.trimIndent()
    )

    @Test
    fun `a listing row maps to a class with coach, spots and price`() {
        val cls = BoostClasses.fromListing(listing)!!
        assertEquals(ClassSource.BOOST, cls.source)
        assertEquals(27432365L, cls.classId)
        assertEquals("2026-12-01", cls.date)
        assertEquals("18:30", cls.startTime)
        assertEquals("20:00", cls.endTime)
        assertEquals("הרמת משקולות בוגרים 18+", cls.typeLabel)
        assertEquals("שירי מילר", cls.coach)
        assertEquals(10, cls.maxUsers)
        assertEquals(5, cls.registered)
        assertEquals(5, cls.free)
        assertEquals("35.00", cls.price)
        assertFalse(cls.booked)
    }

    @Test
    fun `class info brings the registration id the listing never has`() {
        val row = BoostClasses.fromListing(listing)!!
        val merged = BoostClasses.mergeDetails(row, info)
        assertTrue(merged.booked)
        assertEquals(987654L, merged.bookingId)
        assertEquals(3, merged.registrationStatus)
        assertEquals("מועדון ענפי הכוח - ניקול רובינוביץ'", merged.location)
        assertEquals("המסגר 4, רעננה, ישראל", merged.address)
        assertEquals("055-5639904", merged.phone)
        assertNotNull(merged.cancellationNote)
        assertTrue(merged.cancellationNote!!.contains("2026-12-01 15:30"))
    }

    @Test
    fun `class info carries the registrant list behind the view-list link`() {
        val merged = BoostClasses.mergeDetails(BoostClasses.fromListing(listing)!!, info)
        assertEquals(
            listOf("ניתאי מסיקה", "Abed Abo Jafar", "אבי לוי"),
            merged.participants.map { it.name },
        )
        assertEquals(listOf("דנה כהן"), merged.standbyNames)
        assertTrue(merged.participants[0].image!!.endsWith("1.jpg"))
        assertNull(merged.participants[1].image)
        assertTrue(merged.coachImage!!.endsWith("42763.jpg"))
        assertEquals(1, merged.standby)
        assertEquals(4, merged.registered)
        assertEquals(10, merged.maxUsers)
        assertEquals(6, merged.free)
        assertEquals("3 registered", ClassText.participantsLine(merged))
    }

    @Test
    fun `a listing without a registration stays unbooked after details`() {
        val plain = JSONObject(info.toString()).apply {
            remove("user_registration_id")
            remove("user_registration_status")
        }
        val merged = BoostClasses.mergeDetails(BoostClasses.fromListing(listing)!!, plain)
        assertFalse(merged.booked)
    }

    @Test
    fun `the studio link accepts a bare token or a full member URL`() {
        assertEquals("67c6eef57a6fe", BoostApi.studioToken(" 67c6eef57a6fe "))
        assertEquals(
            "67c6eef57a6fe",
            BoostApi.studioToken(
                "https://app.boostapp.co.il/boostappindex.php?StudioUrl=67c6eef57a6fe"
            ),
        )
        assertEquals(
            "abc123",
            BoostApi.studioToken("https://app.boostapp.co.il/ClassWeek.php?GetUrl=abc123&x=1"),
        )
    }

    @Test
    fun `times normalise to HH MM`() {
        assertEquals("18:30", BoostClasses.normaliseTime("18:30:00"))
        assertEquals("07:05", BoostClasses.normaliseTime("0705"))
        assertEquals("18:30", BoostClasses.normaliseTime("18:30"))
    }

    @Test
    fun `spots text says free, full or waitlist`() {
        val row = BoostClasses.fromListing(listing)!!
        assertEquals("5 free", ClassText.spotShort(row))
        assertEquals("5 of 10 free", ClassText.spots(row))
        assertEquals("Full · waitlist", ClassText.spotShort(row.copy(free = 0, standby = 2)))
        assertEquals("Full", ClassText.spotShort(row.copy(free = 0, standby = 0)))
    }

    // ── The pull plan: history is kept, past days are not refreshed ────────

    private val today = java.time.LocalDate.of(2026, 12, 3)

    @Test
    fun `a full pull asks for the past once and refreshes from today on`() {
        val plan = planPull(today.minusDays(14), today.plusDays(28), today)
        assertEquals(today.minusDays(14), plan.trailingFrom)
        assertEquals(today.minusDays(1), plan.trailingTo)
        assertEquals(today, plan.forwardFrom)
    }

    @Test
    fun `a pull that starts today asks for no past range`() {
        val plan = planPull(today, today.plusDays(28), today)
        assertNull(plan.trailingFrom)
        assertNull(plan.trailingTo)
        assertEquals(today, plan.forwardFrom)
    }

    @Test
    fun `refreshing a past day is a trailing-only best effort`() {
        val day = today.minusDays(3)
        val plan = planPull(day, day, today)
        assertEquals(day, plan.trailingFrom)
        assertEquals(day, plan.trailingTo)
        // The forward loop starts at today, which is after `to` — it never runs.
        assertEquals(today, plan.forwardFrom)
    }

    @Test
    fun `refreshing today replaces today and asks for no past`() {
        val plan = planPull(today, today, today)
        assertNull(plan.trailingFrom)
        assertEquals(today, plan.forwardFrom)
    }

    @Test
    fun `a fully past range keeps the forward loop out of it`() {
        val plan = planPull(today.minusDays(10), today.minusDays(5), today)
        assertEquals(today.minusDays(10), plan.trailingFrom)
        assertEquals(today.minusDays(5), plan.trailingTo)
        assertEquals(today, plan.forwardFrom)
    }

    @Test
    fun `an empty answer clears today only while the window reaches it`() {
        // Boost's window has rolled to tomorrow: the empty answer says nothing
        // about today, so today's stored classes survive.
        assertFalse(mayReplaceDay(today, today, rows = 0, earliestClassDate = today.plusDays(1)))
        // No window metadata at all is equally no evidence.
        assertFalse(mayReplaceDay(today, today, rows = 0, earliestClassDate = null))
        // The window still covers today: an empty answer is a real rest day.
        assertTrue(mayReplaceDay(today, today, rows = 0, earliestClassDate = today))
        // Named classes are always written, covered or not.
        assertTrue(mayReplaceDay(today, today, rows = 3, earliestClassDate = today.plusDays(1)))
        // Future days stay refreshable, empty answers included.
        assertTrue(mayReplaceDay(today.plusDays(3), today, rows = 0, earliestClassDate = null))
        // Past days are never cleared, and written only when named.
        assertFalse(mayReplaceDay(today.minusDays(1), today, rows = 0, earliestClassDate = null))
        assertTrue(mayReplaceDay(today.minusDays(1), today, rows = 2, earliestClassDate = null))
    }
}
