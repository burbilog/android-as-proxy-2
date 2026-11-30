package net.isaeff.android.asproxy

import android.app.Service
import android.content.Intent
import android.os.Bundle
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
    const val REGISTER_OBSERVER = 1
    const val OBSERVER_REGISTERED = 2
    const val KILL_SELF = 3
    const val KILL_ACK = 4
}

/** This process is deliberately disposable and is not present in release APKs. */
class TransportParentTokenTestService : Service() {
    private val stopping = AtomicBoolean(false)
    private lateinit var thread: HandlerThread
    private lateinit var messenger: Messenger
    private var observer: Messenger? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("AAP2-test-parent-token").apply { start() }
        messenger = Messenger(Handler(thread.looper) { message ->
            when (message.what) {
                TransportParentTokenTestIpc.REGISTER_OBSERVER -> {
                    observer = message.replyTo
                    send(message.replyTo, TransportParentTokenTestIpc.OBSERVER_REGISTERED)
                }
                TransportIpc.PARENT_ATTACHED -> {
                    // Forward only the positive attach acknowledgement to the
                    // instrumentation process. The child uses this service's
                    // Messenger Binder as both callback and death token.
                    send(observer, message.what, Bundle(message.data))
                }
                TransportParentTokenTestIpc.KILL_SELF -> terminate(message.replyTo)
            }
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onUnbind(intent: Intent?): Boolean {
        terminate(null)
        return false
    }

    private fun send(target: Messenger?, what: Int, data: Bundle = Bundle()) {
        if (target == null) return
        try {
            target.send(Message.obtain(null, what).apply { this.data = data })
        } catch (_: RemoteException) {
            // The observer may already have gone away.
        }
    }

    private fun terminate(replyTo: Messenger?) {
        if (!stopping.compareAndSet(false, true)) return
        send(replyTo, TransportParentTokenTestIpc.KILL_ACK)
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
