package net.rwhps.server.plugin

import net.rwhps.server.plugin.tool.version.SemVersion
import net.rwhps.server.plugin.tool.version.VersionConstraint
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

/** Regression cases for host compatibility and the CLI version matrix. */
class GetVersionTest {
    @Test
    fun `host and CLI agree on exact versions ranges and prereleases`() {
        val host = GetVersion("1.3.0")
        val tool = SemVersion.parse("1.3.0")
        val cases = mapOf(
            ">= 1.3.0" to true, ">=1.3.0" to true, "1.2.10" to false,
            "1.2.11" to false, ">= 1.2.11" to true, "1.3.0-beta" to false,
            ">= 1.3.0-RC" to true, "[1.2.11,1.4.0)" to true,
            "[1.2.0,2.0.0)" to true, ">= 1.10.0" to false,
            "!=1.3" to false, "= 1.3+build.12" to true,
            "(1.2.0, 1.3]" to true, "[1.3,1.3)" to false
        )
        cases.forEach { (expression, expected) ->
            assertEquals(expected, host.getIfVersion(expression), expression)
            assertEquals(expected, VersionConstraint.parse(expression).matches(tool), expression)
        }
    }

    @Test
    fun `keeps script fields and compares prereleases by identifier`() {
        val candidate = GetVersion("1.3-rc.10+build.4")
        assertEquals(0, candidate.patch)
        assertEquals("rc.10", candidate.identifier)
        assertEquals("build.4", candidate.metadata)
        assertFalse(candidate.formalEdition)
        assertTrue(candidate.getIfVersion(">1.3.0-rc.2"))
        assertTrue(candidate.getIfVersion("<1.3.0"))
        assertTrue(GetVersion("1.0-M").getIfVersion("<1.0"))
    }

    @Test
    fun `rejects malformed inputs rather than treating an unknown operator as equality`() {
        val host = GetVersion("1.3")
        assertFalse(host.getIfVersion(" "))
        assertThrows(IllegalStateException::class.java) { GetVersion("CNKD NEXT 1.1.25") }
        for (invalid in listOf("~ 1.3", "[1.2,1. 4]", "1.3.0-01", "[2.0,1.0]", ">=1.2 <2.0")) {
            assertThrows(IllegalArgumentException::class.java, { host.getIfVersion(invalid) }, invalid)
        }
    }
}
