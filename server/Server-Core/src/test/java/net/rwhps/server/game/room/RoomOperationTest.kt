package net.rwhps.server.game.room

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class RoomOperationTest {
    @Test fun `rejected work cannot run later or leak into a new room`() {
        lateinit var queued: Runnable
        val op = RoomOperation<Int>()
        var completions = 0
        var writes = 0
        op.execute({ queued = it; false }, { ++writes }) {
            assertTrue(it.isFailure)
            completions++
        }
        queued.run()
        assertEquals(RoomOperation.State.CANCELLED, op.state)
        assertEquals(0, writes)
        assertEquals(1, completions)
        assertThrows(IllegalStateException::class.java) {
            op.execute({ true }, { ++writes }) {}
        }
    }

    @Test fun `dispatch exception before callback preserves the failure`() {
        val failure = IllegalStateException("scheduler closed")
        var error: Throwable? = null
        RoomOperation<Unit>().execute({ throw failure }, { fail<Unit>("unexpected entry") }) {
            error = it.exceptionOrNull()
        }
        assertSame(failure, error)
    }

    @Test fun `actual outcome wins when dispatch expires just after completion`() {
        for (reported in listOf(true, false)) {
            val events = mutableListOf<Int>()
            val op = RoomOperation<Int>()
            op.execute({ it.run(); it.run(); reported }, { 42 }) {
                events.add(it.getOrThrow())
            }
            assertEquals(listOf(42), events)
            assertEquals(RoomOperation.State.FINISHED, op.state)
        }
    }

    @Test fun `late success and failure are published once after real completion`() {
        for (fail in listOf(false, true)) {
            val op = RoomOperation<Int>()
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val failure = IllegalStateException("reboot failed")
            val results = mutableListOf<Result<Int>>()
            lateinit var worker: Thread
            try {
                op.execute({ task ->
                    worker = thread(isDaemon = true) { task.run() }
                    check(entered.await(5, SECONDS))
                    false
                }, {
                    entered.countDown()
                    check(release.await(5, SECONDS))
                    if (fail) throw failure
                    7
                }, results::add)
                assertEquals(RoomOperation.State.WAIT_EXPIRED, op.state)
                assertTrue(results.isEmpty())
            } finally {
                release.countDown()
            }
            worker.join(5000)
            assertFalse(worker.isAlive)
            if (fail) assertSame(failure, results.single().exceptionOrNull())
            else assertEquals(7, results.single().getOrThrow())
            assertEquals(RoomOperation.State.FINISHED, op.state)
        }
    }

    @Test fun `simultaneous dispatcher and worker exits never drop or double completion`() {
        val pool = Executors.newSingleThreadExecutor()
        try {
            repeat(1000) { round ->
                val rendezvous = CyclicBarrier(2)
                val calls = AtomicInteger()
                lateinit var worker: java.util.concurrent.Future<*>
                RoomOperation<Int>().execute({ task ->
                    worker = pool.submit(task)
                    rendezvous.await(5, SECONDS)
                    false
                }, {
                    rendezvous.await(5, SECONDS)
                    round
                }) {
                    assertEquals(round, it.getOrThrow())
                    calls.incrementAndGet()
                }
                worker.get(5, SECONDS)
                assertEquals(1, calls.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }
}
