package net.isaeff.android.asproxy

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded, single-writer, best-effort diagnostic history. Only the writer
 * touches the files for modification. Readers use bounded tails and tolerate
 * concurrent rotation and incomplete records. No credentials or traffic
 * strings should reach this class; callers supply structured event records.
 */
internal class DiagnosticHistory(
    private val directory: () -> File,
    private val fileBudget: Int = 512 * 1024,
    queueCapacity: Int = 256,
    private val failureBackoffMs: Long = 5_000L
) : AutoCloseable {
    init { require(fileBudget >= MAX_RECORD_BYTES && queueCapacity > 0 && failureBackoffMs > 0) }

    private val stopped = AtomicBoolean()
    private val queue = ArrayBlockingQueue<ByteArray>(queueCapacity)
    private val dropped = AtomicLong()
    private val failures = AtomicLong()
    private val written = AtomicLong()
    private val thread = Thread(::writeLoop, "AAP2-diagnostic-writer").apply { isDaemon = true }

    data class Counters(val queued: Int, val dropped: Long, val failures: Long, val written: Long)
    fun counters() = Counters(queue.size, dropped.get(), failures.get(), written.get())

    fun start() { thread.start() }

    override fun close() {
        stopped.set(true)
        thread.interrupt()
    }

    fun awaitStopped(timeoutMs: Long): Boolean {
        thread.join(timeoutMs)
        return !thread.isAlive
    }

    /** Drop newest on saturation; never wait for disk or a free queue slot. */
    fun offer(record: String) {
        if (stopped.get() || record.length >= MAX_RECORD_BYTES || record.any { it == '\n' || it == '\r' }) {
            dropped.incrementAndGet()
            return
        }
        val bytes = (record + "\n").toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_RECORD_BYTES || !queue.offer(bytes)) dropped.incrementAndGet()
    }

    private fun writeLoop() {
        while (!stopped.get()) {
            try {
                val first = queue.take()
                val batch = ArrayList<ByteArray>(32)
                batch.add(first)
                queue.drainTo(batch, 31)
                var completed = 0
                try {
                    val dir = directory()
                    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory)
                        throw IOException("Cannot create diagnostic directory")
                    for (record in batch) {
                        append(dir, record)
                        completed++
                        written.incrementAndGet()
                    }
                } catch (_: Exception) {
                    failures.incrementAndGet()
                    dropped.addAndGet((batch.size - completed).toLong())
                    Thread.sleep(failureBackoffMs)
                }
            } catch (_: InterruptedException) {
                // Close may interrupt queue wait or failure backoff.
            }
        }
    }

    private fun append(dir: File, record: ByteArray) {
        val current = File(dir, CURRENT)
        val previous = File(dir, PREVIOUS)
        // Recover a crash-truncated tail before appending. Search only one
        // record's worth of bytes, never scan an unbounded damaged file.
        if (current.exists()) RandomAccessFile(current, "rw").use { file ->
            if (file.length() > fileBudget) file.setLength(0)
            val end = file.length()
            if (end > 0) {
                file.seek(end - 1)
                if (file.read() != 10) {
                    var pos = end - 1
                    val lower = (end - MAX_RECORD_BYTES).coerceAtLeast(0L)
                    var keep = 0L
                    while (pos >= lower) {
                        file.seek(pos)
                        if (file.read() == 10) { keep = pos + 1; break }
                        pos--
                    }
                    file.setLength(keep)
                }
            }
        }
        if (previous.length() > fileBudget && !previous.delete())
            throw IOException("Cannot remove oversized diagnostic history")
        if (current.length() + record.size > fileBudget) {
            if (previous.exists() && !previous.delete())
                throw IOException("Cannot remove previous diagnostic history")
            if (!current.renameTo(previous)) throw IOException("Cannot rotate diagnostic history")
        }
        RandomAccessFile(current, "rw").use { file ->
            file.seek(file.length())
            file.write(record)
        }
    }

    /** Call off main thread. History is best-effort, not a transactional snapshot. */
    fun readTail(maxBytes: Int = 32 * 1024): String {
        require(maxBytes in 1..2 * fileBudget)
        return try {
            val dir = directory()
            val current = readFileTail(File(dir, CURRENT), maxBytes)
            val remaining = (maxBytes - current.toByteArray(Charsets.UTF_8).size).coerceAtLeast(0)
            val previous = if (remaining > 0) readFileTail(File(dir, PREVIOUS), remaining) else ""
            previous + current
        } catch (_: Exception) { "" }
    }

    private fun readFileTail(path: File, limit: Int): String {
        if (!path.isFile) return ""
        return RandomAccessFile(path, "r").use { file ->
            val end = file.length()
            val count = minOf(end, limit.toLong(), fileBudget.toLong()).toInt()
            if (count == 0) return@use ""
            file.seek(end - count)
            val bytes = ByteArray(count)
            file.readFully(bytes)
            val start = if (end > count) bytes.indexOf(10.toByte()) + 1 else 0
            val last = bytes.lastIndexOf(10.toByte())
            if (last < start || (end > count && start == 0)) ""
            else String(bytes, start, last - start + 1, Charsets.UTF_8)
        }
    }

    companion object {
        const val MAX_RECORD_BYTES = 4096
        const val CURRENT = "events.log"
        const val PREVIOUS = "events.previous.log"
    }
}
