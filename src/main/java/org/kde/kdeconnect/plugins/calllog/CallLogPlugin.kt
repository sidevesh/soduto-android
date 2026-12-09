/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.calllog

import android.Manifest
import android.provider.CallLog
import android.util.Log
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory.LoadablePlugin
import org.kde.kdeconnect_tp.R

/**
 * Soduto protocol extension (see protocol-extensions.md, "Call History Plugin"): lets a paired Soduto
 * client ask for this phone's call log, for the Recents list of its phone window.
 *
 * Other clients don't declare `kdeconnect.calllog.request`, so for them the feature simply doesn't exist.
 */
@LoadablePlugin
class CallLogPlugin : Plugin() {

    override val displayName: String
        get() = context.getString(R.string.pref_plugin_calllog)

    override val description: String
        get() = context.getString(R.string.pref_plugin_calllog_desc)

    override val requiredPermissions: Array<String> = arrayOf(Manifest.permission.READ_CALL_LOG)

    override val permissionExplanation: Int = R.string.calllog_permission_explanation

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        if (np.type != PACKET_TYPE_CALLLOG_REQUEST) return false
        val limit = np.getInt("limit", DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val since = np.getLong("since", 0)
        // The call log is a database query, keep it off the thread that reads packets
        ThreadHelper.runOnNewThread { sendCallLog(limit, since) }
        return true
    }

    private fun sendCallLog(limit: Int, since: Long) {
        val calls = try {
            buildJsonArray {
                val selection = if (since > 0) "${CallLog.Calls.DATE} > ?" else null
                val selectionArgs = if (since > 0) arrayOf(since.toString()) else null
                context.contentResolver.query(
                    CallLog.Calls.CONTENT_URI,
                    arrayOf(
                        CallLog.Calls.NUMBER,
                        CallLog.Calls.CACHED_NAME,
                        CallLog.Calls.TYPE,
                        CallLog.Calls.DATE,
                        CallLog.Calls.DURATION,
                    ),
                    selection,
                    selectionArgs,
                    "${CallLog.Calls.DATE} DESC",
                )?.use { cursor ->
                    var count = 0
                    while (count < limit && cursor.moveToNext()) {
                        add(buildJsonObject {
                            put("number", cursor.getString(0) ?: "")
                            cursor.getString(1)?.takeIf { it.isNotEmpty() }?.let { put("name", it) }
                            put("type", typeName(cursor.getInt(2)))
                            put("date", cursor.getLong(3))
                            put("duration", cursor.getLong(4))
                        })
                        count++
                    }
                }
            }
        } catch (e: SecurityException) {
            // Permission revoked while the plugin was running; the plugin reloads without it
            Log.w(TAG, "No access to the call log", e)
            return
        }
        device.sendPacket(NetworkPacket(PACKET_TYPE_CALLLOG).apply { this["calls"] = calls })
    }

    private fun typeName(type: Int): String = when (type) {
        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
        CallLog.Calls.MISSED_TYPE -> "missed"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        CallLog.Calls.VOICEMAIL_TYPE -> "voicemail"
        CallLog.Calls.BLOCKED_TYPE -> "blocked"
        // Incoming, and answered on another device
        else -> "incoming"
    }

    override val supportedPacketTypes: Array<String> = arrayOf(PACKET_TYPE_CALLLOG_REQUEST)
    override val outgoingPacketTypes: Array<String> = arrayOf(PACKET_TYPE_CALLLOG)

    companion object {
        private const val TAG = "CallLogPlugin"
        private const val PACKET_TYPE_CALLLOG_REQUEST = "kdeconnect.calllog.request"
        private const val PACKET_TYPE_CALLLOG = "kdeconnect.calllog"
        private const val DEFAULT_LIMIT = 100
        private const val MAX_LIMIT = 500
    }
}
