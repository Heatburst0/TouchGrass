package com.example.touchgrass.features.reading

import com.example.touchgrass.core.data.db.BookEntity
import com.example.touchgrass.core.discipline.DayOverrides
import com.example.touchgrass.core.discipline.WeeklyLock
import com.example.touchgrass.core.discipline.WeeklyPlan
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ForceReadBooksTest {
    private val chosen = BookEntity(1, "Chosen", "chosen.pdf", 10, 100)
    private val latest = BookEntity(2, "Latest", "latest.pdf", 20, 200)
    private val paper = BookEntity(3, "Paper", "", 0, 300, type = BookEntity.TYPE_PHYSICAL)

    @Test
    fun `an existing chosen PDF wins over a newer import`() {
        assertEquals(chosen, chooseForceReadBook(chosen, latest))
    }

    @Test
    fun `a deleted or non PDF choice falls back to the latest PDF`() {
        assertEquals(latest, chooseForceReadBook(null, latest))
        assertEquals(latest, chooseForceReadBook(paper, latest))
        assertNull(chooseForceReadBook(null, null))
        assertNull(chooseForceReadBook(paper, null))
    }

    @Test
    fun `future locked force read days protect the last PDF even when today is off`() {
        val plan = futurePlan()
        val window = WeeklyLock.lockWindow(monday, zone, saturday)
        assertFalse(canRemoveBook(chosen, listOf(chosen), plan, window))
        // A paper book cannot stand in for the PDF required by force read.
        assertFalse(canRemoveBook(chosen, listOf(chosen, paper), plan, window))
        assertTrue(canRemoveBook(chosen, listOf(chosen, latest, paper), plan, window))
        assertTrue(canRemoveBook(paper, listOf(chosen, paper), plan, window))
    }

    @Test
    fun `unlocked and expired plans do not prevent removal`() {
        assertTrue(canRemoveBook(chosen, listOf(chosen), futurePlan(),
            WeeklyLock.lockWindow(monday, zone, null)))
        assertTrue(canRemoveBook(chosen, listOf(chosen), futurePlan(),
            WeeklyLock.lockWindow(saturday, zone, saturday)))
    }

    @Test
    fun `only effective rules inside the covered days prevent removal`() {
        val throughTuesday = Instant.parse("2026-11-25T00:00:00Z")
        assertTrue(canRemoveBook(chosen, listOf(chosen), futurePlan(),
            WeeklyLock.lockWindow(monday, zone, throughTuesday)))
        // Overrides disabling every covered day beat an enabled default.
        val weekdaysOff = WeeklyPlan(forceReadEnabled = true, dayOverrides =
            DayOfWeek.values().take(5).associateWith { DayOverrides(forceReadEnabled = false) })
        assertTrue(canRemoveBook(chosen, listOf(chosen), weekdaysOff,
            WeeklyLock.lockWindow(monday, zone, saturday)))
    }

    private val zone = ZoneId.of("UTC")
    private val monday = Instant.parse("2026-11-23T12:00:00Z")
    private val saturday = Instant.parse("2026-11-28T00:00:00Z")

    private fun futurePlan() = WeeklyPlan(dayOverrides = listOf(
        DayOfWeek.WEDNESDAY, DayOfWeek.THURSDAY, DayOfWeek.FRIDAY
    ).associateWith { DayOverrides(forceReadEnabled = true) })
}
