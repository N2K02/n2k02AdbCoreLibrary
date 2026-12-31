package dev.n2k02.adb.core

import java.io.IOException

/**
 * Opening a libadb stream can block beyond its caller's cancellation. Never
 * publish a shell created by a retired connection manager into a later one.
 * Current-owner/current-session and publication callbacks are evaluated only
 * while holding the same guard used to detach them. Opening/closing never
 * holds that guard, so Quit can still retire a blocked socket.
 */
internal fun <Owner : Any, Session : Any> openOwnedShell(
    guard: Any,
    expectedOwner: Owner,
    currentOwner: () -> Owner?,
    currentSession: () -> Session?,
    publish: (Session) -> Unit,
    open: () -> Session,
    close: (Session) -> Unit,
): Session {
    synchronized(guard) {
        if (currentOwner() !== expectedOwner) throw IOException("ADB transport disconnected")
        currentSession()?.let { return it }
    }
    val candidate = open()
    val selected = synchronized(guard) {
        if (currentOwner() !== expectedOwner) null
        else currentSession() ?: candidate.also(publish)
    }
    // A late candidate or redundant open is never sent a command. Close only
    // it, never the replacement selected for a different manager.
    if (selected !== candidate) {
        try { close(candidate) } catch (_: Exception) {
            // The retired manager is disconnected independently; do not let a
            // stale candidate's close failure invalidate its replacement.
        }
    }
    return selected ?: throw IOException("ADB transport disconnected")
}
