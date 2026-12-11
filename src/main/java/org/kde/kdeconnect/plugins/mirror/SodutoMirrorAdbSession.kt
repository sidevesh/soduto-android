/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import android.content.Context
import android.util.Log
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import org.kde.kdeconnect.helpers.ThreadHelper
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom

/**
 * Runs scrcpy's server through the phone's wireless debugging: Soduto connects to the phone's adb daemon
 * itself (see [SodutoMirrorAdb]), puts the server in /data/local/tmp, runs it as the shell user and talks
 * to its sockets through adb streams (scrcpy's "forward tunnel").
 */
internal class SodutoMirrorAdbSession(
    context: Context,
    private val listener: SodutoMirrorBackend.Listener,
) : SodutoMirrorBackend {

    private val context = context.applicationContext
    private val log = SodutoMirrorRelay.RecentLog(TAG) { listener.onNotice(it) }

    @Volatile private var closed = false
    private var acquired = false
    @Volatile private var started = false
    private var shell: AdbStream? = null
    private var video: AdbStream? = null
    private var audio: AdbStream? = null
    private var control: AdbStream? = null
    @Volatile private var controlOut: OutputStream? = null

    override fun start(options: List<String>) {
        ThreadHelper.runOnNewThread { run(options) }
    }

    private fun run(options: List<String>) {
        val manager = SodutoMirrorAdb.manager(context)
        SodutoMirrorAdb.acquire()
        acquired = true
        try {
            if (!manager.isConnected && !manager.autoConnect(context, CONNECT_TIMEOUT_MS) && !manager.isConnected) {
                fail("adb_unreachable")
                return
            }
        } catch (_: AdbPairingRequiredException) {
            SodutoMirrorAdb.setPaired(context, false)
            fail("adb_needs_pairing")
            return
        } catch (e: Exception) {
            Log.w(TAG, "Could not reach wireless debugging", e)
            fail("adb_unreachable")
            return
        }

        try {
            // Put the server where the shell user can run it, unless it is there already: other windows may be
            // running it, and a file that is running mustn't be written over
            val jar = context.assets.open(SodutoMirrorBackend.SERVER_ASSET).use { it.readBytes() }
            synchronized(SodutoMirrorAdb) {
                val sizeStream = manager.openStream("exec:wc -c < ${SodutoMirrorBackend.SERVER_PATH} 2>/dev/null")
                val existing = sizeStream.use { String(it.openInputStream().readBytes()).trim().toLongOrNull() }
                if (existing != jar.size.toLong()) {
                    // head reads exactly its size, then says so
                    val upload = manager.openStream("exec:head -c ${jar.size} > ${SodutoMirrorBackend.SERVER_PATH} && echo ok")
                    val answer = upload.use { stream ->
                        stream.openOutputStream().apply {
                            write(jar)
                            flush()
                        }
                        String(stream.openInputStream().readBytes())
                    }
                    if (!answer.contains("ok")) {
                        fail("server_not_written", answer)
                        return
                    }
                }
            }

            val scid = SecureRandom().nextInt() and 0x7fffffff
            val socketName = "scrcpy_%08x".format(scid)
            val arguments = listOf("scid=%08x".format(scid), "tunnel_forward=true", "send_dummy_byte=false", "cleanup=false") + options
            val command = "CLASSPATH=${SodutoMirrorBackend.SERVER_PATH} app_process / com.genymobile.scrcpy.Server " +
                "${SodutoMirrorBackend.SERVER_VERSION} ${arguments.joinToString(" ")}"
            val shellStream = manager.openStream("shell:$command")
            shell = shellStream
            SodutoMirrorRelay.daemon("soduto-mirror-adb-log") { readLog(shellStream.openInputStream()) }

            // The server listens once it is up: video socket first, then audio, then control, each if it is on
            val withVideo = !options.contains("video=false")
            val withControl = !options.contains("control=false")
            val videoStream = if (withVideo) (connectSocket(socketName) ?: return) else null
            video = videoStream
            val audioStream = if (options.contains("audio=true")) (connectSocket(socketName) ?: return) else null
            audio = audioStream
            val controlStream = if (withControl) (connectSocket(socketName) ?: return) else null
            control = controlStream
            controlOut = controlStream?.openOutputStream()

            started = true
            listener.onStarted(null, null)
            if (controlStream != null) SodutoMirrorRelay.daemon("soduto-mirror-adb-device") { relay(controlStream) { listener.onDeviceMessage(it) } }
            if (audioStream != null) {
                SodutoMirrorRelay.daemon("soduto-mirror-adb-audio") {
                    relay(audioStream) { listener.onAudio(it) }
                    // An audio-only session ends with its audio
                    if (videoStream == null) end(0)
                }
            }
            if (videoStream != null) {
                relay(videoStream) { listener.onVideo(it) }
                end(0)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not run the scrcpy server through wireless debugging", e)
            if (!started) fail("server_not_started", e.message) else end(-1)
        }
    }

    private fun connectSocket(name: String): AdbStream? {
        val manager = SodutoMirrorAdb.manager(context)
        repeat(CONNECT_ATTEMPTS) {
            if (closed) return null
            try {
                return manager.openStream("localabstract:$name")
            } catch (_: IOException) {
                // Not listening yet
            }
            Thread.sleep(CONNECT_RETRY_MS)
        }
        fail("server_failed")
        return null
    }

    private fun readLog(input: InputStream) {
        log.collect(input)
        // The server's shell ended: it either never got going or the session is over
        if (!started) fail("server_failed") else end(0)
    }

    private inline fun relay(stream: AdbStream, crossinline deliver: (ByteArray) -> Unit) {
        SodutoMirrorRelay.pump(stream.openInputStream(), { closed }) { deliver(it) }
    }

    override fun sendControl(message: ByteArray) {
        val out = controlOut ?: return
        try {
            synchronized(out) {
                out.write(message)
                out.flush()
            }
        } catch (_: IOException) {
        }
    }

    override fun stop() {
        if (closed) return
        closed = true
        listOf(video, audio, control, shell).forEach { stream ->
            try { stream?.close() } catch (_: Exception) {}
        }
        if (acquired) {
            acquired = false
            SodutoMirrorAdb.release(context)
        }
    }

    private fun fail(error: String, detail: String? = null) {
        if (closed) return
        val text = detail ?: log.text()
        stop()
        listener.onStarted(error, text)
    }

    private fun end(exitCode: Int) {
        if (closed) return
        val text = log.text()
        stop()
        listener.onEnded(exitCode, text)
    }

    private companion object {
        const val TAG = "SodutoMirrorAdbSession"
        const val CONNECT_TIMEOUT_MS = 8_000L
        const val CONNECT_ATTEMPTS = 60
        const val CONNECT_RETRY_MS = 100L
    }
}
