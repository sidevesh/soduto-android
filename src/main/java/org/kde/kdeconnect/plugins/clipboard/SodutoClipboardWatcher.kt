/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.clipboard

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Whether a system log line says Android refused [packageName] a background clipboard read, which
 * is our cue that the clipboard changed and the invisible activity should read it while focused.
 *
 * Matches on the service tag and our package name only, not on the exact wording, so it keeps
 * working when a new Android version rewords the message.
 */
internal fun isClipboardDenial(line: String, packageName: String): Boolean {
    if (!line.contains("ClipboardService")) return false
    return Regex("(?<![\\w.])${Regex.escape(packageName)}(?![\\w.])").containsMatchIn(line)
}

/**
 * Notices clipboard changes made while Soduto is in the background (Android 10+ only lets the
 * focused app read the clipboard) by watching the system log for our own denied clipboard read.
 *
 * Two sources, in order of preference:
 * 1. Shizuku ([SodutoShizukuLogService]): no ADB setup, no log-access prompt, no foreground rule.
 *    By default it reads the clipboard directly; it can also watch the log instead (user setting,
 *    and the automatic fallback where direct reading isn't available).
 * 2. Our own `logcat`, which needs READ_LOGS granted over ADB. Android 13+ additionally asks the
 *    user to approve log access, and only while the app is on screen. When access is denied or
 *    ends, `logcat` simply exits, so the reader restarts with a back-off, and again right away
 *    when the app comes to the foreground (the only time the approval prompt can show).
 */
internal object SodutoClipboardWatcher {
    private const val TAG = "SodutoClipboardWatcher"
    const val LOGCAT_TIME_FORMAT = "yyyy-MM-dd HH:mm:ss.SSS"

    private const val MIN_BACKOFF_MS = 2_000L
    private const val MAX_BACKOFF_MS = 60_000L
    private const val HEALTHY_RUN_MS = 30_000L

    private val lock = Any()
    private var appContext: Context? = null
    private var onDenied: (() -> Unit)? = null
    private var onClip: ((ClipData) -> Unit)? = null

    private var shizukuSource: SodutoShizukuSource? = null
    private var shizukuListenersAdded = false

    private var directThread: Thread? = null
    private var directProcess: Process? = null
    private var directSleeping = false

    /** Called once by [ClipboardListener] with what to do when a denial is seen. */
    fun attach(context: Context, onDenied: () -> Unit, onClip: (ClipData) -> Unit) {
        synchronized(lock) {
            appContext = context.applicationContext
            this.onDenied = onDenied
            this.onClip = onClip
        }
        addShizukuListeners()
    }

    /** Starts whichever source is usable now; safe to call as often as you like. */
    fun start() {
        val context = synchronized(lock) { appContext } ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (SodutoShizuku.isReady(context)) {
            stopDirect()
            shizukuSource().start()
        } else {
            stopShizuku()
            if (hasReadLogs(context)) startDirect(context)
        }
    }

    /** The user's Shizuku setting or its permission changed: pick the best source again. */
    fun refresh() {
        start()
        synchronized(lock) { shizukuSource }?.reconfigure()
    }

    /** How Shizuku is currently noticing clipboard changes, or null when it isn't running. */
    val shizukuMode: SodutoShizukuSource.Mode?
        get() = synchronized(lock) { shizukuSource }?.mode

    /** The app came to the foreground: retry now, so Android can show its log-access prompt. */
    fun onAppForegrounded() {
        synchronized(lock) {
            if (appContext == null) return
            if (directSleeping) directThread?.interrupt()
        }
        start()
    }

    private fun hasReadLogs(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED

    private fun fireDenied() {
        val callback = synchronized(lock) { onDenied }
        try {
            callback?.invoke()
        } catch (e: Exception) {
            Log.w(TAG, "Could not open the clipboard activity", e)
        }
    }

    private fun fireClip(clip: ClipData) {
        val callback = synchronized(lock) { onClip }
        try {
            callback?.invoke(clip)
        } catch (e: Exception) {
            Log.w(TAG, "Could not handle the clip", e)
        }
    }

    // ---- Shizuku ----------------------------------------------------------------------------

    private fun shizukuSource(): SodutoShizukuSource = synchronized(lock) {
        shizukuSource ?: SodutoShizukuSource(appContext!!, ::fireDenied, ::fireClip).also { shizukuSource = it }
    }

    private fun stopShizuku() {
        val source = synchronized(lock) { shizukuSource } ?: return
        source.stop()
    }

    private fun addShizukuListeners() {
        synchronized(lock) {
            if (shizukuListenersAdded) return
            shizukuListenersAdded = true
        }
        try {
            Shizuku.addBinderReceivedListenerSticky { start() }
            Shizuku.addBinderDeadListener { stopShizuku() }
            Shizuku.addRequestPermissionResultListener { _, _ -> start() }
        } catch (e: Throwable) {
            Log.w(TAG, "Could not listen for Shizuku", e)
        }
    }

    // ---- Plain logcat -----------------------------------------------------------------------

    private fun startDirect(context: Context) {
        synchronized(lock) {
            if (directThread?.isAlive == true) return
            directThread = Thread({ directLoop(context) }, "soduto-clipboard-logcat").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun stopDirect() {
        synchronized(lock) {
            directProcess?.destroy()
            directProcess = null
            directThread?.interrupt()
            directThread = null
        }
    }

    private fun directLoop(context: Context) {
        var backoff = MIN_BACKOFF_MS
        while (!Thread.currentThread().isInterrupted && !SodutoShizuku.isReady(context) && hasReadLogs(context)) {
            val startedAt = System.currentTimeMillis()
            runLogcatOnce(context)
            // logcat exits when Android denies access or the one-time approval ends. A run that
            // lasted a while was healthy, so retry soon; quick failures back off.
            backoff = if (System.currentTimeMillis() - startedAt > HEALTHY_RUN_MS) MIN_BACKOFF_MS
            else (backoff * 2).coerceAtMost(MAX_BACKOFF_MS)
            try {
                synchronized(lock) { directSleeping = true }
                Thread.sleep(backoff)
            } catch (_: InterruptedException) {
                // Woken by the app coming to the foreground (or by stopDirect)
                backoff = MIN_BACKOFF_MS
                if (synchronized(lock) { directThread } !== Thread.currentThread()) return
            } finally {
                synchronized(lock) { directSleeping = false }
            }
        }
        synchronized(lock) {
            if (directThread === Thread.currentThread()) directThread = null
        }
    }

    private fun runLogcatOnce(context: Context) {
        try {
            val since = SimpleDateFormat(LOGCAT_TIME_FORMAT, Locale.US).format(Date())
            // Plain priority filter ("*:E") rather than "ClipboardService:E *:S": every Android
            // version understands it, and the tag is matched in isClipboardDenial instead.
            val process = ProcessBuilder("logcat", "-T", since, "*:E").redirectErrorStream(true).start()
            synchronized(lock) { directProcess = process }
            try {
                BufferedReader(InputStreamReader(process.inputStream)).forEachLine { line ->
                    if (isClipboardDenial(line, context.packageName)) fireDenied()
                }
            } finally {
                process.destroy()
                synchronized(lock) { if (directProcess === process) directProcess = null }
            }
        } catch (e: Exception) {
            Log.d(TAG, "logcat ended: ${e.message}")
        }
    }
}
