/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.clipboard

import java.io.BufferedReader
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess

/**
 * Shizuku user service: runs in Shizuku's shell process (uid 2000), which can read the system log
 * with no log-access prompt, no foreground requirement and no time limit.
 *
 * It does exactly what [SodutoClipboardWatcher] does for the app itself: stream error-level log
 * lines and report the ones saying Android denied this app a background clipboard read.
 * It must not touch any Android Context (there is none in this process).
 */
class SodutoShizukuLogService : IShizukuLogService.Stub() {

    private val lock = Any()
    private var generation = 0
    private var process: Process? = null

    override fun destroy() {
        stopWatching()
        exitProcess(0)
    }

    override fun startWatching(packageName: String, callback: IClipboardDeniedCallback) {
        val myGeneration = synchronized(lock) {
            stopLocked()
            ++generation
        }
        Thread({ watch(myGeneration, packageName, callback) }, "soduto-clipboard-log").apply {
            isDaemon = true
            start()
        }
    }

    override fun stopWatching() {
        synchronized(lock) { stopLocked() }
    }

    override fun grantOverlay(packageName: String): Boolean {
        if (!PACKAGE_NAME_REGEX.matches(packageName)) return false
        return try {
            val p = ProcessBuilder("appops", "set", packageName, "SYSTEM_ALERT_WINDOW", "allow")
                .redirectErrorStream(true)
                .start()
            p.inputStream.readBytes()
            p.waitFor() == 0
        } catch (_: Exception) {
            false
        }
    }

    private fun stopLocked() {
        generation++
        process?.destroy()
        process = null
    }

    private fun isCurrent(myGeneration: Int) = synchronized(lock) { generation == myGeneration }

    private fun watch(myGeneration: Int, packageName: String, callback: IClipboardDeniedCallback) {
        while (isCurrent(myGeneration)) {
            try {
                val since = SimpleDateFormat(SodutoClipboardWatcher.LOGCAT_TIME_FORMAT, Locale.US).format(Date())
                val p = ProcessBuilder("logcat", "-T", since, "*:E").redirectErrorStream(true).start()
                synchronized(lock) {
                    if (generation != myGeneration) {
                        p.destroy()
                        return
                    }
                    process = p
                }
                BufferedReader(InputStreamReader(p.inputStream)).forEachLine { line ->
                    if (isClipboardDenial(line, packageName)) {
                        callback.onDenied()
                    }
                }
                p.destroy()
            } catch (_: android.os.RemoteException) {
                // The app is gone
                return
            } catch (_: Exception) {
                // Try again below
            }
            try {
                Thread.sleep(RETRY_DELAY_MS)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private companion object {
        const val RETRY_DELAY_MS = 2000L
        val PACKAGE_NAME_REGEX = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
