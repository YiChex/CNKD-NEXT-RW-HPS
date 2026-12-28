package net.rwhps.server.plugin.v2

import net.rwhps.server.plugin.PluginRuntimeMetrics
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class PluginResourceScopeTest {
    @Test
    fun `scope closes resources in reverse order and exact once`() {
        val order = mutableListOf<String>()
        val scope = PluginResourceScope("test.scope")
        scope.manage(AutoCloseable { order.add("first") })
        val registration = scope.registration { order.add("second") }

        assertTrue(registration.isActive)
        scope.close()
        scope.close()

        assertEquals(listOf("second", "first"), order)
        assertFalse(registration.isActive)
    }

    @Test
    fun `closing one registration early remains idempotent during scope close`() {
        var calls = 0
        val scope = PluginResourceScope("test.early")
        val registration = scope.registration { calls++ }

        registration.close()
        scope.close()

        assertEquals(1, calls)
    }

    @Test
    fun `resource registered after scope close is closed immediately`() {
        var calls = 0
        val scope = PluginResourceScope("test.closed")
        scope.close()

        assertThrows(IllegalStateException::class.java) {
            scope.manage(AutoCloseable { calls++ })
        }
        assertEquals(1, calls)
        assertFalse(scope.isActive())
    }

    @Test
    fun `resource cleanup failures use the supplied plugin log sink`() {
        val messages = mutableListOf<String>()
        val metrics = PluginRuntimeMetrics()
        val sink = object: PluginLogSink {
            override fun info(pluginId: String, message: String, metrics: PluginRuntimeMetrics?) = Unit
            override fun warn(pluginId: String, message: String, metrics: PluginRuntimeMetrics?) = Unit
            override fun error(
                pluginId: String,
                message: String,
                error: Throwable?,
                metrics: PluginRuntimeMetrics?
            ) {
                messages.add("$pluginId:$message:${error?.message}")
            }
        }
        val scope = PluginResourceScope("test.failure", sink, metrics)
        scope.manage(AutoCloseable { error("close failed") })

        scope.close()

        assertEquals(listOf("test.failure:Resource cleanup #0 failed:close failed"), messages)
    }

    @Test fun `early release unlinks the handle even on failure and leaves remaining order intact`() {
        val scope = PluginResourceScope("test.unlink")
        val calls = mutableListOf<String>()
        scope.manage { calls.add("one") }
        repeat(10_000) { scope.registration { }.close() }
        val failing = scope.registration { error("cleanup") }
        assertThrows(IllegalStateException::class.java) { failing.close() }
        assertFalse(failing.isActive)
        assertEquals(1, scope.resourceCount())
        scope.manage { calls.add("two") }
        scope.close()
        assertEquals(listOf("two", "one"), calls)
        assertEquals(0, scope.resourceCount())
    }

    @Test fun `late cleanup is outside the scope monitor and logger failure cannot stop other cleanup`() {
        val sink = object : PluginLogSink by DiscardingPluginLogSink {
            override fun error(pluginId: String, message: String, error: Throwable?, metrics: PluginRuntimeMetrics?) {
                error("sink unavailable")
            }
        }
        val scope = PluginResourceScope("test.stop", sink)
        var released = 0
        scope.manage { released++ }
        scope.manage { error("resource failure") }
        scope.stopAccepting()
        var held = true
        assertThrows(IllegalStateException::class.java) {
            scope.registration { held = Thread.holdsLock(scope) }
        }
        scope.close()
        assertFalse(held)
        assertEquals(1, released)
    }
}
