package net.rwhps.server.game.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SurvivalHumanRosterTest {
    @Test fun `ignore spectators and refuse empty or competing human alliances`() {
        assertNull(SurvivalHumanRoster.capture(emptyList()))
        assertNull(SurvivalHumanRoster.capture(listOf(0 to -3, -1 to 0)))
        assertNull(SurvivalHumanRoster.capture(listOf(0 to 1, 1 to 0)))
        val solo = SurvivalHumanRoster.capture(listOf(0 to 1, 2 to -3))!!
        assertTrue(solo.contains(0, 1))
        assertFalse(solo.contains(2, 1))
    }

    @Test fun `only initial allied slots count after resync or reconnect`() {
        val participants = mutableListOf(0 to 3, 2 to 3)
        val roster = SurvivalHumanRoster.capture(participants)!!
        participants.clear()
        assertTrue(roster.contains(2, 3))
        assertFalse(roster.contains(2, 4))
        assertFalse(roster.contains(1, 3))
    }
}
