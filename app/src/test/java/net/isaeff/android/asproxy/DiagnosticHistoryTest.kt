package net.isaeff.android.asproxy

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class DiagnosticHistoryTest {
    @get:Rule val folder = TemporaryFolder()

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("Writer did not reach expected state", condition())
    }

    @Test fun boundedRotationPreservesNewestRecordsAcrossWriterRestart() {
        val dir = folder.newFolder()
        val history = DiagnosticHistory({ dir }, fileBudget = 4096)
        history.start()
        try {
            repeat(30) { history.offer("event=" + it + " " + "a".repeat(600)) }
            await { history.counters().written == 30L }
            val current = File(dir, DiagnosticHistory.CURRENT)
            val previous = File(dir, DiagnosticHistory.PREVIOUS)
            assertTrue(current.length() in 1..4096)
            assertTrue(previous.length() in 1..4096)
            assertTrue(dir.listFiles()!!.sumOf { it.length() } <= 8192L)
            val tail = history.readTail(8192)
            assertFalse(tail.contains("event=0 "))
            assertTrue(tail.contains("event=29 "))
            assertTrue(history.readTail(1024).toByteArray().size <= 1024)
        } finally {
            history.close()
            assertTrue(history.awaitStopped(5000))
        }

        DiagnosticHistory({ dir }, fileBudget = 4096).use { next ->
            next.start()
            next.offer("after-restart")
            await { next.counters().written == 1L }
            val tail = next.readTail(8192)
            assertTrue(tail.contains("event=29 "))
            assertTrue(tail.endsWith("after-restart\n"))
            next.close()
            assertTrue(next.awaitStopped(5000))
        }
    }

    @Test fun partialCrashTailIsNotReturnedOrJoinedToNewRecord() {
        val dir = folder.newFolder()
        File(dir, DiagnosticHistory.CURRENT).writeText("complete\npartial")
        val history = DiagnosticHistory({ dir }, fileBudget = 4096)
        try {
            assertEquals("complete\n", history.readTail(4096))
            history.start()
            history.offer("next")
            await { history.counters().written == 1L }
            assertEquals("complete\nnext\n", history.readTail(4096))
        } finally {
            history.close()
            assertTrue(history.awaitStopped(5000))
        }
    }

    @Test fun blockedWriterKeepsBoundedQueueAndDropsNewestWithoutWaiting() {
        val dir = folder.newFolder()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val history = DiagnosticHistory({
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            dir
        }, queueCapacity = 2)
        history.start()
        try {
            history.offer("first")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            repeat(100) { history.offer("queued-$it") }
            assertEquals(2, history.counters().queued)
            assertEquals(98L, history.counters().dropped)
            release.countDown()
            await { history.counters().written == 3L }
            assertEquals("first\nqueued-0\nqueued-1\n", history.readTail())
        } finally {
            release.countDown()
            history.close()
            assertTrue(history.awaitStopped(5000))
        }
    }

    @Test fun diskFailureDropsBatchAndSameWriterRecovers() {
        val path = File(folder.root, "not-yet-directory").apply { writeText("blocked") }
        val history = DiagnosticHistory({ path }, failureBackoffMs = 50)
        history.start()
        try {
            history.offer("lost")
            await { history.counters().dropped == 1L }
            assertEquals(1L, history.counters().failures)
            assertTrue(path.delete())
            history.offer("recovered")
            await { history.counters().written == 1L }
            assertEquals("recovered\n", history.readTail())
        } finally {
            history.close()
            assertTrue(history.awaitStopped(5000))
        }
    }

    @Test fun rejectsOversizedAndMultilineRecords() {
        val history = DiagnosticHistory({ folder.root })
        try {
            history.offer("x".repeat(DiagnosticHistory.MAX_RECORD_BYTES))
            history.offer("injected\nrecord")
            history.offer("valid")
            assertEquals(2L, history.counters().dropped)
            assertEquals(1, history.counters().queued)
        } finally { history.close() }
    }
}
