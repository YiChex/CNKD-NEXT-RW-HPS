package net.rwhps.server.game.room

/**
 * One handoff between a bounded game-thread dispatcher and its callback.
 * A false return from the dispatcher does not prove a running callback stopped.
 * Before entry we can cancel safely. After entry only the callback knows the result.
 */
internal class RoomOperation<T> {
    enum class State { NEW, QUEUED, RUNNING, WAIT_EXPIRED, CANCELLED, FINISHED }

    @Volatile var state = State.NEW
        private set
    private var result: Result<T>? = null

    /** Complete on the caller in the normal case, or on the worker after a late finish. */
    fun execute(
        dispatch: (Runnable) -> Boolean,
        work: () -> T,
        complete: (Result<T>) -> Unit
    ) {
        synchronized(this) {
            check(state == State.NEW) { "RoomOperation is single-use" }
            state = State.QUEUED
        }
        val task = Runnable {
            synchronized(this) {
                if (state != State.QUEUED) return@Runnable
                state = State.RUNNING
            }
            val outcome = runCatching(work)
            val late = synchronized(this) {
                val waiterLeft = state == State.WAIT_EXPIRED
                if (!waiterLeft) result = outcome
                state = State.FINISHED
                waiterLeft
            }
            if (late) complete(outcome)
        }

        val dispatchError = runCatching { dispatch(task) }.exceptionOrNull()
        val outcome = synchronized(this) {
            when (state) {
                State.QUEUED -> {
                    state = State.CANCELLED
                    Result.failure(dispatchError ?: IllegalStateException("room_operation_not_started"))
                }
                State.RUNNING -> {
                    state = State.WAIT_EXPIRED
                    return
                }
                State.FINISHED -> checkNotNull(result)
                else -> error("RoomOperation is single-use")
            }
        }
        complete(outcome)
    }
}
