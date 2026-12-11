/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import android.util.Log
import java.io.IOException
import java.io.InputStream

/**
 * What both ways of running scrcpy's server (Shizuku's process and wireless debugging) do the same: keep the
 * last lines the server printed for error reports, and relay a socket's bytes, chunk by chunk, to the app.
 */
internal object SodutoMirrorRelay {
    const val CHUNK_SIZE = 32 * 1024
    const val NOTICE_INPUT_BLOCKED = "input_blocked"
    const val NOTICE_ENCODER_FAILED = "encoder_failed"
    private const val LOG_LINES = 12

    /** The last lines of the server's output, kept to say why it failed */
    class RecentLog(private val tag: String, private val onNotice: (String) -> Unit = {}) {
        private val lines = ArrayDeque<String>()
        private val noticed = HashSet<String>()

        /** Reads the output to its end, logging and remembering it */
        fun collect(input: InputStream) {
            try {
                input.bufferedReader().forEachLine { line ->
                    Log.i(tag, "scrcpy: $line")
                    noticeFor(line)?.let { code -> if (noticed.add(code)) onNotice(code) }
                    synchronized(lines) {
                        lines.addLast(line)
                        while (lines.size > LOG_LINES) lines.removeFirst()
                    }
                }
            } catch (_: IOException) {
            }
        }

        /**
         * Known trouble the server reports while it keeps running: phone makers that block injected input (Xiaomi and
         * others need "USB debugging (Security settings)"), and video encoders that fail
         */
        private fun noticeFor(line: String): String? = when {
            line.contains("INJECT_EVENTS") -> NOTICE_INPUT_BLOCKED
            line.contains("MediaCodec") && (line.contains("Exception") || line.contains("rror")) -> NOTICE_ENCODER_FAILED
            else -> null
        }

        fun text(): String = synchronized(lines) { lines.joinToString("\n") }
    }

    /** Hands everything that arrives on [input] to [deliver], until it ends, fails or [isClosed] says stop */
    inline fun pump(input: InputStream, isClosed: () -> Boolean, deliver: (ByteArray) -> Unit) {
        val buffer = ByteArray(CHUNK_SIZE)
        try {
            while (!isClosed()) {
                val n = input.read(buffer)
                if (n < 0) break
                if (n > 0) deliver(buffer.copyOf(n))
            }
        } catch (_: IOException) {
        }
    }

    fun daemon(name: String, block: () -> Unit) {
        Thread(block, name).apply {
            isDaemon = true
            start()
        }
    }
}
