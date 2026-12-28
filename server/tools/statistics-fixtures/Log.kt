package net.rwhps.server.util.log

object Log {
    fun warn(message: String, error: Throwable) {
        System.err.println("$message (${error.javaClass.simpleName})")
    }
}
