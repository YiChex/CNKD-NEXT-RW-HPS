package net.rwhps.server.plugin.v2

import net.rwhps.server.plugin.PluginRuntimeMetrics
import net.rwhps.server.plugin.api.Registration
import java.util.concurrent.atomic.AtomicReference

internal class PluginResourceScope(
    private val pluginId: String,
    private val pluginLogSink: PluginLogSink = DiscardingPluginLogSink,
    private val runtimeMetrics: PluginRuntimeMetrics? = null
): AutoCloseable {
    @Volatile private var accepting = true
    private var closed = false
    // Distinct handles preserve registration order, even for equal resources.
    private val resources = LinkedHashSet<ManagedRegistration>()

    fun manage(resource: AutoCloseable) {
        registration { resource.close() }
    }

    fun isActive(): Boolean = accepting

    @Synchronized
    fun stopAccepting() {
        accepting = false
    }

    @Synchronized
    internal fun resourceCount(): Int = resources.size

    fun registration(closeAction: () -> Unit): Registration {
        synchronized(this) {
            if (accepting) {
                val registration = ManagedRegistration { handle ->
                    synchronized(this) { resources.remove(handle) }
                    closeAction()
                }
                resources.add(registration)
                return registration
            }
        }
        // Late cleanup may call back into the host. Never hold the scope monitor here.
        cleanup("Late resource cleanup failed", closeAction)
        throw IllegalStateException("Plugin scope '$pluginId' is already closed")
    }

    override fun close() {
        val snapshot = synchronized(this) {
            if (closed) return
            accepting = false
            closed = true
            resources.toList().also { resources.clear() }
        }
        snapshot.asReversed().forEachIndexed { index, resource ->
            cleanup("Resource cleanup #$index failed") { resource.close() }
        }
    }

    private inline fun cleanup(message: String, action: () -> Unit) {
        try {
            action()
        } catch (error: Throwable) {
            if (error is VirtualMachineError || error is ThreadDeath) throw error
            try {
                pluginLogSink.error(pluginId, message, error, runtimeMetrics)
            } catch (logging: Throwable) {
                // A broken sink must not stop cleanup of the remaining resources.
                if (logging is VirtualMachineError || logging is ThreadDeath) throw logging
            }
        }
    }

    private class ManagedRegistration(action: (ManagedRegistration) -> Unit): Registration {
        // A retained closed handle must not retain the plugin, its listener or its classloader.
        private val cleanup = AtomicReference<((ManagedRegistration) -> Unit)?>(action)
        override fun isActive(): Boolean = cleanup.get() != null
        override fun close() {
            cleanup.getAndSet(null)?.invoke(this)
        }
    }
}
