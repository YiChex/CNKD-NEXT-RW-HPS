package net.rwhps.server.core.thread

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal class ThreadsInitializationTest {
    @Test
    fun initializingPoolsFirstStillRegistersApplicationSettings() {
        // Deliberately exercise Threads before reading any Data property. Also run
        // this class on its own in a fresh JVM to cover the cold-start order.
        assertEquals(3, Threads.buildDiagnostics().size)
        assertTrue(Threads.dataAutoSave.isNotEmpty())
    }

    @Test
    fun consoleAndPortWaitsLeaveRoomForBackgroundWork() {
        val blocked = CountDownLatch(2)
        val released = CountDownLatch(1)
        val otherTasks = CountDownLatch(2)
        val wait = Runnable {
            blocked.countDown()
            released.await(10, TimeUnit.SECONDS)
        }
        try {
            Threads.newThreadCore(wait)
            Threads.newThreadCoreNet(wait)
            assertTrue(blocked.await(3, TimeUnit.SECONDS))
            Threads.newThreadCore { otherTasks.countDown() }
            Threads.newThreadCoreNet { otherTasks.countDown() }
            assertTrue(otherTasks.await(3, TimeUnit.SECONDS))
        } finally {
            released.countDown()
        }
    }
}
