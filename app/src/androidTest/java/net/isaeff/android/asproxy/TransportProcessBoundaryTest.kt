package net.isaeff.android.asproxy

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.app.ActivityManager
import android.app.Service
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class TransportProcessBoundaryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private data class Event(val what: Int, val data: Bundle)

    private data class Bound(
        val boundContext: Context,
        private val messengerRef: AtomicReference<Messenger?>,
        private val binderRef: AtomicReference<IBinder?>,
        val connection: ServiceConnection,
        val death: CountDownLatch,
        val disconnected: CountDownLatch,
        val reconnected: CountDownLatch,
        val reconnectedDeath: CountDownLatch
    ) {
        val messenger: Messenger get() = requireNotNull(messengerRef.get())
        val binder: IBinder get() = requireNotNull(binderRef.get())
    }

    private fun callback(events: LinkedBlockingQueue<Event>) = Messenger(
        Handler(Looper.getMainLooper()) { message ->
            events.offer(Event(message.what, Bundle(message.data)))
            true
        }
    )

    private fun bind(
        serviceClass: Class<out Service>,
        bindContext: Context = context
    ): Bound {
        val connected = CountDownLatch(1)
        val death = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val reconnected = CountDownLatch(1)
        val reconnectedDeath = CountDownLatch(1)
        val connectionCount = AtomicInteger(0)
        val messenger = AtomicReference<Messenger?>()
        val binder = AtomicReference<IBinder?>()
        val failure = AtomicReference<Exception?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: android.content.ComponentName, service: IBinder) {
                try {
                    val ordinal = connectionCount.incrementAndGet()
                    val deathLatch = if (ordinal == 1) death else reconnectedDeath
                    service.linkToDeath({ deathLatch.countDown() }, 0)
                    binder.set(service)
                    messenger.set(Messenger(service))
                    if (ordinal > 1) reconnected.countDown()
                } catch (e: Exception) {
                    failure.set(e)
                } finally {
                    connected.countDown()
                }
            }

            override fun onServiceDisconnected(name: android.content.ComponentName) {
                disconnected.countDown()
            }
            override fun onBindingDied(name: android.content.ComponentName) = Unit
            override fun onNullBinding(name: android.content.ComponentName) {
                failure.set(IllegalStateException("Service returned a null binding"))
                connected.countDown()
            }
        }

        val accepted = bindContext.bindService(
            Intent(bindContext, serviceClass), connection, Context.BIND_AUTO_CREATE)
        assertTrue("bindService failed for " + serviceClass.simpleName, accepted)
        if (!connected.await(10, TimeUnit.SECONDS)) {
            runCatching { bindContext.unbindService(connection) }
            throw AssertionError("Timed out binding " + serviceClass.simpleName)
        }
        failure.get()?.let {
            runCatching { bindContext.unbindService(connection) }
            throw AssertionError("Could not attach Binder death recipient", it)
        }
        return Bound(
            bindContext,
            messenger,
            binder,
            connection,
            death,
            disconnected,
            reconnected,
            reconnectedDeath
        )
    }

    private fun unbindAndAwaitReboundDeath(bound: Bound) {
        runCatching { bound.boundContext.unbindService(bound.connection) }
        // Allow a Binder callback already queued by ActivityManager to arrive.
        if (bound.reconnected.await(1, TimeUnit.SECONDS)) {
            assertTrue(
                "Android recreated child process did not die after unbind",
                bound.reconnectedDeath.await(10, TimeUnit.SECONDS)
            )
        }
    }

    private fun command(
        what: Int,
        replyTo: Messenger,
        generation: String? = null,
        parentToken: IBinder? = null,
        parentInstanceId: String? = generation
    ) = Message.obtain(null, what).apply {
        this.replyTo = replyTo
        data = Bundle().apply {
            putInt(TransportIpc.KEY_VERSION, TransportIpc.VERSION)
            if (generation != null) putString(TransportIpc.KEY_GENERATION_ID, generation)
            if (parentInstanceId != null)
                putString(TransportIpc.KEY_PARENT_INSTANCE_ID, parentInstanceId)
            if (parentToken != null) putBinder(TransportIpc.KEY_PARENT_TOKEN, parentToken)
        }
    }

    private fun await(events: LinkedBlockingQueue<Event>, what: Int, seconds: Long = 5): Event {
        val deadline = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(seconds)
        val deferred = mutableListOf<Event>()
        try {
            while (true) {
                val remaining = deadline - SystemClock.elapsedRealtimeNanos()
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
        val deadline = SystemClock.elapsedRealtimeNanos() + TimeUnit.SECONDS.toNanos(seconds)
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtimeNanos()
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

    @Suppress("DEPRECATION")
    private fun runningService(className: String): ActivityManager.RunningServiceInfo? {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE)
            .firstOrNull { it.service.className == className }
    }

    private fun isProcessRunning(processName: String): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.runningAppProcesses?.any { it.processName == processName } == true
    }

    private fun processImportance(pid: Int): Int {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.runningAppProcesses?.firstOrNull { it.pid == pid }?.importance ?: -1
    }

    private suspend fun awaitForegroundSupervisor(timeoutMs: Long) {
        withTimeout(timeoutMs) {
            while (true) {
                val parent = runningService(SocksForegroundService::class.java.name)
                val child = runningService(TransportExecutorService::class.java.name)
                if (DirectBootTunnelProfile.wantsConnection(context) &&
                    parent?.foreground == true &&
                    child != null && child.clientCount > 0) {
                    return@withTimeout
                }
                delay(250)
            }
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    @Test
    fun measureActiveTransportChildWhileParentForegroundServiceRuns() = runBlocking<Unit> {
        assertTrue("A1 requires an enrolled Direct Boot profile",
            DirectBootTunnelProfile.hasProfile(context))

        val parentName = SocksForegroundService::class.java.name
        val childName = TransportExecutorService::class.java.name
        val parentBefore = runningService(parentName)
        val childBefore = runningService(childName)
        if (!DirectBootTunnelProfile.wantsConnection(context) ||
            parentBefore?.foreground != true ||
            childBefore == null || childBefore.clientCount == 0) {
            val intent = Intent(context, SocksForegroundService::class.java).apply {
                action = SocksForegroundService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
            else context.startService(intent)
        }

        // ConnectionStateHolder is process-local. Instrumentation runs in a
        // separate process, so observe Android's real service and Binder
        // client state rather than reading an unrelated StateFlow instance.
        awaitForegroundSupervisor(60_000L)
        val parentService = requireNotNull(runningService(parentName))
        val childService = requireNotNull(runningService(childName))
        assertTrue("SocksForegroundService must be foreground", parentService.foreground)
        assertTrue("Transport child must be bound by the parent supervisor",
            childService.clientCount > 0)
        val parentImportance = processImportance(parentService.pid)
        assertTrue("Parent FGS process importance: $parentImportance",
            parentImportance in 0..ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)

        val events = LinkedBlockingQueue<Event>()
        val parentCallback = callback(events)
        val bindStartedMs = SystemClock.elapsedRealtime()
        val child = bind(TransportExecutorService::class.java)
        val bindDurationMs = SystemClock.elapsedRealtime() - bindStartedMs
        try {
            child.messenger.send(command(TransportIpc.IDENTIFY, parentCallback))
            val info = await(events, TransportIpc.INFO).data
            assertEquals(context.packageName + ".transport",
                info.getString(TransportIpc.KEY_PROCESS_NAME))
            assertEquals(context.applicationInfo.uid, info.getInt(TransportIpc.KEY_UID))
            val childPid = info.getInt(TransportIpc.KEY_PID)
            assertNotEquals(Process.myPid(), childPid)

            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val childPssKb = manager.getProcessMemoryInfo(intArrayOf(childPid))
                .firstOrNull()?.totalPss ?: -1
            val childImportance = processImportance(childPid)
            assertTrue("Bound child must not be cached while parent FGS is active: $childImportance",
                childImportance in 0..ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE)
            assertTrue("Child PSS must be available: $childPssKb", childPssKb > 0)
            File(context.filesDir, "a1-ci-transport-attach.json").writeText(
                JSONObject()
                    .put("parent_fgs_active", true)
                    .put("test_attach_bind_ms", bindDurationMs)
                    .put("parent_importance", parentImportance)
                    .put("child_pid", childPid)
                    .put("child_pss_kb", childPssKb)
                    .put("child_importance", childImportance)
                    .toString()
            )
            Log.i("AAP2-TRANSPORT-P0",
                "PARENT_FGS_ACTIVE=true TEST_ATTACH_BIND_MS=$bindDurationMs " +
                    "PARENT_IMPORTANCE=$parentImportance CHILD_PID=$childPid " +
                    "CHILD_PSS_KB=$childPssKb CHILD_IMPORTANCE=$childImportance")
        } finally {
            // The main supervisor remains bound and retains ownership.
            child.boundContext.unbindService(child.connection)
        }
    }

    @Test
    fun stopForegroundSupervisorBeforeStandaloneChildLifecycleTests() = runBlocking<Unit> {
        assertTrue("A1 requires an enrolled Direct Boot profile",
            DirectBootTunnelProfile.hasProfile(context))
        val parentName = SocksForegroundService::class.java.name
        if (DirectBootTunnelProfile.wantsConnection(context) ||
            runningService(parentName) != null) {
            context.startService(Intent(context, SocksForegroundService::class.java).apply {
                action = SocksForegroundService.ACTION_STOP
            })
        }

        withTimeout(30_000L) {
            while (DirectBootTunnelProfile.wantsConnection(context) ||
                runningService(parentName) != null) {
                delay(100)
            }
        }
        assertFalse("Standalone child tests require desired_running=false",
            DirectBootTunnelProfile.wantsConnection(context))

        val processName = context.packageName + ".transport"
        withTimeout(10_000L) {
            while (isProcessRunning(processName)) delay(100)
        }
        assertFalse("Transport process survived confirmed foreground-service STOP",
            isProcessRunning(processName))
        Log.i("AAP2-TRANSPORT-P0", "FOREGROUND_SUPERVISOR_PAUSED_FOR_ISOLATED_TESTS")
    }

    @Test
    fun resumeForegroundSupervisorAfterStandaloneChildLifecycleTests() = runBlocking<Unit> {
        assertTrue("Enrolled profile must remain available", DirectBootTunnelProfile.hasProfile(context))
        val intent = Intent(context, SocksForegroundService::class.java).apply {
            action = SocksForegroundService.ACTION_START
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(intent)
        else context.startService(intent)
        awaitForegroundSupervisor(60_000L)
        assertTrue("Explicit restart did not restore desired_running",
            DirectBootTunnelProfile.wantsConnection(context))
        assertTrue("Foreground service did not resume",
            runningService(SocksForegroundService::class.java.name)?.foreground == true)
        assertTrue("Transport child was not rebound by the supervisor",
            (runningService(TransportExecutorService::class.java.name)?.clientCount ?: 0) > 0)
        Log.i("AAP2-TRANSPORT-P0", "FOREGROUND_SUPERVISOR_RESUMED_AFTER_ISOLATED_TESTS")
    }

    @Test
    fun childIsSeparateSameUidProcessAndCanReadExistingKeystoreIdentity() {
        val serviceInfo = context.packageManager.getServiceInfo(
            ComponentName(context, TransportExecutorService::class.java), 0
        )
        assertEquals(context.packageName + ".transport", serviceInfo.processName)
        assertTrue("Transport service must be Direct-Boot-aware", serviceInfo.directBootAware)
        assertTrue("Transport service must not be exported", !serviceInfo.exported)
        assertEquals("Transport child must not be a foreground service", 0,
            serviceInfo.foregroundServiceType)

        val expectedKey = runCatching {
            AndroidKeystoreIdentity.getExisting(context).getPublicKeyBlob()
        }.getOrNull()
        assertTrue("A1 transport test requires an already enrolled identity", expectedKey != null)

        val events = LinkedBlockingQueue<Event>()
        val parentCallback = callback(events)
        val parentToken = Binder()
        val generation = UUID.randomUUID().toString()
        val bindStartedMs = SystemClock.elapsedRealtime()
        val child = bind(TransportExecutorService::class.java)
        val bindDurationMs = SystemClock.elapsedRealtime() - bindStartedMs
        try {
            child.messenger.send(command(TransportIpc.IDENTIFY, parentCallback))
            val info = await(events, TransportIpc.INFO).data
            assertEquals(context.packageName + ".transport",
                info.getString(TransportIpc.KEY_PROCESS_NAME))
            assertEquals(context.applicationInfo.uid, info.getInt(TransportIpc.KEY_UID))
            val childPid = info.getInt(TransportIpc.KEY_PID)
            assertNotEquals(Process.myPid(), childPid)

            val activityManager =
                context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val childPssKb = runCatching {
                activityManager.getProcessMemoryInfo(intArrayOf(childPid))
                    .firstOrNull()?.totalPss
            }.getOrNull() ?: -1
            val childImportance = runCatching {
                activityManager.runningAppProcesses
                    ?.firstOrNull { it.pid == childPid }?.importance
            }.getOrNull() ?: -1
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
            assertEquals(
                generation,
                await(events, TransportIpc.IDENTITY_CHECK_STARTED, 10).data
                    .getString(TransportIpc.KEY_GENERATION_ID)
            )
            val identity = await(events, TransportIpc.IDENTITY_RESULT, 20).data
            assertEquals(TransportIpc.RESULT_OK,
                identity.getString(TransportIpc.KEY_RESULT))
            assertTrue(
                "Keystore check duration was not reported",
                identity.getLong(TransportIpc.KEY_DURATION_MS, -1) >= 0
            )
            assertEquals(sha256(requireNotNull(expectedKey)),
                identity.getString(TransportIpc.KEY_PUBLIC_KEY_SHA256))
            assertTrue(
                "Child process could not sign with the existing Keystore private key",
                identity.getInt(TransportIpc.KEY_SIGNATURE_SIZE, 0) > 0
            )

            child.messenger.send(command(TransportIpc.STOP, parentCallback, generation))
            assertEquals("STOP_REQUESTED",
                await(events, TransportIpc.STOP_ACCEPTED).data
                    .getString(TransportIpc.KEY_REASON))
            assertTrue("Child Binder did not die after self-termination",
                child.death.await(10, TimeUnit.SECONDS))
        } finally {
            unbindAndAwaitReboundDeath(child)
        }
    }

    @Test
    fun childRejectsStaleGenerationAndSecondParentAttachment() {
        val events = LinkedBlockingQueue<Event>()
        val parentCallback = callback(events)
        val parentToken = Binder()
        val secondParentToken = Binder()
        val firstGeneration = UUID.randomUUID().toString()
        val secondGeneration = UUID.randomUUID().toString()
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

            // The callback alone is not an ownership token. Reject an
            // attachment that omits the independent parent-lifetime Binder.
            child.messenger.send(
                command(TransportIpc.ATTACH_PARENT, parentCallback, firstGeneration)
            )
            awaitError(events, TransportIpc.ERROR_BAD_PARENT_TOKEN)

            child.messenger.send(
                command(
                    TransportIpc.ATTACH_PARENT,
                    parentCallback,
                    firstGeneration,
                    parentToken
                )
            )
            await(events, TransportIpc.PARENT_ATTACHED)

            child.messenger.send(
                command(
                    TransportIpc.ATTACH_PARENT,
                    parentCallback,
                    secondGeneration,
                    secondParentToken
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
                context.packageName + ".transport",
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
            unbindAndAwaitReboundDeath(child)
        }
    }

    @Test
    fun androidRebindsAfterChildDeathAndParentMustUnbindTheNewInstance() {
        val events = LinkedBlockingQueue<Event>()
        val parentCallback = callback(events)
        val parentToken = Binder()
        val generation = UUID.randomUUID().toString()
        val child = bind(TransportExecutorService::class.java)
        try {
            child.messenger.send(
                command(TransportIpc.ATTACH_PARENT, parentCallback, generation, parentToken)
            )
            await(events, TransportIpc.PARENT_ATTACHED)

            child.messenger.send(command(TransportIpc.IDENTIFY, parentCallback))
            val oldPid = await(events, TransportIpc.INFO).data
                .getInt(TransportIpc.KEY_PID)

            child.messenger.send(command(TransportIpc.STOP, parentCallback, generation))
            await(events, TransportIpc.STOP_ACCEPTED)
            assertTrue("Original child process did not die",
                child.death.await(10, TimeUnit.SECONDS))
            assertTrue(
                "ServiceConnection did not report the child process disconnection",
                child.disconnected.await(5, TimeUnit.SECONDS)
            )

            // Android keeps a BIND_AUTO_CREATE binding alive after process death
            // and may reconnect it to a freshly created service process. The
            // parent must unbind this stale connection before starting a new generation.
            assertTrue(
                "Android did not reconnect the still-active bound service",
                child.reconnected.await(10, TimeUnit.SECONDS)
            )
            child.messenger.send(command(TransportIpc.IDENTIFY, parentCallback))
            val newPid = await(events, TransportIpc.INFO).data
                .getInt(TransportIpc.KEY_PID)
            assertNotEquals("Rebound service must be a fresh child process", oldPid, newPid)

            child.messenger.send(command(TransportIpc.STOP, parentCallback, generation))
            awaitError(events, TransportIpc.ERROR_BAD_GENERATION)

            context.unbindService(child.connection)
            assertTrue(
                "Recreated child did not die after parent unbound the stale service",
                child.reconnectedDeath.await(10, TimeUnit.SECONDS)
            )
        } finally {
            runCatching { context.unbindService(child.connection) }
        }
    }

    @Test
    fun repeatedBindUnbindCyclesReleaseEveryChildProcess() {
        repeat(10) { cycle ->
            val child = bind(TransportExecutorService::class.java)
            unbindAndAwaitReboundDeath(child)
            assertTrue(
                "Child process survived unbind/onDestroy at cycle " + cycle,
                child.death.await(5, TimeUnit.SECONDS)
            )
        }
    }

    @Test
    fun blockedWorkerDoesNotPreventStopAndEmergencyWatchdog() {
        val events = LinkedBlockingQueue<Event>()
        val parentCallback = callback(events)
        val parentToken = Binder()
        val generation = UUID.randomUUID().toString()
        val child = bind(TransportExecutorService::class.java)
        try {
            child.messenger.send(
                command(TransportIpc.ATTACH_PARENT, parentCallback, generation, parentToken)
            )
            await(events, TransportIpc.PARENT_ATTACHED)

            child.messenger.send(
                command(TransportIpc.TEST_BLOCK_WORKER, parentCallback, generation)
            )
            await(events, TransportIpc.TEST_WORKER_BLOCKED)

            // A worker is now permanently blocked. IPC and the parent callback
            // must remain responsive so STOP can still reach the watchdog.
            child.messenger.send(command(TransportIpc.IDENTIFY, parentCallback))
            assertEquals(
                context.packageName + ".transport",
                await(events, TransportIpc.INFO).data
                    .getString(TransportIpc.KEY_PROCESS_NAME)
            )

            val stopStartedMs = SystemClock.elapsedRealtime()
            child.messenger.send(command(TransportIpc.STOP, parentCallback, generation))
            await(events, TransportIpc.STOP_ACCEPTED)
            val childDied = child.death.await(2, TimeUnit.SECONDS)
            val stopToDeathMs = SystemClock.elapsedRealtime() - stopStartedMs
            Log.i("AAP2-TRANSPORT-P0", "BLOCKED_WORKER_STOP_TO_DEATH_MS=" + stopToDeathMs)
            assertTrue(
                "Emergency watchdog did not kill child within 2 seconds with a blocked worker",
                childDied && stopToDeathMs < 2_000
            )
            File(context.filesDir, "a1-ci-transport-blocked-worker.json").writeText(
                JSONObject()
                    .put("child_died", childDied)
                    .put("blocked_worker_stop_to_death_ms", stopToDeathMs)
                    .toString()
            )
        } finally {
            unbindAndAwaitReboundDeath(child)
        }
    }

    @Test
    fun childSelfTerminatesWhenItsParentLifetimeTokenDies() {
        val events = LinkedBlockingQueue<Event>()
        val testObserver = callback(events)
        val generation = UUID.randomUUID().toString()
        val parent = bind(TransportParentTokenTestService::class.java)
        val child = bind(TransportExecutorService::class.java)
        try {
            parent.messenger.send(
                Message.obtain(null, TransportParentTokenTestIpc.REGISTER_OBSERVER).apply {
                    replyTo = testObserver
                }
            )
            val observerRegistered =
                await(events, TransportParentTokenTestIpc.OBSERVER_REGISTERED)

            // The lifetime token is hosted by the killable fixture process;
            // the event callback remains in this instrumentation process.
            val parentToken = requireNotNull(
                observerRegistered.data.getBinder(TransportIpc.KEY_PARENT_TOKEN)
            )
            child.messenger.send(
                command(TransportIpc.ATTACH_PARENT, testObserver, generation, parentToken)
            )
            assertEquals(
                generation,
                await(events, TransportIpc.PARENT_ATTACHED).data
                    .getString(TransportIpc.KEY_GENERATION_ID)
            )

            parent.messenger.send(
                Message.obtain(null, TransportParentTokenTestIpc.KILL_SELF).apply {
                    replyTo = testObserver
                }
            )
            await(events, TransportParentTokenTestIpc.KILL_ACK)
            assertTrue("Parent lifetime-token process did not die",
                parent.death.await(5, TimeUnit.SECONDS))
            await(events, TransportIpc.PARENT_DIED)
            assertTrue(
                "Event callback must remain alive when only the lifetime-token process dies",
                testObserver.binder.isBinderAlive
            )
            assertTrue("Child did not self-terminate after parent lifetime-token death",
                child.death.await(10, TimeUnit.SECONDS))
        } finally {
            unbindAndAwaitReboundDeath(child)
            unbindAndAwaitReboundDeath(parent)
        }
    }
}
