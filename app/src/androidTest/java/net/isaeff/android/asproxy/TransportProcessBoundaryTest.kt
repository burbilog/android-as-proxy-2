package net.isaeff.android.asproxy

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.app.ActivityManager
import android.app.Service
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.content.pm.PackageManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class TransportProcessBoundaryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private data class Event(val what: Int, val data: Bundle)

    private data class Bound(
        val messenger: Messenger,
        val binder: IBinder,
        val connection: ServiceConnection,
        val death: CountDownLatch
    )

    private fun callback(events: LinkedBlockingQueue<Event>) = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            events.offer(Event(message.what, Bundle(message.data)))
            true
        }
    )

    private fun bind(serviceClass: Class<out Service>): Bound {
        val connected = CountDownLatch(1)
        val death = CountDownLatch(1)
        val messenger = AtomicReference<Messenger?>()
        val binder = AtomicReference<IBinder?>()
        val failure = AtomicReference<Exception?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName, service: IBinder) {
                try {
                    service.linkToDeath({ death.countDown() }, 0)
                    binder.set(service)
                    messenger.set(Messenger(service))
                } catch (e: Exception) {
                    failure.set(e)
                } finally {
                    connected.countDown()
                }
            }

            override fun onServiceDisconnected(name: android.content.ComponentName) = Unit
            override fun onBindingDied(name: android.content.ComponentName) = Unit
            override fun onNullBinding(name: android.content.ComponentName) {
                failure.set(IllegalStateException("Service returned a null binding"))
                connected.countDown()
            }
        }

        val accepted = context.bindService(
            Intent(context, serviceClass), connection, Context.BIND_AUTO_CREATE)
        assertTrue("bindService failed for " + serviceClass.simpleName, accepted)
        if (!connected.await(10, TimeUnit.SECONDS)) {
            runCatching { context.unbindService(connection) }
            throw AssertionError("Timed out binding " + serviceClass.simpleName)
        }
        failure.get()?.let {
            runCatching { context.unbindService(connection) }
            throw AssertionError("Could not attach Binder death recipient", it)
        }
        return Bound(
            requireNotNull(messenger.get()),
            requireNotNull(binder.get()),
            connection,
            death
        )
    }

    private fun command(
        what: Int,
        replyTo: Messenger,
        generation: String? = null,
        parentToken: IBinder? = null
    ) = Message.obtain(null, what).apply {
        this.replyTo = replyTo
        data = Bundle().apply {
            putInt(TransportIpc.KEY_VERSION, TransportIpc.VERSION)
            if (generation != null) putString(TransportIpc.KEY_GENERATION_ID, generation)
            if (parentToken != null) putBinder(TransportIpc.KEY_PARENT_TOKEN, parentToken)
        }
    }

    private fun await(events: LinkedBlockingQueue<Event>, what: Int, seconds: Long = 5): Event {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        val deferred = mutableListOf<Event>()
        try {
            while (true) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Timed out waiting for IPC message " + what }
                val event = events.poll(remaining, TimeUnit.NANOSECONDS)
                    ?: error("Timed out waiting for IPC message " + what)
                if (event.what == what) return event
                deferred += event
                if (event.what == TransportIpc.ERROR) {
                    error("Child IPC error: " +
                        event.data.getString(TransportIpc.KEY_ERROR_CODE))
                }
            }
        } finally {
            deferred.forEach(events::offer)
        }
    }

    private fun awaitError(
        events: LinkedBlockingQueue<Event>,
        expectedCode: String,
        seconds: Long = 5
    ): Event {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val remaining = deadline - System.nanoTime()
            check(remaining > 0) { "Timed out waiting for IPC error " + expectedCode }
            val event = events.poll(remaining, TimeUnit.NANOSECONDS)
                ?: error("Timed out waiting for IPC error " + expectedCode)
            if (event.what == TransportIpc.ERROR) {
                val code = event.data.getString(TransportIpc.KEY_ERROR_CODE)
                check(code == expectedCode) {
                    "Expected IPC error " + expectedCode + " but got " + code
                }
                return event
            }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    @Test
    fun childIsSeparateSameUidProcessAndCanReadExistingKeystoreIdentity() {
        val serviceInfo = context.packageManager.getServiceInfo(
            ComponentName(context, TransportExecutorService::class.java), 0
        )
        assertEquals(context.packageName + ":transport", serviceInfo.processName)
        assertTrue("Transport service must be Direct-Boot-aware", serviceInfo.directBootAware)
        assertTrue("Transport service must not be exported", !serviceInfo.exported)
        assertEquals("Transport child must not be a foreground service", 0,
            serviceInfo.foregroundServiceType)

        val expectedKey = runCatching {
            AndroidKeystoreIdentity.getExisting(context).getPublicKeyBlob()
        }.getOrNull()
        assumeTrue("This test requires an already enrolled device identity", expectedKey != null)

        val events = LinkedBlockingQueue<Event>()
        val parentCallback = callback(events)
        val generation = UUID.randomUUID().toString()
        val parentToken = Binder()
        val bindStartedMs = SystemClock.elapsedRealtime()
        val child = bind(TransportExecutorService::class.java)
        val bindDurationMs = SystemClock.elapsedRealtime() - bindStartedMs
        try {
            child.messenger.send(command(TransportIpc.IDENTIFY, parentCallback))
            val info = await(events, TransportIpc.INFO).data
            assertEquals(context.packageName + ":transport",
                info.getString(TransportIpc.KEY_PROCESS_NAME))
            assertEquals(context.applicationInfo.uid, info.getInt(TransportIpc.KEY_UID))
            val childPid = info.getInt(TransportIpc.KEY_PID)
            assertNotEquals(Process.myPid(), childPid)

            val activityManager =
                context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val childPssKb = activityManager.getProcessMemoryInfo(intArrayOf(childPid))
                .firstOrNull()?.totalPss ?: -1
            val childImportance = activityManager.runningAppProcesses
                ?.firstOrNull { it.pid == childPid }?.importance ?: -1
            Log.i(
                "AAP2-TRANSPORT-P0",
                "BIND_MS=" + bindDurationMs +
                    " CHILD_PID=" + childPid +
                    " CHILD_PSS_KB=" + childPssKb +
                    " CHILD_IMPORTANCE=" + childImportance
            )

            child.messenger.send(command(
                TransportIpc.ATTACH_PARENT, parentCallback, generation, parentToken
            ))
            assertEquals(generation,
                await(events, TransportIpc.PARENT_ATTACHED).data
                    .getString(TransportIpc.KEY_GENERATION_ID))

            child.messenger.send(command(
                TransportIpc.CHECK_EXISTING_IDENTITY, parentCallback, generation
            ))
            val identity = await(events, TransportIpc.IDENTITY_RESULT).data
            assertEquals(TransportIpc.RESULT_OK,
                identity.getString(TransportIpc.KEY_RESULT))
            assertEquals(sha256(requireNotNull(expectedKey)),
                identity.getString(TransportIpc.KEY_PUBLIC_KEY_SHA256))

            child.messenger.send(command(TransportIpc.STOP, parentCallback, generation))
            assertEquals("STOP_REQUESTED",
                await(events, TransportIpc.STOP_ACCEPTED).data
                    .getString(TransportIpc.KEY_REASON))
            assertTrue("Child Binder did not die after self-termination",
                child.death.await(10, TimeUnit.SECONDS))
        } finally {
            runCatching { context.unbindService(child.connection) }
        }
    }

    @Test
    fun childRejectsStaleGenerationAndSecondParentAttachment() {
        val events = LinkedBlockingQueue<Event>()
        val parentCallback = callback(events)
        val firstGeneration = UUID.randomUUID().toString()
        val secondGeneration = UUID.randomUUID().toString()
        val firstToken = Binder()
        val secondToken = Binder()
        val child = bind(TransportExecutorService::class.java)
        try {
            val badVersion = Message.obtain(null, TransportIpc.IDENTIFY).apply {
                replyTo = parentCallback
                data = Bundle().apply {
                    putInt(TransportIpc.KEY_VERSION, TransportIpc.VERSION + 1)
                }
            }
            child.messenger.send(badVersion)
            awaitError(events, TransportIpc.ERROR_BAD_VERSION)

            child.messenger.send(
                command(
                    TransportIpc.ATTACH_PARENT,
                    parentCallback,
                    firstGeneration,
                    firstToken
                )
            )
            await(events, TransportIpc.PARENT_ATTACHED)

            child.messenger.send(
                command(
                    TransportIpc.ATTACH_PARENT,
                    parentCallback,
                    secondGeneration,
                    secondToken
                )
            )
            awaitError(events, TransportIpc.ERROR_BUSY)

            child.messenger.send(
                command(TransportIpc.STOP, parentCallback, secondGeneration)
            )
            awaitError(events, TransportIpc.ERROR_BAD_GENERATION)

            // The stale STOP and second parent did not retire or adopt the child.
            child.messenger.send(command(TransportIpc.IDENTIFY, parentCallback))
            assertEquals(
                context.packageName + ":transport",
                await(events, TransportIpc.INFO).data
                    .getString(TransportIpc.KEY_PROCESS_NAME)
            )

            child.messenger.send(
                command(TransportIpc.STOP, parentCallback, firstGeneration)
            )
            assertEquals(
                "STOP_REQUESTED",
                await(events, TransportIpc.STOP_ACCEPTED).data
                    .getString(TransportIpc.KEY_REASON)
            )
            assertTrue(
                "Child Binder did not die after valid STOP",
                child.death.await(10, TimeUnit.SECONDS)
            )
        } finally {
            runCatching { context.unbindService(child.connection) }
        }
    }

    @Test
    fun childSelfTerminatesAfterItsLastBindingIsReleased() {
        val child = bind(TransportExecutorService::class.java)
        context.unbindService(child.connection)
        assertTrue("Child process survived unbind/onDestroy",
            child.death.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun childSelfTerminatesWhenItsParentBinderDies() {
        val events = LinkedBlockingQueue<Event>()
        val parentCallback = callback(events)
        val generation = UUID.randomUUID().toString()
        val parent = bind(TransportParentTokenTestService::class.java)
        val child = bind(TransportExecutorService::class.java)
        try {
            child.messenger.send(command(
                TransportIpc.ATTACH_PARENT, parentCallback, generation, parent.binder
            ))
            await(events, TransportIpc.PARENT_ATTACHED)

            parent.messenger.send(Message.obtain(null,
                TransportParentTokenTestIpc.KILL_SELF).apply {
                replyTo = parentCallback
            })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            val observed = mutableSetOf<Int>()
            while (!observed.containsAll(setOf(
                    TransportParentTokenTestIpc.KILL_ACK,
                    TransportIpc.PARENT_DIED))) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Timed out waiting for parent/child death notifications" }
                val event = events.poll(remaining, TimeUnit.NANOSECONDS)
                    ?: error("Timed out waiting for parent/child death notifications")
                observed += event.what
            }
            assertTrue("Parent Binder did not die",
                parent.death.await(5, TimeUnit.SECONDS))
            assertTrue("Child did not self-terminate after parent Binder death",
                child.death.await(10, TimeUnit.SECONDS))
        } finally {
            runCatching { context.unbindService(child.connection) }
            runCatching { context.unbindService(parent.connection) }
        }
    }
}
