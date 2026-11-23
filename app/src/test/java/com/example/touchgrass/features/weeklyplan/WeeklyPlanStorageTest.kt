package com.example.touchgrass.features.weeklyplan

import com.example.touchgrass.core.discipline.*
import java.time.DayOfWeek
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class WeeklyPlanStorageTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Test
    fun `old weekend JSON migrates in cache server plan and pinned ceiling`() {
        val oldPlan = """{"shortsDailyLimit":20,"blockedPackages":["video"],"weekend":{"shortsDailyLimit":35,"forceReadEnabled":true,"forceReadEveryMin":120}}"""
        val cached = json.decodeFromString<CacheDto>("""{"plan":$oldPlan,"ceiling":$oldPlan,"unlocks":[{"field":"WEEKEND","requestedAtMs":123}]}""").toDomain()
        val remote = json.decodeFromString<RemoteWeeklyPlan>("""{"plan":$oldPlan}""")
        val server = requireNotNull(remote.plan).toDomain()
        assertEquals(server, cached.plan)
        assertEquals(server, cached.ceiling)
        assertEquals(setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), server.dayOverrides.keys)
        for (day in DayOfWeek.values()) {
            val effective = server.forDay(day)
            val weekend = day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY
            assertEquals(if (weekend) 35 else 20, effective.shortsDailyLimit)
            assertEquals(weekend, effective.forceReadEnabled)
            assertEquals(if (weekend) 120 else 60, effective.forceReadEveryMin)
            assertEquals(setOf("video"), effective.blockedPackages)
        }
        assertEquals(setOf(PlanField.SHORTS_LIMIT, PlanField.FORCE_READ_ENABLED, PlanField.FORCE_READ_INTERVAL),
            cached.unlocks.map { it.field }.toSet())
        val restored = json.decodeFromString<CacheDto>(json.encodeToString(CacheDto.serializer(), cached.toCache())).toDomain()
        assertEquals(cached, restored)
    }

    @Test
    fun `missing overrides inherit defaults and new daily rules round trip independently`() {
        assertTrue(json.decodeFromString<PlanDto>("{}").toDomain().dayOverrides.isEmpty())
        val plan = WeeklyPlan(dayOverrides = mapOf(
            DayOfWeek.MONDAY to DayOverrides(shortsDailyLimit = 10),
            DayOfWeek.WEDNESDAY to DayOverrides(forceReadEnabled = true, forceReadEveryMin = 30, blockedPackages = emptySet()),
            DayOfWeek.SUNDAY to DayOverrides(blockedPackages = setOf("social"))
        ))
        val restored = json.decodeFromString<PlanDto>(json.encodeToString(PlanDto.serializer(), plan.toDto())).toDomain()
        assertEquals(plan, restored)
        val migrated = PlanDto(weekend = WeekendDto(shortsDailyLimit = 40),
            dayOverrides = mapOf("SATURDAY" to DayDto(shortsDailyLimit = 5))).toDomain()
        assertEquals(5, migrated.forDay(DayOfWeek.SATURDAY).shortsDailyLimit)
        assertEquals(40, migrated.forDay(DayOfWeek.SUNDAY).shortsDailyLimit)
    }
}
