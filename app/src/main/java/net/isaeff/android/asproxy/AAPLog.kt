package net.isaeff.android.asproxy

import android.os.Handler
import android.os.Looper
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Bounded in-memory log; coalesce main-thread listener updates. */
object AAPLog {
    private const val MAX_LINES = 1000
    private const val MAX_MESSAGE_CHARS = 4096
    private val lock = Any()
    private val lines = ArrayDeque<String>()
    private val listeners = mutableSetOf<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var notificationPending = false

    fun append(message: String) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())
        add("[$timestamp] ${message.take(MAX_MESSAGE_CHARS)}\n")
    }

    internal fun appendStructured(line: String) = add(line.take(MAX_MESSAGE_CHARS) + "\n")

    private fun add(line: String) {
        val schedule = synchronized(lock) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
            if (listeners.isEmpty() || notificationPending) false
            else { notificationPending = true; true }
        }
        if (schedule) main.postDelayed({
            val callbacks = synchronized(lock) {
                notificationPending = false
                listeners.toList()
            }
            callbacks.forEach { callback ->
                try { callback() } catch (_: Exception) { }
            }
        }, 250L)
    }

    fun getLog(): String = synchronized(lock) { lines.joinToString(separator = "") }
    fun addListener(listener: () -> Unit) = synchronized(lock) { listeners.add(listener) }
    fun removeListener(listener: () -> Unit) = synchronized(lock) { listeners.remove(listener) }
}
