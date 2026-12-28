package net.rwhps.server.plugin.internal.headless.support

import net.rwhps.server.core.thread.CallTimeTask
import net.rwhps.server.core.thread.Threads
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LatencyHeartbeatConcurrencyTest {
    private val heartbeat = CallTimeTask.LatencyHeartbeatTask

    @Test
    fun simultaneousJoinsRegisterOneHeartbeatJob() {
        Threads.closeTimeTask(heartbeat)
        val pool = Executors.newFixedThreadPool(24)
        try {
            val barrier = CyclicBarrier(24)
            val tasks = List(24) {
                pool.submit {
                    barrier.await(5, TimeUnit.SECONDS)
                    StartModeLatencyHeartbeatSupport.ensureStarted()
                }
            }
            tasks.forEach { it.get(10, TimeUnit.SECONDS) }
            assertTrue(Threads.containsTimeTask(heartbeat))
        } finally {
            pool.shutdownNow()
            Threads.closeTimeTask(heartbeat)
        }
    }

    @Test
    fun reloadingAnEmptyRoomDoesNotStartATimer() {
        Threads.closeTimeTask(heartbeat)
        StartModeLatencyHeartbeatSupport.onIntervalChanged()
        assertFalse(Threads.containsTimeTask(heartbeat))
    }

    @Test
    fun replacingTheIntervalKeepsTheOriginalRepeatingCallback() {
        Threads.closeTimeTask(heartbeat)
        val callbacks = CountDownLatch(2)
        try {
            Threads.newTimedTask(heartbeat, 60, 60, TimeUnit.SECONDS) { callbacks.countDown() }
            assertTrue(Threads.rescheduleIntervalIfPresent(heartbeat, 50L))
            assertTrue(callbacks.await(3, TimeUnit.SECONDS))
        } finally {
            Threads.closeTimeTask(heartbeat)
        }
    }
}
