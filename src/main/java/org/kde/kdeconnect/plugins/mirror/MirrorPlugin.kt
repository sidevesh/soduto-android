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
    override val minSdk: Int = Build.VERSION_CODES.Q

    override val hasSettings: Boolean = true

    override val settingsScope = SettingsScope.PER_PLUGIN

    override fun getSettingsFragment(activity: Activity): PluginSettingsFragment {
        return SodutoMirrorSettingsFragment.newInstance(pluginKey, device.deviceId, R.xml.mirrorplugin_preferences)
    }

    private val lock = Any()
    private var session: SodutoMirrorBackend? = null
    private var pipe: SodutoMirrorPipe? = null
    private var audioPipe: SodutoMirrorPipe? = null
    private var running = false

    /** What the computer asked for, waiting for the user to allow Soduto in Shizuku. */
    private var pendingStart: NetworkPacket? = null
    private var lastRequest: NetworkPacket? = null

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode != SodutoShizuku.PERMISSION_REQUEST_CODE) return@OnRequestPermissionResultListener
        val request = synchronized(lock) { pendingStart.also { pendingStart = null } }
        if (request != null && grantResult == PackageManager.PERMISSION_GRANTED) {
            ThreadHelper.runOnNewThread { startSession(request) }
        } else if (request != null) {
            sendStatus(STATE_ERROR, ERROR_SHIZUKU_NEEDS_PERMISSION)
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
        stopSession()
    }

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        when (np.type) {
            PACKET_TYPE_REQUEST -> {
                when (np.getString("action", "status")) {
                    "start" -> ThreadHelper.runOnNewThread { startSession(np) }
                    "stop" -> stopSession()
                    else -> sendStatus(currentState(), null)
                }
            }
            PACKET_TYPE_CONTROL -> {
                val data = np.getStringOrNull("data") ?: return true
                val bytes = try {
                    Base64.decode(data, Base64.NO_WRAP)
                } catch (_: IllegalArgumentException) {
                    return true
                }
                synchronized(lock) { session }?.sendControl(bytes)
            }
            PACKET_TYPE_APPS_REQUEST -> ThreadHelper.runOnNewThread { sendApps() }
            else -> return false
        }
        return true
    }

    // ── Session ───────────────────────────────────────────────────────────────

    private fun currentState(): String = synchronized(lock) {
        when {
            running -> STATE_RUNNING
            session != null -> STATE_STARTING
            else -> STATE_IDLE
        }
    }

    private fun startSession(request: NetworkPacket) {
        synchronized(lock) {
            if (session != null) {
                // Already going: the computer may have lost track of it, tell it again
                sendStatus(currentState(), null)
                return
            }
            if (activeOwner != null && activeOwner !== this) {
                sendStatus(STATE_ERROR, ERROR_IN_USE)
                return
            }
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            sendStatus(STATE_ERROR, ERROR_UNSUPPORTED_ANDROID)
            return
        }
        val shizukuReady = SodutoShizuku.isBinderAlive() && !SodutoShizuku.isUnsupported() && SodutoShizuku.hasPermission()
        val adbPaired = SodutoMirrorAdb.isSupported() && SodutoMirrorAdb.isPaired(context)
        if (!shizukuReady) {
            if (SodutoShizuku.isUnsupported()) {
                sendStatus(STATE_ERROR, ERROR_SHIZUKU_OUTDATED)
                return
            }
            if (SodutoShizuku.isBinderAlive() && !adbPaired) {
                // Shizuku asks on this phone; the answer starts the session
                synchronized(lock) { pendingStart = request }
                sendStatus(STATE_ERROR, ERROR_SHIZUKU_NEEDS_PERMISSION)
                SodutoShizuku.requestPermission()
                return
            }
            if (!adbPaired) {
                if (SodutoMirrorAdb.isSupported()) {
                    // No Shizuku: wireless debugging, once paired, does the same
                    waitForAdbPairing(request)
                } else {
                    sendStatus(STATE_ERROR, if (SodutoShizuku.isInstalled(context)) ERROR_SHIZUKU_NOT_RUNNING else ERROR_SHIZUKU_NOT_INSTALLED)
                }
                return
            }
        }

        val newPipe = SodutoMirrorPipe()
        val newAudioPipe = if (request.getBoolean("audio", true) && device.supportsPacketType(PACKET_TYPE_AUDIO)) SodutoMirrorPipe() else null
        val listener = sessionListener(newPipe, newAudioPipe)
        val newSession: SodutoMirrorBackend =
            if (shizukuReady) SodutoMirrorSession(context, listener) else SodutoMirrorAdbSession(context, listener)
        synchronized(lock) {
            session = newSession
            pipe = newPipe
            audioPipe = newAudioPipe
            running = false
            activeOwner = this
            lastRequest = request
        }
        sendStatus(STATE_STARTING, null)
        newSession.start(serverOptions(request, newAudioPipe != null))
    }

    /** Wireless debugging isn't paired yet: a notification takes the user through it, then the session starts */
    private fun waitForAdbPairing(request: NetworkPacket) {
        synchronized(lock) { pendingStart = request }
        sendStatus(STATE_ERROR, ERROR_ADB_NEEDS_PAIRING)
        SodutoMirrorAdbPairing.begin(context) {
            val waiting = synchronized(lock) { pendingStart.also { pendingStart = null } }
            if (waiting != null) ThreadHelper.runOnNewThread { startSession(waiting) }
        }
    }

    private fun serverOptions(request: NetworkPacket, audio: Boolean): List<String> {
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
        )
    }

    private fun sessionListener(ownPipe: SodutoMirrorPipe, ownAudioPipe: SodutoMirrorPipe?) = object : SodutoMirrorBackend.Listener {
        override fun onStarted(error: String?, log: String?) {
            if (error != null) {
                val request = synchronized(lock) { lastRequest }
                releaseSession(ownPipe)
                if (error == ERROR_ADB_NEEDS_PAIRING && request != null) {
                    // The phone's adb daemon forgot us: pair again, then carry on
                    waitForAdbPairing(request)
                } else {
                    sendStatus(STATE_ERROR, error, log)
                }
                return
            }
            synchronized(lock) {
                if (pipe !== ownPipe) return
                running = true
            }
            device.sendPacket(NetworkPacket(PACKET_TYPE_VIDEO).apply {
                payload = NetworkPacket.Payload(ownPipe, -1)
            })
            if (ownAudioPipe != null) {
                device.sendPacket(NetworkPacket(PACKET_TYPE_AUDIO).apply {
                    payload = NetworkPacket.Payload(ownAudioPipe, -1)
                })
            }
            sendStatus(STATE_RUNNING, null)
        }

        override fun onVideo(data: ByteArray) {
            ownPipe.write(data)
        }

        override fun onAudio(data: ByteArray) {
            ownAudioPipe?.write(data)
        }

        override fun onDeviceMessage(data: ByteArray) {
            device.sendPacket(NetworkPacket(PACKET_TYPE_DEVICE).apply {
                this["data"] = Base64.encodeToString(data, Base64.NO_WRAP)
            })
        }

        override fun onEnded(exitCode: Int, log: String) {
            val current = synchronized(lock) { pipe === ownPipe }
            releaseSession(ownPipe)
            if (current) {
                if (exitCode == 0 || exitCode == -1) sendStatus(STATE_IDLE, null)
                else sendStatus(STATE_ERROR, ERROR_SERVER_FAILED, log)
            }
        }
    }

    /** Forget this session (the server is already gone or never started) and free Shizuku's process. */
    private fun releaseSession(ownPipe: SodutoMirrorPipe) {
        val finished: SodutoMirrorBackend?
        val audioPipeToFinish: SodutoMirrorPipe?
        synchronized(lock) {
            if (pipe !== ownPipe) return
            finished = session
            audioPipeToFinish = audioPipe
            session = null
            pipe = null
            audioPipe = null
            running = false
            if (activeOwner === this) activeOwner = null
        }
        ownPipe.finish()
        audioPipeToFinish?.finish()
        finished?.stop()
    }

    private fun stopSession() {
        synchronized(lock) { pendingStart = null }
        val currentPipe = synchronized(lock) { pipe } ?: return
        releaseSession(currentPipe)
        sendStatus(STATE_IDLE, null)
    }

    private fun sendStatus(state: String, error: String?, log: String? = null) {
        val np = NetworkPacket(PACKET_TYPE_STATUS)
        np["state"] = state
        if (error != null) np["error"] = error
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
            this["count"] = entries.size
            payload = NetworkPacket.Payload(bytes)
        })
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
        private const val ERROR_IN_USE = "in_use"
        private const val ERROR_SERVER_FAILED = "server_failed"

        private const val ICON_SIZE = 96

        /** The phone has one set of Shizuku-side helpers: one mirroring session at a time. */
        @Volatile private var activeOwner: MirrorPlugin? = null
    }
}
