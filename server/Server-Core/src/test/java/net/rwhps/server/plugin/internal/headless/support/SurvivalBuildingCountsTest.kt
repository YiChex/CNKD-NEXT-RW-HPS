package net.rwhps.server.plugin.internal.headless.support

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import kotlin.random.Random

class SurvivalBuildingCountsTest {
    private data class Owner(val slot: Int)

    @Test fun `same slot after a resync does not transfer ownership`() {
        val old = Owner(2)
        val current = Owner(2)
        val ai = Owner(4)
        val counts = SurvivalBuildingCounts<Owner>(setOf(1, 2))
        counts.record(old, 2)
        counts.record(old, 2)
        counts.record(current, 2)
        counts.record(ai, 4)
        assertEquals(3, counts.humanTotal)
        assertEquals(1, counts.count(current))
        assertEquals(2, counts.count(old))
        assertEquals(1, counts.count(ai))
        assertEquals(0, counts.count(Owner(2)))
        assertEquals(0, counts.count(null))
    }

    @Test fun `counts match independent owner and slot scans across changing rosters`() {
        val random = Random(2026)
        repeat(200) {
            val humanSlots = (0..9).filter { random.nextBoolean() }.toSet()
            val owners = List(24) { Owner(it % 12) }
            val buildings = List(random.nextInt(500)) { owners.random(random) }
            val counts = SurvivalBuildingCounts<Owner>(humanSlots)
            buildings.forEach { counts.record(it, it.slot) }
            assertEquals(buildings.count { it.slot in humanSlots }, counts.humanTotal)
            for (owner in owners) assertEquals(buildings.count { it === owner }, counts.count(owner))
        }
    }
}
