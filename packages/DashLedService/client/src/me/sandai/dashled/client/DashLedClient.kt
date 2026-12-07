// Copyright (C) 2026 YorokobiMaster
// SPDX-License-Identifier: Apache-2.0

package me.sandai.dashled.client

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.RemoteException
import java.util.concurrent.Executor
import me.sandai.dashled.aidl.DashLedFrame
import me.sandai.dashled.aidl.DashLedInfo
import me.sandai.dashled.aidl.IDashLed
import me.sandai.dashled.aidl.IDashLedSession

/** One lifecycle owner's binding. Use a serial worker executor for state callbacks. */
class DashLedClient(
    context: Context,
    private val executor: Executor,
    private val listener: Listener
) : AutoCloseable {
    enum class State { CONNECTED, DISCONNECTED, UNAVAILABLE }

    fun interface Listener {
        fun onStateChanged(client: DashLedClient, state: State)
    }

    private val app = context.applicationContext
    private val token = Binder()
    private var connection: Connection? = null
    private var manager: IDashLed? = null
    private var session: IDashLedSession? = null
    private var closed = false
    private var generation = 0L

    @Synchronized
    fun bind() {
        check(!closed) { "Client closed" }
        if (connection == null) bindLocked(true)
    }

    private fun bindLocked(retryOnDeath: Boolean) {
        val next = Connection(retryOnDeath)
        connection = next
        val bound = try {
            app.bindService(Intent(BIND).setPackage(PACKAGE), Context.BIND_AUTO_CREATE, executor, next)
        } catch (_: SecurityException) {
            false
        }
        if (!bound) {
            detachLocked()
            notifyLocked(State.UNAVAILABLE)
        }
    }

    @Synchronized
    @Throws(RemoteException::class)
    fun getInfo(): DashLedInfo = checkNotNull(manager) { "Not connected" }.info

    /** Explicitly open an empty lease, replacing any earlier lease for this UID. */
    @Synchronized
    @Throws(RemoteException::class)
    fun openSession() {
        session = checkNotNull(manager) { "Not connected" }.openSession(token)
    }

    private fun active() = checkNotNull(session) { "Open a session first" }

    @Synchronized
    @Throws(RemoteException::class)
    fun setFrame(colors: IntArray, brightness: IntArray) {
        active().setFrame(DashLedFrame().also {
            it.colors = colors
            it.brightness = brightness
        })
    }

    @Throws(RemoteException::class)
    fun setFrame(colors: IntArray, brightness: Int) =
        setFrame(colors, IntArray(colors.size) { brightness })

    @Synchronized
    @Throws(RemoteException::class)
    fun playBreath(colors: IntArray, peakBrightness: Int, periodMs: Int, repeatCount: Int) {
        active().playBreath(colors, peakBrightness, periodMs, repeatCount)
    }

    @Synchronized
    @Throws(RemoteException::class)
    fun clear() = active().clear()

    @Synchronized
    @Throws(RemoteException::class)
    override fun close() {
        if (closed) return
        closed = true
        detachLocked()
    }

    private fun detachLocked() {
        val old = connection ?: return
        connection = null
        manager = null
        val lease = session
        session = null
        try {
            lease?.close()
        } finally {
            app.unbindService(old)
        }
    }

    private fun notifyLocked(state: State) {
        val event = ++generation
        executor.execute {
            synchronized(this) {
                if (!closed && generation == event) listener.onStateChanged(this, state)
            }
        }
    }

    private inner class Connection(var retryOnDeath: Boolean) : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            synchronized(this@DashLedClient) {
                if (connection !== this) return
                manager = IDashLed.Stub.asInterface(binder)
                retryOnDeath = true
                notifyLocked(State.CONNECTED)
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(this@DashLedClient) {
                if (connection !== this) return
                manager = null
                val lease = session
                session = null
                try {
                    lease?.close()
                } catch (_: RemoteException) {
                    // Most disconnects are process death.
                }
                notifyLocked(State.DISCONNECTED)
            }
        }

        override fun onBindingDied(name: ComponentName) = lostBinding(retryOnDeath)
        override fun onNullBinding(name: ComponentName) = lostBinding(false)

        private fun lostBinding(retry: Boolean) {
            synchronized(this@DashLedClient) {
                if (connection !== this) return
                try {
                    detachLocked()
                } catch (_: RemoteException) {
                    // The service process may already be gone; detach still unbound.
                }
                notifyLocked(if (retry) State.DISCONNECTED else State.UNAVAILABLE)
                if (retry && !closed && connection == null) bindLocked(false)
            }
        }
    }

    companion object {
        private const val PACKAGE = "me.sandai.dashled"
        private const val BIND = "me.sandai.dashled.BIND"

        @JvmStatic
        fun openSettings(context: Context) {
            val intent = Intent("me.sandai.dashled.action.SETTINGS").setPackage(PACKAGE)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
