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
 * One scrcpy server running through Shizuku: binds [SodutoMirrorService], gives it the server jar
 * and the options, then passes on what it relays.
 */
internal class SodutoMirrorSession(
    private val context: Context,
    private val listener: Listener,
) {
    interface Listener {
        /** The server is running (or why it couldn't be started: [error] set). */
        fun onStarted(error: String?, log: String?)
        fun onVideo(data: ByteArray)
        fun onDeviceMessage(data: ByteArray)
        fun onEnded(exitCode: Int, log: String)
    }

    private val lock = Any()
    private var service: ISodutoMirrorService? = null
    private var bound = false
    private var pendingOptions: List<String>? = null

    private val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, SodutoMirrorService::class.java.name))
        .daemon(false)
        .processNameSuffix("mirror")
        .debuggable(BuildConfig.DEBUG)
        .version(SERVICE_VERSION)

    private val callback = object : IMirrorCallback.Stub() {
        override fun onVideo(data: ByteArray) = listener.onVideo(data)
        override fun onDeviceMessage(data: ByteArray) = listener.onDeviceMessage(data)
        override fun onEnded(exitCode: Int, log: String) = listener.onEnded(exitCode, log)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) return
            val connected = ISodutoMirrorService.Stub.asInterface(binder)
            val options = synchronized(lock) {
                service = connected
                pendingOptions.also { pendingOptions = null }
            } ?: return
            ThreadHelper.runOnNewThread { launch(connected, options) }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            val wasRunning = synchronized(lock) { (service != null).also { service = null } }
            if (wasRunning) listener.onEnded(-1, "")
        }
    }

    /** Starts the server with these `key=value` options. The result comes back through the listener. */
    fun start(options: List<String>) {
        synchronized(lock) {
            if (bound) return
            bound = true
            pendingOptions = options
        }
        try {
            Shizuku.bindUserService(args, connection)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not bind the Shizuku mirror service", e)
            synchronized(lock) { bound = false; pendingOptions = null }
            listener.onStarted("service_unavailable", null)
        }
    }

    private fun launch(connected: ISodutoMirrorService, options: List<String>) {
        try {
            if (!uploadServer(connected)) {
                listener.onStarted("server_not_written", null)
                return
            }
            if (!connected.start(SERVER_VERSION, options.toTypedArray(), callback)) {
                listener.onStarted("server_not_started", null)
                return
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

    private fun uploadServer(connected: ISodutoMirrorService): Boolean {
        val jar = context.assets.open(SERVER_ASSET).use { it.readBytes() }
        var offset = 0
        while (offset < jar.size) {
            val end = minOf(offset + UPLOAD_CHUNK, jar.size)
            if (!connected.writeServer(jar.copyOfRange(offset, end), offset == 0, end == jar.size)) return false
            offset = end
        }
        return jar.isNotEmpty()
    }

    fun sendControl(message: ByteArray) {
        val connected = synchronized(lock) { service } ?: return
        try {
            connected.sendControl(message)
        } catch (_: RemoteException) {
        }
    }

    fun stop() {
        val connected: ISodutoMirrorService?
        synchronized(lock) {
            if (!bound) return
            bound = false
            pendingOptions = null
            connected = service
            service = null
        }
        try {
            connected?.stop()
        } catch (_: RemoteException) {
        }
        try {
            Shizuku.unbindUserService(args, connection, true)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not unbind the Shizuku mirror service", e)
        }
    }

    companion object {
        private const val TAG = "SodutoMirrorSession"
        private const val SERVICE_VERSION = 1
        private const val UPLOAD_CHUNK = 256 * 1024

        /** The scrcpy server bundled in assets: the server refuses to run with a different version string. */
        const val SERVER_VERSION = "5.0.1"
        const val SERVER_ASSET = "scrcpy-server-v5.0.1.jar"
    }
}
