package com.example.touchgrass.features.focus

import com.example.touchgrass.core.remote.activeSessionClearFilters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class ActiveSessionOwnershipTest {
    @Test
    fun delayed_clear_is_scoped_to_its_session_start() {
        val filters = activeSessionClearFilters(1_000L)
        assertEquals(mapOf("started_at" to "1970-01-01T00:00:01Z"), filters)
        assertNotEquals(filters, activeSessionClearFilters(2_000L))
    }
}
