package net.rwhps.server.plugin.v2

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException

/** A stuck trusted plugin can fill its own queue, never the network worker or other plugins. */
internal class PluginCommandDispatcher(pluginId: String): AutoCloseable {
    private val worker = ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(32), { job -> Thread(job, "PluginV2-Command-$pluginId").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()).apply { allowCoreThreadTimeOut(true) }

    fun submit(task: Runnable): Future<*>? {
        val future = object : FutureTask<Unit>(task, Unit) {
            override fun done() {
                if (isCancelled) worker.remove(this)
            }
        }
        return try {
            worker.execute(future)
            future
        } catch (_: RejectedExecutionException) {
            null
        }
    }

    override fun close() {
        // shutdownNow removes pending work but does not complete the associated futures.
        worker.shutdownNow().forEach { (it as Future<*>).cancel(false) }
    }
}
