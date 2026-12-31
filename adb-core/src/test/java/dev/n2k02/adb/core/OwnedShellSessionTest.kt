package dev.n2k02.adb.core

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class OwnedShellSessionTest {
    private class Owner
    private class Session { var closed = false }

    @Test fun blockedOldOpenCannotReplaceNewManagerShell() {
        val guard = Any()
        val oldOwner = Owner()
        var owner: Owner? = oldOwner
        var shell: Session? = null
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val late = Session()
        val replacement = Session()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Result<Session>> {
                runCatching {
                    openOwnedShell(guard, oldOwner, { owner }, { shell }, { shell = it }, {
                        entered.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                        late
                    }, { it.closed = true })
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            // Simulate the real timeout/quit retirement and new manager's shell publication.
            synchronized(guard) { owner = null; shell = null }
            synchronized(guard) { owner = Owner(); shell = replacement }
            resume.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS).exceptionOrNull() is IOException)
            assertTrue(late.closed)
            assertSame(replacement, shell)
            assertFalse(replacement.closed)
        } finally {
            resume.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun existingShellIsReusedAndMismatchedOwnerCannotOpen() {
        val guard = Any(); val owner = Owner(); val session = Session()
        var shell: Session? = session; var opens = 0
        fun select(expected: Owner) = openOwnedShell(guard, expected, { owner }, { shell }, { shell = it },
            { opens++; Session() }, { it.closed = true })
        assertSame(session, select(owner))
        assertTrue(runCatching { select(Owner()) }.exceptionOrNull() is IOException)
        assertEquals(0, opens)
        assertFalse(session.closed)
    }

    @Test fun newSessionPublishedOnlyForCurrentOwnerAndRedundantOpenClosed() {
        val guard = Any(); val owner = Owner(); val first = Session(); val redundant = Session()
        var shell: Session? = null
        val selected = openOwnedShell(guard, owner, { owner }, { shell }, { shell = it },
            { synchronized(guard) { shell = first }; redundant }, { it.closed = true })
        assertSame(first, selected)
        assertSame(first, shell)
        assertTrue(redundant.closed)
        assertFalse(first.closed)
        shell = null
        val fresh = Session()
        assertSame(fresh, openOwnedShell(guard, owner, { owner }, { shell }, { shell = it },
            { fresh }, { it.closed = true }))
        assertSame(fresh, shell)
    }
}
