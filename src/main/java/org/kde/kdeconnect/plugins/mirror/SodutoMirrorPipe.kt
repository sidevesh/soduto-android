/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A byte pipe from the thread relaying scrcpy's video to the thread that sends it as a packet
 * payload. A slow reader makes [write] wait, which backs scrcpy's server up on its socket instead of
 * growing memory.
 */
internal class SodutoMirrorPipe : InputStream() {
    private val queue = ArrayBlockingQueue<ByteArray>(CAPACITY)

    @Volatile private var closed = false
    private var current: ByteArray? = null
    private var position = 0

    /** Called by the producer. Returns false once the pipe is closed. */
    fun write(chunk: ByteArray): Boolean {
        while (!closed) {
            if (queue.offer(chunk, 200, TimeUnit.MILLISECONDS)) return true
        }
        return false
    }

    /** No more data is coming (or nobody wants it any more). */
    fun finish() {
        closed = true
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        var chunk = current
        while (chunk == null || position >= chunk.size) {
            chunk = null
            while (chunk == null) {
                chunk = queue.poll(200, TimeUnit.MILLISECONDS)
                if (chunk == null && closed) {
                    // Drain what raced in between the poll and the flag
                    chunk = queue.poll() ?: return -1
                }
            }
            current = chunk
            position = 0
        }
        val count = minOf(length, chunk.size - position)
        System.arraycopy(chunk, position, buffer, offset, count)
        position += count
        return count
    }

    override fun close() {
        closed = true
        queue.clear()
    }

    private companion object {
        // 32 KB chunks: about 8 MB, a few seconds of video at the highest bitrates
        const val CAPACITY = 256
    }
}
