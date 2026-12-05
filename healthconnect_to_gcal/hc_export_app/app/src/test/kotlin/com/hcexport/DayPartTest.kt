package com.hcexport

import org.junit.Assert.assertEquals
import org.junit.Test

/** The day page's Morning / Afternoon split. */
class DayPartTest {

    private fun cls(id: Long, start: String, booked: Boolean = false) = ScheduledClass(
        source = ClassSource.ARBOX,
        classId = id,
        date = "2026-12-03",
        startTime = start,
        endTime = "",
        typeLabel = "WOD",
        typeKey = "wod",
        booked = booked,
    )

    @Test
    fun `noon splits morning from afternoon`() {
        assertEquals(DayPart.MORNING, DayPart.of(cls(1, "06:00")))
        assertEquals(DayPart.MORNING, DayPart.of(cls(2, "09:30")))
        assertEquals(DayPart.MORNING, DayPart.of(cls(3, "11:59")))
        assertEquals(DayPart.AFTERNOON, DayPart.of(cls(4, "12:00")))
        assertEquals(DayPart.AFTERNOON, DayPart.of(cls(5, "17:00")))
        assertEquals(DayPart.AFTERNOON, DayPart.of(cls(6, "20:30")))
    }

    @Test
    fun `class with no parseable time falls to the morning half`() {
        assertEquals(DayPart.MORNING, DayPart.of(cls(1, "")))
    }

    @Test
    fun `group keeps each half in the store's time order`() {
        val classes = listOf(
            cls(1, "06:00"),
            cls(2, "07:30"),
            cls(3, "12:15"),
            cls(4, "18:00"),
            cls(5, "19:30"),
        )
        val byPart = DayPart.group(classes)
        assertEquals(listOf(1L, 2L), byPart[DayPart.MORNING]?.map { it.classId })
        assertEquals(listOf(3L, 4L, 5L), byPart[DayPart.AFTERNOON]?.map { it.classId })
    }

    @Test
    fun `a half with no classes has no entry`() {
        val byPart = DayPart.group(listOf(cls(1, "18:00")))
        assertEquals(null, byPart[DayPart.MORNING])
        assertEquals(1, byPart[DayPart.AFTERNOON]?.size)
    }

    @Test
    fun `empty timetable groups to nothing`() {
        assertEquals(emptyMap<DayPart, List<ScheduledClass>>(), DayPart.group(emptyList()))
    }
}
