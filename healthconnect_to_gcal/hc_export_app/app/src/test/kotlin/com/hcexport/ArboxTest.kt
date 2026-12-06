package com.hcexport

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Arbox payload shapes this app depends on. The fixtures mirror live
 * responses from HYPR's timetable and logbook (abridged).
 */
class ArboxTest {

    private fun scheduleItem(booked: String = "null") = JSONObject(
        """
        {
          "id": 58159547,
          "date": "2026-12-01",
          "time": "07:00",
          "end_time": "08:00",
          "max_users": 18,
          "registered": 7,
          "free": 11,
          "stand_by": 2,
          "past": false,
          "user_booked": $booked,
          "user_in_standby": false,
          "stand_by_position": null,
          "enable_late_cancellation": true,
          "disable_cancellation_time": 0.75,
          "box_categories": {"id": 35751, "name": "WOD"},
          "coach": {"full_name": "גבי הרמן", "image": "https://img/coach.jpg"},
          "second_coach": null,
          "locations_box": {"location": "צפון תל אביב"},
          "booked_users": [
            {"full_name": "Shay Shperling", "checked_in": true, "spot": null,
             "image": "https://res.cloudinary.com/arbox/image/upload/c_fit,h_500,w_500,f_auto,q_auto/u1.jpg"},
            {"full_name": "נופר צורי", "checked_in": false, "spot": 3, "image": null}
          ],
          "schedule_stand_by": [{"full_name": "דנה כהן"}]
        }
        """.trimIndent()
    )

    @Test
    fun `a schedule row maps to a class with coach, spots and participants`() {
        val cls = ArboxClasses.fromScheduleItem(scheduleItem())!!
        assertEquals(ClassSource.ARBOX, cls.source)
        assertEquals(58159547L, cls.classId)
        assertEquals("2026-12-01", cls.date)
        assertEquals("07:00", cls.startTime)
        assertEquals("08:00", cls.endTime)
        assertEquals("WOD", cls.typeLabel)
        assertEquals("wod", cls.typeKey)
        assertEquals("גבי הרמן", cls.coach)
        assertEquals("צפון תל אביב", cls.location)
        assertEquals(18, cls.maxUsers)
        assertEquals(7, cls.registered)
        assertEquals(11, cls.free)
        assertEquals(2, cls.standby)
        assertFalse(cls.booked)
        assertNull(cls.bookingId)
        assertEquals(2, cls.participants.size)
        assertTrue(cls.participants[0].checkedIn)
        assertFalse(cls.participants[1].checkedIn)
        assertTrue(cls.participants[0].image!!.endsWith("u1.jpg"))
        assertNull(cls.participants[1].image)
        assertEquals(listOf("דנה כהן"), cls.standbyNames)
        assertEquals(0.75, cls.cancelBlockHours!!, 0.0001)
    }

    @Test
    fun `user_booked is the member's schedule user id, whether number or string`() {
        val numeric = ArboxClasses.fromScheduleItem(scheduleItem("123456"))!!
        assertTrue(numeric.booked)
        assertEquals(123456L, numeric.bookingId)

        val text = ArboxClasses.fromScheduleItem(scheduleItem("\"777\""))!!
        assertTrue(text.booked)
        assertEquals(777L, text.bookingId)
    }

    @Test
    fun `the program walk collects every commented section under its category`() {
        val root = JSONObject(
            """
            {"data": [
              {"id": 1, "comment": "Practice:\n3 power cleans",
               "box_categories": {"name": "WOD"},
               "box_sections": {"name": "Metcon"}},
              {"id": 2, "comment": "3:00 Work / 1:00 Rest x 8",
               "box_categories": {"name": "HYROX"},
               "box_sections": {"name": "Metcon"}},
              {"id": 3, "comment": "", "box_categories": {"name": "WOD"}}
            ]}
            """.trimIndent()
        )
        val entries = ArboxClasses.programEntries(root)
        assertEquals(2, entries.size)
        assertEquals("WOD", entries[0].category)
        assertEquals("Metcon", entries[0].section)
        assertEquals("HYROX", entries[1].category)
    }

    @Test
    fun `a day's program becomes one workout row per category`() {
        val entries = listOf(
            ArboxProgramEntry("WOD", "Metcon", "12:00 AMRAP\n3 cleans"),
            ArboxProgramEntry("HYROX", "Metcon", "8 rounds"),
        )
        val rows = ArboxClasses.rowsFor("2026-12-01", entries)
        assertEquals(listOf("wod", "hyrox"), rows.map { it.typeKey })
        assertEquals(listOf("WOD", "HYROX"), rows.map { it.typeLabel })
        assertEquals("12:00 AMRAP\n3 cleans", rows[0].content)
        assertTrue(rows.all { it.date == "2026-12-01" })
    }

    @Test
    fun `several sections of one category keep their section names`() {
        val rows = ArboxClasses.rowsFor(
            "2026-12-01",
            listOf(
                ArboxProgramEntry("WOD", "Strength", "5x3 deadlift"),
                ArboxProgramEntry("WOD", "Metcon", "10:00 AMRAP"),
            ),
        )
        assertEquals(1, rows.size)
        assertEquals("Strength:\n5x3 deadlift\n\nMetcon:\n10:00 AMRAP", rows[0].content)
    }

    @Test
    fun `a Hebrew class name still gets its own stable key`() {
        val first = WorkoutTypes.keyFor("נוער")
        val second = WorkoutTypes.keyFor("קליסטניקס")
        assertNotEquals(first, second)
        assertFalse(WorkoutTypes.isCustom(first))
        assertEquals(first, WorkoutTypes.keyFor("נוער"))
    }

    @Test
    fun `cancel cutoffs read as minutes or hours`() {
        val base = ArboxClasses.fromScheduleItem(scheduleItem())!!
        assertEquals("Cancel at least 45 min before", ClassText.cancelCutoff(base))
        assertEquals(
            "Cancel at least 1 h before",
            ClassText.cancelCutoff(base.copy(cancelBlockHours = 1.0)),
        )
        assertNull(ClassText.cancelCutoff(base.copy(cancelBlockHours = null)))
    }
}
