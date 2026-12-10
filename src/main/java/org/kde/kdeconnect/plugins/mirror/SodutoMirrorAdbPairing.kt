/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import io.github.muntashirakon.adb.android.AdbMdns
import org.kde.kdeconnect.helpers.NotificationHelper
import org.kde.kdeconnect.helpers.ThreadHelper
import org.kde.kdeconnect_tp.R

/**
 * Pairing with the phone's adb daemon, the way Shizuku does it: Android only offers pairing while its
 * "Pair device with pairing code" dialog is open in Settings, and an app can't take input over another one,
 * so this keeps a notification with a reply field. When the dialog opens, the notification asks for the code.
 */
internal object SodutoMirrorAdbPairing {
    const val ACTION_PAIR = "com.thenoton.soduto.action.MIRROR_ADB_PAIR"
    const val KEY_CODE = "pairing_code"
    const val EXTRA_HOST = "host"
    const val EXTRA_PORT = "port"
    private const val NOTIFICATION_ID = 0x50d7
    private const val TAG = "SodutoMirrorAdbPairing"
    private const val GIVE_UP_MS = 5 * 60 * 1000L

    private var mdns: AdbMdns? = null
    private val handler = Handler(Looper.getMainLooper())
    private var giveUp: Runnable? = null

    /** Called once the pairing worked, for whoever was waiting for it */
    @Volatile var onPaired: (() -> Unit)? = null

    /** Starts looking for the pairing dialog and tells the user what to open */
    @Synchronized
    fun begin(context: Context, whenPaired: () -> Unit) {
        val app = context.applicationContext
        onPaired = whenPaired
        if (mdns?.isRunning == true) return
        notifyWaiting(app)
        val discovery = AdbMdns(app, AdbMdns.SERVICE_TYPE_TLS_PAIRING) { host, port ->
            if (host != null && port > 0) notifyEnterCode(app, host.hostAddress ?: return@AdbMdns, port)
            else notifyWaiting(app)
        }
        mdns = discovery
        discovery.start()
        // Stop looking after a while, counted from the latest begin(), not from an earlier one
        giveUp?.let { handler.removeCallbacks(it) }
        val timeout = Runnable { stop(app, dismiss = true) }
        giveUp = timeout
        handler.postDelayed(timeout, GIVE_UP_MS)
    }

    @Synchronized
    fun stop(context: Context, dismiss: Boolean) {
        try {
            mdns?.stop()
        } catch (_: Exception) {
        }
        mdns = null
        giveUp?.let { handler.removeCallbacks(it) }
        giveUp = null
        if (dismiss) cancel(context)
    }

    /** Pairs with the code the user typed in the notification */
    fun pair(context: Context, host: String, port: Int, code: String) {
        val app = context.applicationContext
        ThreadHelper.runOnNewThread {
            val success = try {
                SodutoMirrorAdb.manager(app).pair(host, port, code.trim())
            } catch (e: Exception) {
                Log.w(TAG, "Pairing failed", e)
                false
            }
            if (success) {
                SodutoMirrorAdb.setPaired(app, true)
                stop(app, dismiss = false)
                notify(app, R.string.mirror_adb_pairing_done, R.string.mirror_adb_pairing_done_text, null)
                val callback = onPaired
                onPaired = null
                callback?.invoke()
            } else {
                // Android closes the pairing dialog's port after a failed try; the next discovery asks again
                notify(app, R.string.mirror_adb_pairing_failed, R.string.mirror_adb_pairing_failed_text, null)
            }
        }
    }

    private fun notifyWaiting(context: Context) {
        notify(context, R.string.mirror_adb_pairing_title, R.string.mirror_adb_pairing_waiting, null)
    }

    private fun notifyEnterCode(context: Context, host: String, port: Int) {
        val intent = Intent(ACTION_PAIR)
            .setComponent(ComponentName(context, SodutoMirrorAdbPairingReceiver::class.java))
            .putExtra(EXTRA_HOST, host)
            .putExtra(EXTRA_PORT, port)
        // The reply is written into the intent, so it has to be mutable
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pending = PendingIntent.getBroadcast(context, port, intent, flags)
        val remoteInput = RemoteInput.Builder(KEY_CODE).setLabel(context.getString(R.string.mirror_adb_pairing_code_label)).build()
        val action = NotificationCompat.Action.Builder(R.drawable.ic_notification, context.getString(R.string.mirror_adb_pairing_enter), pending)
            .addRemoteInput(remoteInput)
            .build()
        notify(context, R.string.mirror_adb_pairing_title, R.string.mirror_adb_pairing_found, action)
    }

    @SuppressLint("MissingPermission")
    private fun notify(context: Context, title: Int, text: Int, action: NotificationCompat.Action?) {
        val builder = NotificationCompat.Builder(context, NotificationHelper.Channels.HIGHPRIORITY)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(context.getString(title))
            .setContentText(context.getString(text))
            .setStyle(NotificationCompat.BigTextStyle().bigText(context.getString(text)))
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        if (action != null) builder.addAction(action)
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "No permission to show the pairing notification", e)
        }
    }

    private fun cancel(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }
}

/** Gets the pairing code typed into the notification's reply field */
class SodutoMirrorAdbPairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SodutoMirrorAdbPairing.ACTION_PAIR) return
        val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(SodutoMirrorAdbPairing.KEY_CODE)?.toString()
        val host = intent.getStringExtra(SodutoMirrorAdbPairing.EXTRA_HOST)
        val port = intent.getIntExtra(SodutoMirrorAdbPairing.EXTRA_PORT, -1)
        if (code.isNullOrBlank() || host == null || port <= 0) return
        SodutoMirrorAdbPairing.pair(context, host, port, code)
    }
}
