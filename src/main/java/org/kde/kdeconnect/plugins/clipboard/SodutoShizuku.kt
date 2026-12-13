/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.clipboard

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import android.provider.Settings
import android.util.Log
import org.kde.kdeconnect_tp.BuildConfig
import rikka.shizuku.Shizuku

/**
 * Optional Shizuku integration for automatic clipboard sync: instead of reading the system log
 * ourselves (which needs the READ_LOGS permission set up with ADB and, on recent Android, a
 * log-access prompt that only appears while the app is on screen), Shizuku's shell process does it.
 */
internal object SodutoShizuku {
    const val PACKAGE_NAME = "moe.shizuku.privileged.api"
    const val DOWNLOAD_URL = "https://shizuku.rikka.app/download/"
    const val PERMISSION_REQUEST_CODE = 4242

    private const val PREFS_NAME = "soduto_clipboard_shizuku"
    private const val KEY_ENABLED = "use_shizuku"
    private const val KEY_PREFER_LOGS = "prefer_logs"

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    /**
     * Whether to watch the system log (through Shizuku) rather than read the clipboard directly.
     * Direct reading is the default, and also falls back to the log by itself where it fails.
     */
    fun prefersLogs(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_PREFER_LOGS, false)

    fun setPrefersLogs(context: Context, logs: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_PREFER_LOGS, logs).apply()
    }

    /** The permission every Shizuku (and fork) defines, which apps ask for in order to use it */
    private const val API_PERMISSION = "moe.shizuku.manager.permission.API_V23"

    /** Shizuku, or a fork of it such as Shizuku Next, is installed */
    fun isInstalled(context: Context): Boolean = managerPackage(context) != null

    /** The installed Shizuku's package: the usual one, or whichever app defines Shizuku's permission */
    private fun managerPackage(context: Context): String? {
        val packageManager = context.packageManager
        try {
            packageManager.getPackageInfo(PACKAGE_NAME, 0)
            return PACKAGE_NAME
        } catch (_: PackageManager.NameNotFoundException) {
        }
        return try {
            packageManager.getPermissionInfo(API_PERMISSION, 0).packageName
        } catch (_: Exception) {
            null
        }
    }

    /** What opens the Shizuku app, so it can be started or the permission set */
    fun managerLaunchIntent(context: Context): Intent? =
        managerPackage(context)?.let { context.packageManager.getLaunchIntentForPackage(it) }

    /**
     * Shizuku sends its connection to an app shortly after the app's process starts, so right after Soduto
     * wakes it can still be on its way: wait a moment for it
     */
    fun awaitBinder(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!isBinderAlive() && System.currentTimeMillis() < deadline) {
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                break
            }
        }
        return isBinderAlive()
    }

    /** Shizuku is running and reachable. */
    fun isBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (_: Throwable) {
        false
    }

    /** The installed Shizuku is too old for the permission API we use. */
    fun isUnsupported(): Boolean = try {
        isBinderAlive() && Shizuku.isPreV11()
    } catch (_: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        isBinderAlive() && !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    /** Whether the user wants Shizuku used and it is able to do the job right now. */
    fun isReady(context: Context): Boolean = isEnabled(context) && hasPermission()

    /** True when the user permanently denied Soduto in Shizuku, so the prompt won't show again. */
    fun isPermissionPermanentlyDenied(): Boolean = try {
        isBinderAlive() && Shizuku.shouldShowRequestPermissionRationale()
    } catch (_: Throwable) {
        false
    }

    fun requestPermission() {
        try {
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not ask Shizuku for permission", e)
        }
    }

    private const val TAG = "SodutoShizuku"
}

/**
 * Binds the Shizuku user service ([SodutoShizukuLogService]) and forwards what it reports:
 * new clips in [Mode.Direct], or "clipboard denied" log lines in [Mode.Logs].
 */
internal class SodutoShizukuSource(
    private val context: Context,
    private val onDenied: () -> Unit,
    private val onClip: (ClipData) -> Unit,
) {
    enum class Mode { Direct, Logs }

    @Volatile
    var mode: Mode? = null
        private set

    private val lock = Any()
    private var service: IShizukuLogService? = null
    private var bound = false

    private val args = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, SodutoShizukuLogService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("clipboard")
        .debuggable(BuildConfig.DEBUG)
        .version(SERVICE_VERSION)

    private val callback = object : IClipboardCallback.Stub() {
        override fun onDenied() {
            this@SodutoShizukuSource.onDenied()
        }

        override fun onClip(clip: ClipData) {
            this@SodutoShizukuSource.onClip(clip)
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder?) {
            if (binder == null || !binder.pingBinder()) return
            val connected = IShizukuLogService.Stub.asInterface(binder)
            synchronized(lock) { service = connected }
            apply(connected)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            synchronized(lock) { service = null }
        }
    }

    /**
     * Picks how the helper notices clipboard changes: reading the clipboard directly, unless the
     * user prefers the log or this Android version doesn't allow it (then the log, as a fallback).
     */
    private fun apply(connected: IShizukuLogService) {
        try {
            connected.stopClipboardListener()
            connected.stopWatching()
            val direct = !SodutoShizuku.prefersLogs(context) && connected.startClipboardListener(callback)
            if (direct) {
                mode = Mode.Direct
                return
            }
            connected.startWatching(context.packageName, callback)
            mode = Mode.Logs
            if (!Settings.canDrawOverlays(context)) {
                // Lets the invisible clipboard activity start while the app is in the background
                connected.grantOverlay(context.packageName)
            }
        } catch (e: RemoteException) {
            Log.w(TAG, "Shizuku clipboard service went away", e)
            mode = null
        }
    }

    /** The user changed which way to read the clipboard: apply it to the running helper. */
    fun reconfigure() {
        val connected = synchronized(lock) { service } ?: return
        apply(connected)
    }

    val isRunning: Boolean
        get() = synchronized(lock) { bound }

    fun start() {
        synchronized(lock) {
            if (bound) return
            bound = true
        }
        try {
            Shizuku.bindUserService(args, connection)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not bind the Shizuku clipboard service", e)
            synchronized(lock) { bound = false }
        }
    }

    fun stop() {
        val current: IShizukuLogService?
        synchronized(lock) {
            if (!bound) return
            bound = false
            current = service
            service = null
        }
        mode = null
        try {
            current?.stopClipboardListener()
            current?.stopWatching()
        } catch (_: RemoteException) {
        }
        try {
            Shizuku.unbindUserService(args, connection, true)
        } catch (e: Throwable) {
            Log.w(TAG, "Could not unbind the Shizuku clipboard service", e)
        }
    }

    private companion object {
        const val TAG = "SodutoShizukuSource"
        const val SERVICE_VERSION = 1
    }
}
