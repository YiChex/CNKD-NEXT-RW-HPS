package net.rwhps.server.plugin.v2

import net.rwhps.server.plugin.api.Registration
import java.util.concurrent.atomic.AtomicBoolean

internal object PluginTaskRegistration {
    /**
     * A zero-delay callback may finish before the scheduler returns. Publish ownership
     * first. If shutdown races installation, cancel only after the job exists.
     */
    fun schedule(
        scope: PluginResourceScope,
        once: Boolean,
        task: Runnable,
        cancel: () -> Unit,
        install: (Runnable) -> Unit
    ): Registration {
        val installed = AtomicBoolean()
        val finished = AtomicBoolean()
        fun cancelInstalled() {
            if (!finished.get() && installed.compareAndSet(true, false)) cancel()
        }
        val handle = scope.registration { cancelInstalled() }
        try {
            install(Runnable {
                if (!handle.isActive || !scope.isActive()) return@Runnable
                try {
                    task.run()
                } finally {
                    if (once) {
                        // Quartz releases one-shot jobs. Only detach the scope handle.
                        finished.set(true)
                        handle.close()
                    }
                }
            })
        } catch (error: Throwable) {
            handle.close()
            throw error
        }
        installed.set(true)
        if (!handle.isActive) cancelInstalled()
        return handle
    }
}
