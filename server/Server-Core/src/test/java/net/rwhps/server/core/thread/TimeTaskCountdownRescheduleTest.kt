/*
 * Copyright 2020-2024 RW-HPS Team and contributors.
 *
 * Use of this source code is governed by the GNU AGPLv3 license that can be found through the following link.
 * https://github.com/RW-HPS/RW-HPS/blob/master/LICENSE
 */

package net.rwhps.server.core.thread

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class TimeTaskCountdownRescheduleTest {
    @Test
    fun countdownCanReplaceItselfWithTheSameJobKey() {
        val callbacks = AtomicInteger(0)
        val completed = CountDownLatch(2)
        lateinit var callback: Runnable

        callback = Runnable {
            val invocation = callbacks.incrementAndGet()
            completed.countDown()
            if (invocation == 1) {
                Threads.closeTimeTask(TASK_NAME, TASK_GROUP)
                Threads.newCountdown(
                    TASK_NAME,
                    TASK_GROUP,
                    "replacement",
                    50, TimeUnit.MILLISECONDS,
                    callback
                )
            }
        }

        try {
            Threads.newCountdown(
                TASK_NAME,
                TASK_GROUP,
                "initial",
                50, TimeUnit.MILLISECONDS,
                callback
            )

            assertTrue(completed.await(3L, TimeUnit.SECONDS))
            assertEquals(2, callbacks.get())
            awaitTaskRemoval()
            assertFalse(Threads.containsTimeTask(TASK_NAME, TASK_GROUP))
        } finally {
            // A second default Quartz factory can return the live host scheduler.
            // Only the test job belongs to us, even when another suite initialized Threads first.
            Threads.closeTimeTask(TASK_NAME, TASK_GROUP)
        }
    }

    private fun awaitTaskRemoval() {
        val deadline = System.currentTimeMillis() + 1_000L
        while (Threads.containsTimeTask(TASK_NAME, TASK_GROUP) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L)
        }
    }

    companion object {
        private const val TASK_NAME = "countdown-reschedule-test"
        private const val TASK_GROUP = "test"
    }
}
