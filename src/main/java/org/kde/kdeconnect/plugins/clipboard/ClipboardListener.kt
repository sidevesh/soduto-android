/*
 * SPDX-FileCopyrightText: 2014 Albert Vaca Cintora <albertvaka@gmail.com>
 * SPDX-FileCopyrightText: 2021 Ilmaz Gumerov <ilmaz1309@gmail.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.clipboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.content.getSystemService
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect_tp.BuildConfig
import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ClipboardListener {
    enum class ClipboardContentType {
        Text,
        Password,
    }

    interface ClipboardObserver {
        fun clipboardChanged(content: String, contentType: ClipboardContentType)
    }

    private val observers: HashSet<ClipboardObserver> = HashSet()

    private val context: Context
    private lateinit var prefs: SharedPreferences

    var currentContent: String? = null
        private set
    var currentContentType: ClipboardContentType = ClipboardContentType.Text
        private set
    var updateTimestamp: Long = 0
        private set

    // cm is initialised synchronously so setText() can use it immediately.
    // Only the listener registration is deferred to the main thread (so callbacks
    // fire there), which avoids a timing race where packets arrive before cm is ready.
    private lateinit var cm: ClipboardManager
    @Volatile private var logcatMonitoringStarted = false

    private constructor(ctx: Context) {
        context = ctx.applicationContext
        prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Restore last known state from persistence instead of reading the system clipboard.
        // Reading cm.primaryClip from a background context triggers:
        //   ClipboardService: Denying clipboard access to <app>
        // in system logcat. Our own logcat monitor then picks that up and launches
        // ClipboardFloatingActivity, which shows the "Copied to Clipboard." system toast
        // even though nothing actually changed. SharedPreferences has no such restriction.
        currentContent = prefs.getString(KEY_CONTENT, null)
        updateTimestamp = prefs.getLong(KEY_TIMESTAMP, 0L)

        cm = context.getSystemService<ClipboardManager>()!!
        Handler(Looper.getMainLooper()).post {
            cm.addPrimaryClipChangedListener { this.onClipboardChanged() }
        }
        startLogcatMonitoringIfNeeded()
    }

    fun startLogcatMonitoringIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (logcatMonitoringStarted) return
        if (!ClipboardPlugin.canSyncAutomatically(context)) return
        logcatMonitoringStarted = true
        ThreadHelper.runOnNewThread {
            try {
                val timeStamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
                // Listen only ClipboardService errors after now
                val process = Runtime.getRuntime().exec(arrayOf<String>("logcat", "-T", timeStamp, "ClipboardService:E", "*:S"))
                val bufferedReader = BufferedReader(InputStreamReader(process.inputStream))
                bufferedReader.forEachLine { line ->
                    if (line.contains(BuildConfig.APPLICATION_ID)) {
                        context.startActivity(ClipboardFloatingActivity.getIntent(context, false))
                    }
                }
            } catch (_: Exception) {
                logcatMonitoringStarted = false
            }
        }
    }

    fun registerObserver(observer: ClipboardObserver) {
        observers.add(observer)
    }

    fun removeObserver(observer: ClipboardObserver) {
        observers.remove(observer)
    }

    fun onClipboardChanged() {
        try {
            val clip = cm.primaryClip!!
            val item = clip.getItemAt(0)
            val content = item.coerceToText(context).toString()
            val contentType = detectContentType(clip)

            if (content == currentContent && contentType == currentContentType) {
                return
            }
            updateTimestamp = System.currentTimeMillis()
            currentContent = content
            currentContentType = contentType
            persistState()

            for (observer in observers) {
                observer.clipboardChanged(content, contentType)
            }
        } catch (_: Exception) {
            //Probably clipboard was not text
        }
    }

    fun setText(text: String?, senderTimestamp: Long = 0) {
        if (!this::cm.isInitialized) return
        if (text == currentContent) return
        updateTimestamp = if (senderTimestamp > 0) senderTimestamp else System.currentTimeMillis()
        currentContent = text
        currentContentType = ClipboardContentType.Text
        // Persist before the clipboard write. Even if the write is blocked by the OS
        // (Android 12+ background restriction), future sessions will load the correct
        // state and skip re-writing identical content, avoiding the denial log and toast.
        persistState()
        cm.setPrimaryClip(ClipData.newPlainText(null, text))
    }

    private fun persistState() {
        prefs.edit()
            .putString(KEY_CONTENT, currentContent)
            .putLong(KEY_TIMESTAMP, updateTimestamp)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "clipboard_sync_state"
        private const val KEY_CONTENT = "content"
        private const val KEY_TIMESTAMP = "timestamp"
        private var _instance: ClipboardListener? = null

        fun instance(context: Context): ClipboardListener {
            return _instance ?: ClipboardListener(context).also { _instance = it }
        }

        fun detectContentType(clip: ClipData?): ClipboardContentType {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                return ClipboardContentType.Text
            }
            if (clip?.description?.extras
                    ?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
            ) {
                return ClipboardContentType.Password
            }
            return ClipboardContentType.Text
        }
    }
}
