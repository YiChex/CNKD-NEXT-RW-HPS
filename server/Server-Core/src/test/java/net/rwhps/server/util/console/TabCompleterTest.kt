package net.rwhps.server.util.console

import net.rwhps.server.data.global.Data
import net.rwhps.server.util.console.tab.PlayerPositionCompletion
import org.jline.reader.Candidate
import org.jline.reader.LineReader
import org.jline.reader.Parser
import org.jline.reader.impl.DefaultParser
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy

class TabCompleterTest {
    private val reader = Proxy.newProxyInstance(
        LineReader::class.java.classLoader, arrayOf(LineReader::class.java)
    ) { _, _, _ -> null } as LineReader

    private fun complete(input: String, cursor: Int = input.length): List<String> {
        val line = DefaultParser().parse(input, cursor, Parser.ParseContext.COMPLETE)
        val candidates = mutableListOf<Candidate>()
        TabCompleter().complete(reader, line, candidates)
        return candidates.map { it.value() }
    }

    @Test
    fun excessArgumentsAndEmptyParametersHaveNoCandidates() {
        val handler = Data.SERVER_COMMAND
        val none = handler.register("testTabNone", "test") { _: Array<String> -> }
        val option = handler.register("testTabOne", "[name]", "test") { _: Array<String> -> }
        try {
            for (line in listOf("testTabNone ", "testTabNone x", "testTabOne x ", "testTabOne  ",
                "testTabOne x z", "testTabOne \"blue team\" ")) {
                assertTrue(complete(line).isEmpty(), line)
            }
            assertTrue("testTabNone" in complete("TESTTABN"))
            assertTrue("testTabOne" in complete("TESTTABOignored", 8))
        } finally {
            handler.removeCommand(none.text, none)
            handler.removeCommand(option.text, option)
        }
    }

    @Test
    fun noPlayerSuggestionsBeforeTheRoomIsReady() {
        val handler = Data.SERVER_COMMAND
        val cmd = handler.register("testTabRoom", "<PlayerPosition>", "test") { _: Array<String> -> }
        try {
            assertTrue(complete("testTabRoom ").isEmpty())
        } finally {
            handler.removeCommand(cmd.text, cmd)
        }
    }

    @Test
    fun onlyMatchingPlayerTypesAreSuggested() {
        val all = PlayerPositionCompletion(onlyAi = false, onlyPlayer = false)
        val ai = PlayerPositionCompletion(onlyAi = true, onlyPlayer = false)
        val human = PlayerPositionCompletion(onlyAi = false, onlyPlayer = true)
        for (isAi in listOf(true, false)) {
            assertTrue(all.accepts(isAi))
            assertEquals(isAi, ai.accepts(isAi))
            assertEquals(!isAi, human.accepts(isAi))
        }
    }
}
