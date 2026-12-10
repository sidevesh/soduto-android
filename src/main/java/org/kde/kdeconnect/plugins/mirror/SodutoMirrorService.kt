/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.os.RemoteException
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.SecureRandom
import kotlin.system.exitProcess

/**
 * Shizuku user service: runs in Shizuku's shell process (uid 2000), which is what scrcpy's server
 * needs to create a virtual display and inject input into it.
 *
 * It listens on the abstract socket the server connects to (scrcpy's "reverse tunnel", no adb
 * involved), then relays the server's video and control sockets to the app through [IMirrorCallback].
 * Everything is relayed byte for byte, the app and the computer speak scrcpy's protocol.
 *
 * It must not touch any Android Context (there is none in this process).
 */
class SodutoMirrorService : ISodutoMirrorService.Stub() {

    private val lock = Any()
    private var jarOut: FileOutputStream? = null
    private val sessions = HashMap<Int, Session>()
    private var nextId = 1

    override fun destroy() {
        stopAll()
        File(SodutoMirrorBackend.SERVER_PATH).delete()
        exitProcess(0)
    }

    override fun writeServer(chunk: ByteArray, first: Boolean, last: Boolean): Boolean = synchronized(lock) {
        try {
            if (first) {
                jarOut?.close()
                jarOut = FileOutputStream(SodutoMirrorBackend.SERVER_PATH)
            }
            val out = jarOut ?: return false
            out.write(chunk)
            if (last) {
                out.close()
                jarOut = null
                File(SodutoMirrorBackend.SERVER_PATH).setReadable(true, false)
            }
            true
        } catch (e: IOException) {
            Log.w(TAG, "Could not write the scrcpy server", e)
            jarOut = null
            false
        }
    }

    override fun start(version: String, options: Array<String>, callback: IMirrorCallback): Int {
        val started = try {
            Session(version, options.toList(), callback)
        } catch (e: Exception) {
            Log.w(TAG, "Could not start the scrcpy server", e)
            return 0
        }
        val id = synchronized(lock) {
            val id = nextId++
            sessions[id] = started
            id
        }
        started.begin()
        return id
    }

    override fun sendControl(id: Int, message: ByteArray) {
        val current = synchronized(lock) { sessions[id] } ?: return
        current.sendControl(message)
    }

    override fun stop(id: Int) {
        val current = synchronized(lock) { sessions.remove(id) }
        current?.close()
    }

    override fun serverSize(): Long = File(SodutoMirrorBackend.SERVER_PATH).let { if (it.isFile) it.length() else 0L }

    private fun stopAll() {
        val all = synchronized(lock) { sessions.values.toList().also { sessions.clear() } }
        all.forEach { it.close() }
    }

    private class Session(version: String, options: List<String>, private val callback: IMirrorCallback) {
        private val scid = SecureRandom().nextInt() and 0x7fffffff
        private val socketName = "scrcpy_%08x".format(scid)
        private val listener = LocalServerSocket(socketName)
        private val process: Process
        private val recentLog = ArrayDeque<String>()

        @Volatile private var closed = false
        @Volatile private var controlOut: OutputStream? = null
        private val withVideo = !options.contains("video=false")
        private val withAudio = options.contains("audio=true")
        private val withControl = !options.contains("control=false")
        private var video: LocalSocket? = null
        private var audio: LocalSocket? = null
        private var control: LocalSocket? = null

        init {
            val command = mutableListOf("/system/bin/app_process", "/", "com.genymobile.scrcpy.Server", version)
            command += "scid=%08x".format(scid)
            command += "tunnel_forward=false"
            command += "cleanup=false"
            command += options
            process = try {
                ProcessBuilder(command)
                    .apply { environment()["CLASSPATH"] = SodutoMirrorBackend.SERVER_PATH }
                    .redirectErrorStream(true)
                    .start()
            } catch (e: IOException) {
                listener.close()
                throw e
            }
        }

        fun begin() {
            thread("soduto-mirror-log") { readLog() }
            thread("soduto-mirror-accept") { acceptAndRelay() }
        }

        private fun readLog() {
            try {
                process.inputStream.bufferedReader().forEachLine { line ->
                    Log.i(TAG, "scrcpy: $line")
                    synchronized(recentLog) {
                        recentLog.addLast(line)
                        while (recentLog.size > LOG_LINES) recentLog.removeFirst()
                    }
                }
            } catch (_: IOException) {
            }
            val code = try {
                process.waitFor()
            } catch (_: InterruptedException) {
                -1
            }
            end(code)
        }

        /**
         * The next connection from the server we started. Abstract sockets have no file permissions, so anything
         * that connects before the server does (another app, guessing the name) is turned away: the phone's
         * screen and input must only ever go to and from scrcpy's server.
         */
        private fun acceptTrusted(): LocalSocket {
            while (true) {
                val socket = listener.accept()
                val uid = try {
                    socket.peerCredentials.uid
                } catch (_: IOException) {
                    -1
                }
                // The server runs as the shell user (2000), which it drops to itself when started as root
                if (uid == Process.myUid() || uid == 2000 || uid == 0) return socket
                Log.w(TAG, "Turned away a connection from uid $uid")
                try { socket.close() } catch (_: IOException) {}
            }
        }

        // The server connects its video socket first, then its audio socket, then its control socket, each one only
        // if that part is on (an audio-only session has just the audio socket)
        private fun acceptAndRelay() {
            try {
                val v = if (withVideo) acceptTrusted().also { video = it } else null
                val a = if (withAudio) acceptTrusted().also { audio = it } else null
                val c = if (withControl) acceptTrusted().also { control = it } else null
                listener.close()
                controlOut = c?.outputStream
                if (c != null) thread("soduto-mirror-device") { pump(c) { callback.onDeviceMessage(it) } }
                if (a != null) thread("soduto-mirror-audio") { pump(a) { callback.onAudio(it) } }
                if (v != null) thread("soduto-mirror-video") { pump(v) { callback.onVideo(it) } }
            } catch (_: IOException) {
                // Closed, or the server died before it connected: the log reader reports the exit
            }
        }

        private inline fun pump(socket: LocalSocket, deliver: (ByteArray) -> Unit) {
            val input = socket.inputStream
            val buffer = ByteArray(CHUNK_SIZE)
            try {
                while (!closed) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n > 0) deliver(buffer.copyOf(n))
                }
            } catch (_: IOException) {
            } catch (_: RemoteException) {
                // The app is gone
                close()
            }
        }

        fun sendControl(message: ByteArray) {
            val out = controlOut ?: return
            try {
                synchronized(out) {
                    out.write(message)
                    out.flush()
                }
            } catch (_: IOException) {
            }
        }

        private fun end(exitCode: Int) {
            if (closed) return
            val log = synchronized(recentLog) { recentLog.joinToString("\n") }
            close()
            try {
                callback.onEnded(exitCode, log)
            } catch (_: RemoteException) {
            }
        }

        fun close() {
            if (closed) return
            closed = true
            try { listener.close() } catch (_: IOException) {}
            try { video?.close() } catch (_: IOException) {}
            try { audio?.close() } catch (_: IOException) {}
            try { control?.close() } catch (_: IOException) {}
            process.destroy()
        }

        private fun thread(name: String, block: () -> Unit) {
            Thread(block, name).apply {
                isDaemon = true
                start()
            }
        }
    }

    private companion object {
        const val TAG = "SodutoMirrorService"
        const val CHUNK_SIZE = 32 * 1024
        const val LOG_LINES = 12
    }
}
