/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import android.util.Log
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect_tp.BuildConfig
import rikka.shizuku.Shizuku
import java.io.IOException

/**
 * Shizuku's side of mirroring: one user service process (shell uid) shared by every mirroring window, each
 * window with a scrcpy server of its own inside it. The first window binds the service, the last one
 * to leave unbinds it, which also ends the process.
 */
internal object SodutoMirrorShizukuHost {
    private const val TAG = "SodutoMirrorShizuku"
    private const val SERVICE_VERSION = 3
    private const val UPLOAD_CHUNK = 256 * 1024

    private val lock = Any()
    private var service: ISodutoMirrorService? = null
    private var bound = false
    private var references = 0
    private var args: Shizuku.UserServiceArgs? = null
    private val waiting = ArrayList<(ISodutoMirrorService?) -> Unit>()
    private val lostListeners = HashSet<() -> Unit>()

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) return
            val connected = ISodutoMirrorService.Stub.asInterface(binder)
            val callbacks = synchronized(lock) {
                service = connected
                waiting.toList().also { waiting.clear() }
            }
            callbacks.forEach { it(connected) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            val listeners = synchronized(lock) {
                service = null
                lostListeners.toList()
            }
            listeners.forEach { it() }
        }
    }

    /** Takes a reference on the service (binding it if needed); [onReady] gets it, or null if it can't be bound. */
    fun acquire(context: Context, onLost: () -> Unit, onReady: (ISodutoMirrorService?) -> Unit) {
        val ready: ISodutoMirrorService?
        val needsBind: Boolean
        synchronized(lock) {
            references++
            lostListeners.add(onLost)
            ready = service
            needsBind = !bound
            if (ready == null) waiting.add(onReady)
            if (needsBind) bound = true
        }
        if (ready != null) {
            onReady(ready)
            return
        }
        if (!needsBind) return
        val newArgs = Shizuku.UserServiceArgs(ComponentName(context.packageName, SodutoMirrorService::class.java.name))
            .daemon(false)
            .processNameSuffix("mirror")
            .debuggable(BuildConfig.DEBUG)
            .version(SERVICE_VERSION)
        synchronized(lock) { args = newArgs }
        try {
            Shizuku.bindUserService(newArgs, connection)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not bind the Shizuku mirror service", e)
            val callbacks = synchronized(lock) {
                bound = false
                waiting.toList().also { waiting.clear() }
            }
            callbacks.forEach { it(null) }
        }
    }

    /** Lets go of one reference; the last one unbinds the service, which ends its process. */
    fun release(onLost: () -> Unit) {
        val toUnbind: Shizuku.UserServiceArgs?
        synchronized(lock) {
            lostListeners.remove(onLost)
            references = maxOf(0, references - 1)
            if (references > 0 || !bound) return
            bound = false
            service = null
            toUnbind = args
        }
        try {
            if (toUnbind != null) Shizuku.unbindUserService(toUnbind, connection, true)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not unbind the Shizuku mirror service", e)
        }
    }

    /** Puts the bundled server where the shell user can run it, unless it is there already (it may be running). */
    @Throws(IOException::class, RemoteException::class)
    fun ensureServer(context: Context, connected: ISodutoMirrorService): Boolean {
        synchronized(lock) {
            val jar = context.assets.open(SodutoMirrorBackend.SERVER_ASSET).use { it.readBytes() }
            if (connected.serverSize() == jar.size.toLong()) return true
            var offset = 0
            while (offset < jar.size) {
                val end = minOf(offset + UPLOAD_CHUNK, jar.size)
                if (!connected.writeServer(jar.copyOfRange(offset, end), offset == 0, end == jar.size)) return false
                offset = end
            }
            return jar.isNotEmpty()
        }
    }
}

/** One mirroring window's server, running in Shizuku's shell process. */
internal class SodutoMirrorSession(
    private val context: Context,
    private val listener: SodutoMirrorBackend.Listener,
) : SodutoMirrorBackend {

    private val lock = Any()
    private var service: ISodutoMirrorService? = null
    private var sessionId = 0
    private var stopped = false
    private var options: List<String> = emptyList()

    private val callback = object : IMirrorCallback.Stub() {
        override fun onVideo(data: ByteArray) = listener.onVideo(data)
        override fun onAudio(data: ByteArray) = listener.onAudio(data)
        override fun onNotice(code: String) = listener.onNotice(code)
        override fun onDeviceMessage(data: ByteArray) = listener.onDeviceMessage(data)
        override fun onEnded(exitCode: Int, log: String) = listener.onEnded(exitCode, log)
    }

    private val onLost: () -> Unit = {
        val running = synchronized(lock) { (sessionId != 0 && !stopped) }
        if (running) listener.onEnded(-1, "")
    }

    override fun start(options: List<String>) {
        this.options = options
        SodutoMirrorShizukuHost.acquire(context, onLost) { connected ->
            if (connected == null) {
                listener.onStarted("service_unavailable", null)
            } else {
                ThreadHelper.runOnNewThread { launch(connected) }
            }
        }
    }

    private fun launch(connected: ISodutoMirrorService) {
        try {
            if (!SodutoMirrorShizukuHost.ensureServer(context, connected)) {
                listener.onStarted("server_not_written", null)
                return
            }
            val id = connected.start(SodutoMirrorBackend.SERVER_VERSION, options.toTypedArray(), callback)
            if (id == 0) {
                listener.onStarted("server_not_started", null)
                return
            }
            synchronized(lock) {
                service = connected
                sessionId = id
            }
            listener.onStarted(null, null)
        } catch (e: RemoteException) {
            Log.w(TAG, "The Shizuku mirror service went away", e)
            listener.onStarted("service_unavailable", null)
        } catch (e: IOException) {
            Log.w(TAG, "Could not read the bundled scrcpy server", e)
            listener.onStarted("server_not_written", null)
        }
    }

    override fun sendControl(message: ByteArray) {
        val (connected, id) = synchronized(lock) { service to sessionId }
        if (connected == null || id == 0) return
        try {
            connected.sendControl(id, message)
        } catch (_: RemoteException) {
        }
    }

    override fun stop() {
        val (connected, id) = synchronized(lock) {
            if (stopped) return
            stopped = true
            (service to sessionId).also { service = null }
        }
        try {
            if (id != 0) connected?.stop(id)
        } catch (_: RemoteException) {
        }
        SodutoMirrorShizukuHost.release(onLost)
    }

    private companion object {
        const val TAG = "SodutoMirrorSession"
    }
}
