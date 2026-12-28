package net.rwhps.server.util.game.command

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class CommandRegistryTest {
    private val registry = CommandRegistry<String>(".")

    @Test
    fun failedDraftIsInvisibleAndDoesNotEraseConcurrentWork() {
        registry.put("Ping", "original")
        val worker = Executors.newSingleThreadExecutor()
        try {
            assertThrows(IllegalArgumentException::class.java) {
                registry.transaction {
                    registry.setPrefix("!")
                    registry.put("PING", "draft")
                    registry.put("partial", "partial")
                    assertEquals("draft", registry.view().get("ping"))
                    worker.submit {
                        val view = registry.view()
                        assertEquals(".", view.prefix())
                        assertEquals("original", view.get("ping"))
                        assertNull(view.get("partial"))
                        registry.put("added", "parallel")
                    }.get(3, TimeUnit.SECONDS)
                    throw IllegalArgumentException("rollback")
                }
            }
            assertEquals(".", registry.view().prefix())
            assertEquals(listOf("original", "parallel"), registry.view().values().toList())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun nestedFailureRevertsOnlyTheInnerChanges() {
        registry.transaction {
            registry.put("a", "a")
            assertThrows(AssertionError::class.java) {
                registry.transaction {
                    registry.put("b", "bad")
                    registry.setPrefix("/")
                    throw AssertionError("stop")
                }
            }
            assertNull(registry.view().get("b"))
            registry.transaction { registry.put("c", "c") }
            registry.put("A", "end")
        }
        assertEquals(".", registry.view().prefix())
        assertEquals(listOf("c", "end"), registry.view().values().toList())
    }

    @Test
    fun laterOuterFailureDiscardsSuccessfulInnerChanges() {
        assertThrows(IllegalStateException::class.java) {
            registry.transaction {
                registry.transaction { registry.put("inner", "inner") }
                error("stop")
            }
        }
        assertTrue(registry.view().values().isEmpty())
    }

    @Test
    fun successfulTransactionMergesUnrelatedConcurrentWritesInOrder() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            registry.put("one", "original")
            registry.transaction {
                registry.put("one", "replacement")
                registry.transaction {
                    registry.setPrefix("!")
                    registry.put("two", "second")
                }
                registry.put("ONE", "last")
                pool.submit { registry.put("other", "parallel") }.get(3, TimeUnit.SECONDS)
            }
            assertEquals(listOf("parallel", "second", "last"), registry.view().values().toList())
            assertEquals("!", registry.view().prefix())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun concurrentSameNameCommitsPublishExactlyOneCompleteSet() {
        val pool = Executors.newFixedThreadPool(2)
        try {
            repeat(100) { round ->
                val gate = CyclicBarrier(2)
                val attempts = listOf("a", "b").map { id ->
                    pool.submit<Boolean> {
                        try {
                            registry.transaction {
                                registry.put("shared", id)
                                registry.put("$id-$round", id)
                                gate.await(3, TimeUnit.SECONDS)
                            }
                            true
                        } catch (_: IllegalStateException) {
                            false
                        }
                    }
                }
                assertEquals(1, attempts.count { it.get(5, TimeUnit.SECONDS) })
                val view = registry.view()
                assertEquals(1, listOf("a", "b").count { view.get("$it-$round") != null })
                assertEquals(view.get("shared"), view.get("${view.get("shared")}-$round"))
                registry.remove("shared", null, false)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun conflictingPrefixDiscardsTheWholeBatchAndReleasesTheDraft() {
        val worker = Executors.newSingleThreadExecutor()
        try {
            assertThrows(IllegalStateException::class.java) {
                registry.transaction {
                    registry.setPrefix("!")
                    registry.put("partial", "partial")
                    worker.submit { registry.setPrefix("/") }.get(3, TimeUnit.SECONDS)
                }
            }
            assertEquals("/", registry.view().prefix())
            registry.transaction { registry.put("retry", "retry") }
            assertEquals(listOf("retry"), registry.view().values().toList())
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun equalValuesAreRemovedByIdentityAndOldSnapshotsStayStable() {
        val first = String(charArrayOf('a'))
        val replacement = String(charArrayOf('a'))
        registry.put("cmd", first)
        val old = registry.view()
        registry.put("Cmd", replacement)
        assertFalse(registry.remove("CMD", first, true))
        assertTrue(registry.remove("cmd", replacement, true))
        assertFalse(registry.remove("cmd", null, true))
        assertSame(first, old.get("cmd"))
        assertTrue(registry.view().values().isEmpty())
    }
}
