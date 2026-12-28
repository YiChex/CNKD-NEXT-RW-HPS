package net.rwhps.server.plugin.v2

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PluginTaskRegistrationTest {
    @Test fun `immediate and delayed one shots release their handles even if a callback throws`() {
        val scope = PluginResourceScope("one")
        val early = PluginTaskRegistration.schedule(scope, true, {}, { error("unexpected cancel") }) { it.run() }
        assertFalse(early.isActive)
        lateinit var queued: Runnable
        val late = PluginTaskRegistration.schedule(scope, true, { error("broken") }, { error("unexpected cancel") }) {
            queued = it
        }
        assertTrue(late.isActive)
        assertThrows(IllegalStateException::class.java) { queued.run() }
        assertFalse(late.isActive)
        assertEquals(0, scope.resourceCount())
        scope.close()
    }

    @Test fun `repeating registration cancels exactly once and ignores delayed deliveries`() {
        val scope = PluginResourceScope("repeat")
        var cancelled = 0
        var runs = 0
        lateinit var queued: Runnable
        val handle = PluginTaskRegistration.schedule(scope, false, { runs++ }, { cancelled++ }) { queued = it }
        repeat(3) { queued.run() }
        assertTrue(handle.isActive)
        handle.close()
        queued.run()
        scope.close()
        assertEquals(3, runs)
        assertEquals(1, cancelled)
        assertEquals(0, scope.resourceCount())
    }

    @Test fun `failed scheduling never cancels an unrelated job with the same name`() {
        val scope = PluginResourceScope("duplicate")
        var cancelled = false
        assertThrows(IllegalArgumentException::class.java) {
            PluginTaskRegistration.schedule(scope, true, {}, { cancelled = true }) {
                throw IllegalArgumentException("duplicate")
            }
        }
        assertFalse(cancelled)
        assertEquals(0, scope.resourceCount())
    }

    @Test fun `shutdown during install cancels when the scheduler returns`() {
        val pool = Executors.newSingleThreadExecutor()
        val scope = PluginResourceScope("racing")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        var cancelled = 0
        var runs = 0
        try {
            val future = pool.submit<Boolean> {
                PluginTaskRegistration.schedule(scope, false, { runs++ }, { cancelled++ }) {
                    started.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    it.run()
                }.isActive
            }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            scope.close()
            release.countDown()
            assertFalse(future.get(5, TimeUnit.SECONDS))
            assertEquals(1, cancelled)
            assertEquals(0, runs)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
