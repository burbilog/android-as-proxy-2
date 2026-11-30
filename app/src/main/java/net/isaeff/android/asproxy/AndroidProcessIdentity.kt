package net.isaeff.android.asproxy

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Process
import java.io.File

/** Process identity for lifecycle fencing; PID is diagnostic only, never a kill handle. */
internal object AndroidProcessIdentity {
    fun currentProcessName(context: Context): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return Application.getProcessName()
        }
        val fromProc = runCatching {
            File("/proc/self/cmdline").readBytes()
                .takeWhile { it != 0.toByte() }
                .toByteArray()
                .toString(Charsets.UTF_8)
                .takeIf { it.isNotBlank() }
        }.getOrNull()
        if (fromProc != null) return fromProc

        @Suppress("DEPRECATION")
        return (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
            ?.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }
            ?.processName
    }

    fun isMainProcess(context: Context): Boolean =
        currentProcessName(context) == context.packageName
}
