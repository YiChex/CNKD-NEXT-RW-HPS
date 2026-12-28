package net.rwhps.server.plugin.internal.headless.support

/** Serialize scheduling decisions, never player traversal, packet I/O or lobby sync. */
internal class HeartbeatCycle {
    private var generation = 0L
    private var running = false

    @Volatile var skipped = 0L
        private set

    @Synchronized
    fun onJoin(ensureScheduled: () -> Unit) {
        // Even a join that reuses the current timer invalidates an earlier empty snapshot.
        generation++
        ensureScheduled()
    }

    @Synchronized
    fun ifCurrent(snapshot: Long, cleanup: () -> Unit) {
        if (snapshot == generation) cleanup()
    }

    fun tick(action: (Long) -> Unit) {
        val snapshot = synchronized(this) {
            if (running) {
                skipped++
                return
            }
            running = true
            generation
        }
        try {
            action(snapshot)
        } finally {
            synchronized(this) { running = false }
        }
    }
}
