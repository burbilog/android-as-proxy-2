package net.isaeff.android.asproxy

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import java.util.concurrent.atomic.AtomicBoolean

/** Debug-only remote Binder owner used to exercise parent-death handling. */
internal object TransportParentTokenTestIpc {
    const val KILL_SELF = 1
    const val KILL_ACK = 2
}

/** This process is deliberately disposable and is not present in release APKs. */
class TransportParentTokenTestService : Service() {
    private val stopping = AtomicBoolean(false)
    private lateinit var thread: HandlerThread
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("AAP2-test-parent-token").apply { start() }
        messenger = Messenger(Handler(thread.looper) { message ->
            if (message.what == TransportParentTokenTestIpc.KILL_SELF) {
                terminate(message.replyTo)
            }
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        terminate(null)
        return false
    }

    private fun terminate(replyTo: Messenger?) {
        if (!stopping.compareAndSet(false, true)) return
        try {
            replyTo?.send(Message.obtain(null, TransportParentTokenTestIpc.KILL_ACK))
        } catch (_: RemoteException) {
            // The test process may already have gone away.
        }
        Thread({
            try {
                Thread.sleep(250)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            Process.killProcess(Process.myPid())
        }, "AAP2-test-parent-token-exit").apply {
            isDaemon = true
            start()
        }
    }

    override fun onDestroy() {
        if (::thread.isInitialized) thread.quitSafely()
        super.onDestroy()
    }
}
