/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

/**
 * A way of running scrcpy's server with shell privileges and getting at its video and control sockets:
 * through Shizuku ([SodutoMirrorSession]) or through the phone's own wireless debugging
 * ([SodutoMirrorAdbSession]).
 */
internal interface SodutoMirrorBackend {
    interface Listener {
        /** The server is running (or why it couldn't be started: [error] set). */
        fun onStarted(error: String?, log: String?)
        fun onVideo(data: ByteArray)
        fun onAudio(data: ByteArray)

        /** Something the server reported that the user can do something about (see [SodutoMirrorRelay.RecentLog]) */
        fun onNotice(code: String) {}
        fun onDeviceMessage(data: ByteArray)
        fun onEnded(exitCode: Int, log: String)
    }

    /** Starts the server with these `key=value` options. The result comes back through the listener. */
    fun start(options: List<String>)

    fun sendControl(message: ByteArray)

    /** Stops the server and lets go of everything */
    fun stop()

    companion object {
        /** The scrcpy server bundled in assets: the server refuses to run with a different version string. */
        const val SERVER_VERSION = "5.0.1"
        const val SERVER_ASSET = "scrcpy-server-v5.0.1.jar"
        const val SERVER_PATH = "/data/local/tmp/soduto-scrcpy-server.jar"
    }
}
