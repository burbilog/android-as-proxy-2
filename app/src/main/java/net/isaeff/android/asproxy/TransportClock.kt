package net.isaeff.android.asproxy

import android.os.SystemClock

/** Android elapsed realtime includes deep sleep; JVM tests fall back to nanoTime. */
internal object TransportClock {
    fun elapsedRealtimeNanos(): Long = try {
        SystemClock.elapsedRealtimeNanos()
    } catch (_: RuntimeException) {
        System.nanoTime()
    }
}
