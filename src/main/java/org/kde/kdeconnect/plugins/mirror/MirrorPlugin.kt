/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.core.graphics.drawable.toBitmap
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory.LoadablePlugin
import org.kde.kdeconnect.plugins.clipboard.SodutoShizuku
import org.kde.kdeconnect.ui.PluginSettingsFragment
import org.kde.kdeconnect_tp.R
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream

/**
 * Soduto protocol extension (see protocol-extensions.md, "Phone Mirroring Plugin"): lets a paired Soduto
 * computer show and control this phone in a window of its own, like iPhone Mirroring.
 *
 * scrcpy's server, started through Shizuku, draws the apps on a virtual display, so the phone's own screen
 * stays as it is. Its video comes to the computer as a packet payload (a TLS stream), its control channel
 * (input, clipboard, starting apps, resizing) rides in packets.
 *
 * Other clients don't declare `kdeconnect.mirror.request`, so for them the feature simply doesn't exist.
 */
@LoadablePlugin
class MirrorPlugin : Plugin() {

    override val displayName: String
        get() = context.getString(R.string.pref_plugin_mirror)

    override val description: String
        get() = context.getString(R.string.pref_plugin_mirror_desc)

    // Virtual displays that take touch input need Android 10
    // Mirroring the screen works from Android 6 (with Shizuku); app windows (virtual displays) need Android 10, which
    // startSession checks, so that older phones still get the feature they can have
    override val minSdk: Int = Build.VERSION_CODES.M

    override val hasSettings: Boolean = true

    override val settingsScope = SettingsScope.PER_PLUGIN

    override fun getSettingsFragment(activity: Activity): PluginSettingsFragment {
        return SodutoMirrorSettingsFragment.newInstance(pluginKey, device.deviceId, R.xml.mirrorplugin_preferences)
    }

    /** One mirroring window of the computer: its own server and virtual display. */
    private class SessionState(
        val id: Int,
        val request: NetworkPacket,
        val pipe: SodutoMirrorPipe,
        val audioPipe: SodutoMirrorPipe?,
        val video: Boolean,
        val screen: Boolean,
    ) {
        var backend: SodutoMirrorBackend? = null
        var running = false
    }

    private val lock = Any()
    private val sessions = HashMap<Int, SessionState>()

    /** What the computer asked for, waiting for the user to allow Soduto in Shizuku or to pair wireless debugging. */
    private val pendingStarts = ArrayList<NetworkPacket>()

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != SodutoShizuku.PERMISSION_REQUEST_CODE) return@OnRequestPermissionResultListener
        val requests = synchronized(lock) { pendingStarts.toList().also { pendingStarts.clear() } }
        for (request in requests) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                ThreadHelper.runOnNewThread { startSession(request) }
            } else {
                sendStatus(sessionOf(request), STATE_ERROR, ERROR_SHIZUKU_NEEDS_PERMISSION)
            }
        }
    }

    override fun onCreate() {
        try {
            Shizuku.addRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }
        stopAllSessions()
    }

    private fun sessionOf(np: NetworkPacket): Int = np.getInt("session", 0)

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        when (np.type) {
            PACKET_TYPE_REQUEST -> {
                when (np.getString("action", "status")) {
                    "start" -> ThreadHelper.runOnNewThread { startSession(np) }
                    "stop" -> stopSession(sessionOf(np))
                    else -> sendStatus(sessionOf(np), currentState(sessionOf(np)), null)
                }
            }
            PACKET_TYPE_CONTROL -> {
                val data = np.getStringOrNull("data") ?: return true
                val bytes = try {
                    Base64.decode(data, Base64.NO_WRAP)
                } catch (_: IllegalArgumentException) {
                    return true
                }
                synchronized(lock) { sessions[sessionOf(np)]?.backend }?.sendControl(bytes)
            }
            PACKET_TYPE_APPS_REQUEST -> ThreadHelper.runOnNewThread { sendApps() }
            else -> return false
        }
        return true
    }

    // ── Sessions ──────────────────────────────────────────────────────────────

    private fun currentState(id: Int): String = synchronized(lock) {
        val state = sessions[id]
        when {
            state == null -> STATE_IDLE
            state.running -> STATE_RUNNING
            else -> STATE_STARTING
        }
    }

    private fun startSession(request: NetworkPacket) {
        val id = sessionOf(request)
        synchronized(lock) {
            if (sessions.containsKey(id)) {
                // Already going: the computer may have lost track of it, tell it again
                sendStatus(id, currentState(id), null)
                return
            }
            if (sessions.size >= MAX_SESSIONS) {
                sendStatus(id, STATE_ERROR, ERROR_TOO_MANY)
                return
            }
            if (activeOwner != null && activeOwner !== this) {
                sendStatus(id, STATE_ERROR, ERROR_IN_USE)
                return
            }
        }
        // Windows of apps live on a virtual display (Android 10); mirroring the screen itself needs nothing newer than 6
        val screen = request.getString("mode", "apps") == "screen"
        if (!screen && request.getBoolean("video", true) && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            sendStatus(id, STATE_ERROR, ERROR_UNSUPPORTED_ANDROID)
            return
        }
        if (!SodutoShizuku.isBinderAlive() && SodutoShizuku.isInstalled(context)) SodutoShizuku.awaitBinder(2000)
        val shizukuReady = SodutoShizuku.isBinderAlive() && !SodutoShizuku.isUnsupported() && SodutoShizuku.hasPermission()
        val adbPaired = SodutoMirrorAdb.isSupported() && SodutoMirrorAdb.isPaired(context)
        if (!shizukuReady) {
            if (SodutoShizuku.isUnsupported()) {
                sendStatus(id, STATE_ERROR, ERROR_SHIZUKU_OUTDATED)
                return
            }
            if (SodutoShizuku.isBinderAlive() && !adbPaired) {
                // Shizuku asks on this phone; the answer starts the session
                synchronized(lock) { pendingStarts.add(request) }
                sendStatus(id, STATE_ERROR, ERROR_SHIZUKU_NEEDS_PERMISSION)
                SodutoShizuku.requestPermission()
                return
            }
            if (!adbPaired) {
                if (SodutoMirrorAdb.isSupported()) {
                    // No Shizuku: wireless debugging, once paired, does the same
                    waitForAdbPairing(request)
                } else {
                    sendStatus(id, STATE_ERROR, if (SodutoShizuku.isInstalled(context)) ERROR_SHIZUKU_NOT_RUNNING else ERROR_SHIZUKU_NOT_INSTALLED)
                }
                return
            }
        }

        val audioPipe = if (request.getBoolean("audio", true) && device.supportsPacketType(PACKET_TYPE_AUDIO)) SodutoMirrorPipe() else null
        // An audio-only session (video off) carries the phone's sound for all the computer's windows
        val video = request.getBoolean("video", true)
        if (!video && audioPipe == null) {
            sendStatus(id, STATE_ERROR, ERROR_SERVER_FAILED)
            return
        }
        val state = SessionState(id, request, SodutoMirrorPipe(), audioPipe, video, screen)
        val listener = sessionListener(state)
        val backend: SodutoMirrorBackend =
            if (shizukuReady) SodutoMirrorSession(context, listener) else SodutoMirrorAdbSession(context, listener)
        state.backend = backend
        synchronized(lock) {
            sessions[id] = state
            activeOwner = this
        }
        sendStatus(id, STATE_STARTING, null)
        backend.start(serverOptions(request, audioPipe != null, video, screen))
    }

    /** Wireless debugging isn't paired yet: a notification takes the user through it, then the sessions start */
    private fun waitForAdbPairing(request: NetworkPacket) {
        synchronized(lock) { pendingStarts.add(request) }
        sendStatus(sessionOf(request), STATE_ERROR, ERROR_ADB_NEEDS_PAIRING)
        SodutoMirrorAdbPairing.begin(context) {
            val waiting = synchronized(lock) { pendingStarts.toList().also { pendingStarts.clear() } }
            for (pending in waiting) ThreadHelper.runOnNewThread { startSession(pending) }
        }
    }

    private fun serverOptions(request: NetworkPacket, audio: Boolean, video: Boolean, screen: Boolean): List<String> {
        if (!video) {
            return listOf("log_level=info", "video=false", "control=false", "audio=true", "audio_codec=raw", "audio_dup=false")
        }
        if (screen) {
            // The phone's own screen: its size, capped to the longest side the computer asked for
            return listOf(
                "log_level=info",
                "audio=$audio",
                "audio_codec=raw",
                "audio_dup=false",
                "video_codec=h264",
                "video_bit_rate=${request.getInt("bitrate", 8_000_000).coerceIn(1_000_000, 40_000_000)}",
                "max_fps=${request.getInt("maxFps", 60).coerceIn(10, 120)}",
                "max_size=${request.getInt("maxSize", 1920).coerceIn(480, 4096)}",
                "clipboard_autosync=true",
            )
        }
        val width = request.getInt("width", 540).coerceIn(240, 4096)
        val height = request.getInt("height", 1170).coerceIn(240, 4096)
        val dpi = request.getInt("dpi", 320).coerceIn(120, 640)
        val fps = request.getInt("maxFps", 60).coerceIn(10, 120)
        val bitrate = request.getInt("bitrate", 8_000_000).coerceIn(1_000_000, 40_000_000)
        return listOf(
            "log_level=info",
            // Raw 48 kHz stereo PCM: nothing to decode on the computer. The phone itself is muted meanwhile.
            "audio=$audio",
            "audio_codec=raw",
            "audio_dup=false",
            "video_codec=h264",
            "video_bit_rate=$bitrate",
            "max_fps=$fps",
            // A virtual display the computer can resize, so the apps never show on the phone itself
            "new_display=${width}x$height/$dpi",
            "flex_display=true",
            "vd_system_decorations=false",
            // The on-screen keyboard belongs on the virtual display, not on the phone
            "display_ime_policy=local",
            "clipboard_autosync=true",
            // Pokes the virtual display now and then so it doesn't go to sleep while the window is open
            "keep_active=${request.getBoolean("keepAwake", true)}",
        )
    }

    private fun sessionListener(state: SessionState) = object : SodutoMirrorBackend.Listener {
        override fun onStarted(error: String?, log: String?) {
            if (error != null) {
                val request = state.request
                releaseSession(state)
                if (error == ERROR_ADB_NEEDS_PAIRING) {
                    // The phone's adb daemon forgot us: pair again, then carry on
                    waitForAdbPairing(request)
                } else {
                    sendStatus(state.id, STATE_ERROR, error, log)
                }
                return
            }
            synchronized(lock) {
                if (sessions[state.id] !== state) return
                state.running = true
            }
            refreshIndicator()
            if (state.video) {
                device.sendPacket(NetworkPacket(PACKET_TYPE_VIDEO).apply {
                    this["session"] = state.id
                    payload = NetworkPacket.Payload(state.pipe, -1)
                })
            }
            if (state.audioPipe != null) {
                device.sendPacket(NetworkPacket(PACKET_TYPE_AUDIO).apply {
                    this["session"] = state.id
                    payload = NetworkPacket.Payload(state.audioPipe, -1)
                })
            }
            sendStatus(state.id, STATE_RUNNING, null)
        }

        override fun onVideo(data: ByteArray) {
            state.pipe.write(data)
        }

        override fun onAudio(data: ByteArray) {
            state.audioPipe?.write(data)
        }

        override fun onNotice(code: String) {
            sendStatus(state.id, currentState(state.id), null, notice = code)
        }

        override fun onDeviceMessage(data: ByteArray) {
            device.sendPacket(NetworkPacket(PACKET_TYPE_DEVICE).apply {
                this["session"] = state.id
                this["data"] = Base64.encodeToString(data, Base64.NO_WRAP)
            })
        }

        override fun onEnded(exitCode: Int, log: String) {
            val current = synchronized(lock) { sessions[state.id] === state }
            releaseSession(state)
            if (current) {
                if (exitCode == 0 || exitCode == -1) sendStatus(state.id, STATE_IDLE, null)
                else sendStatus(state.id, STATE_ERROR, ERROR_SERVER_FAILED, log)
            }
        }
    }

    /** Forget this session (its server is already gone or never started) and free what it used. */
    private fun releaseSession(state: SessionState) {
        synchronized(lock) {
            if (sessions[state.id] !== state) return
            sessions.remove(state.id)
            if (sessions.isEmpty() && activeOwner === this) activeOwner = null
        }
        state.pipe.finish()
        state.audioPipe?.finish()
        refreshIndicator()
        val backend = state.backend
        if (state.screen && backend != null) {
            // The screen may have been turned off for the mirroring: turn it back on before the server goes
            backend.sendControl(byteArrayOf(CONTROL_SET_DISPLAY_POWER, 1))
            Handler(Looper.getMainLooper()).postDelayed({ backend.stop() }, 250)
        } else {
            backend?.stop()
        }
    }

    /** The notification (and badge) follow the open windows: audio-only sessions don't count */
    private fun refreshIndicator() {
        val (windows, screen) = synchronized(lock) {
            val shown = sessions.values.filter { it.video }
            shown.size to shown.any { it.screen }
        }
        SodutoMirrorIndicator.update(context, device.name, windows, screen)
    }

    private fun stopSession(id: Int) {
        synchronized(lock) { pendingStarts.removeAll { sessionOf(it) == id } }
        val state = synchronized(lock) { sessions[id] } ?: return
        releaseSession(state)
        sendStatus(id, STATE_IDLE, null)
    }

    private fun stopAllSessions() {
        synchronized(lock) { pendingStarts.clear() }
        val all = synchronized(lock) { sessions.values.toList() }
        all.forEach { releaseSession(it) }
    }

    private fun sendStatus(id: Int, state: String, error: String?, log: String? = null, notice: String? = null) {
        val np = NetworkPacket(PACKET_TYPE_STATUS)
        np["session"] = id
        np["state"] = state
        if (error != null) np["error"] = error
        if (notice != null) np["notice"] = notice
        np["screenMirroring"] = true
        np["appWindows"] = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (!log.isNullOrEmpty()) np["log"] = log
        np["shizukuInstalled"] = SodutoShizuku.isInstalled(context)
        np["shizukuRunning"] = SodutoShizuku.isBinderAlive()
        np["shizukuPermission"] = SodutoShizuku.hasPermission()
        np["adbSupported"] = SodutoMirrorAdb.isSupported()
        np["adbPaired"] = SodutoMirrorAdb.isPaired(context)
        np["sdk"] = Build.VERSION.SDK_INT
        np["model"] = Build.MODEL
        device.sendPacket(np)
    }

    // ── Apps ──────────────────────────────────────────────────────────────────

    /** The launcher apps as a JSON array in the payload: package, label and a PNG icon. */
    private fun sendApps() {
        val appWindows = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        if (!appWindows) {
            // No virtual displays before Android 10: there are no app windows to offer, only what the phone can do
            device.sendPacket(NetworkPacket(PACKET_TYPE_APPS).apply { putCapabilities(this, 0) })
            return
        }
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = HashSet<String>()
        val entries = pm.queryIntentActivities(launcher, 0)
            .filter { seen.add(it.activityInfo.packageName) }
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .sortedBy { it.second.lowercase() }
        val apps: JsonArray = buildJsonArray {
            for ((pkg, label) in entries) {
                val icon = try {
                    pm.getApplicationIcon(pkg).toBitmap(ICON_SIZE, ICON_SIZE, Bitmap.Config.ARGB_8888)
                } catch (_: Exception) {
                    null
                }
                add(buildJsonObject {
                    put("package", pkg)
                    put("label", label)
                    if (icon != null) {
                        val out = ByteArrayOutputStream()
                        icon.compress(Bitmap.CompressFormat.PNG, 100, out)
                        put("icon", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
                    }
                })
            }
        }
        val body: JsonObject = buildJsonObject { put("apps", apps) }
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        device.sendPacket(NetworkPacket(PACKET_TYPE_APPS).apply {
            putCapabilities(this, entries.size)
            payload = NetworkPacket.Payload(bytes)
        })
    }

    /** What this phone can do, so the computer only offers what will work (see the protocol notes) */
    private fun putCapabilities(np: NetworkPacket, count: Int) {
        np["count"] = count
        np["appWindows"] = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        np["audio"] = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        np["sdk"] = Build.VERSION.SDK_INT
    }

    override val supportedPacketTypes: Array<String> =
        arrayOf(PACKET_TYPE_REQUEST, PACKET_TYPE_CONTROL, PACKET_TYPE_APPS_REQUEST)
    override val outgoingPacketTypes: Array<String> =
        arrayOf(PACKET_TYPE_STATUS, PACKET_TYPE_VIDEO, PACKET_TYPE_AUDIO, PACKET_TYPE_DEVICE, PACKET_TYPE_APPS)

    companion object {
        private const val PACKET_TYPE_REQUEST = "kdeconnect.mirror.request"
        private const val PACKET_TYPE_CONTROL = "kdeconnect.mirror.control"
        private const val PACKET_TYPE_APPS_REQUEST = "kdeconnect.mirror.apps.request"
        private const val PACKET_TYPE_STATUS = "kdeconnect.mirror.status"
        private const val PACKET_TYPE_VIDEO = "kdeconnect.mirror.video"
        private const val PACKET_TYPE_AUDIO = "kdeconnect.mirror.audio"
        private const val PACKET_TYPE_DEVICE = "kdeconnect.mirror.device"
        private const val PACKET_TYPE_APPS = "kdeconnect.mirror.apps"

        private const val STATE_IDLE = "idle"
        private const val STATE_STARTING = "starting"
        private const val STATE_RUNNING = "running"
        private const val STATE_ERROR = "error"

        private const val ERROR_UNSUPPORTED_ANDROID = "unsupported_android"
        private const val ERROR_SHIZUKU_NOT_INSTALLED = "shizuku_not_installed"
        private const val ERROR_SHIZUKU_NOT_RUNNING = "shizuku_not_running"
        private const val ERROR_SHIZUKU_OUTDATED = "shizuku_outdated"
        private const val ERROR_SHIZUKU_NEEDS_PERMISSION = "shizuku_needs_permission"
        private const val ERROR_ADB_NEEDS_PAIRING = "adb_needs_pairing"
        private const val ERROR_TOO_MANY = "too_many_windows"
        private const val ERROR_IN_USE = "in_use"
        private const val ERROR_SERVER_FAILED = "server_failed"

        private const val ICON_SIZE = 192
        private const val CONTROL_SET_DISPLAY_POWER: Byte = 10
        private const val MAX_SESSIONS = 5

        /** The phone has one set of Shizuku-side helpers: one mirroring session at a time. */
        @Volatile private var activeOwner: MirrorPlugin? = null

        /** The Stop button of the notification: closes every window, and tells the computer */
        fun stopFromPhone() {
            val owner = activeOwner ?: return
            val ids = synchronized(owner.lock) { owner.sessions.keys.toList() }
            ids.forEach { owner.stopSession(it) }
        }
    }
}
