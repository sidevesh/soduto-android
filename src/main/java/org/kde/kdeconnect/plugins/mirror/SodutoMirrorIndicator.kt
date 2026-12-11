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
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import org.kde.kdeconnect_tp.R

/**
 * What tells the phone's owner that a computer is looking at (and, mirroring the screen, controlling) the phone:
 * a notification for as long as any window is open, with a Stop button, and, while the real screen is mirrored,
 * a small badge on the screen itself if the user allowed Soduto to draw over other apps.
 */
internal object SodutoMirrorIndicator {
    private const val TAG = "SodutoMirrorIndicator"
    private const val CHANNEL_ID = "soduto_mirroring"
    private const val NOTIFICATION_ID = 0x50d8
    const val ACTION_STOP = "com.thenoton.soduto.action.MIRROR_STOP"
    private const val PREFS_NAME = "soduto_mirror_ui"
    private const val KEY_BADGE = "badge"

    private val handler = Handler(Looper.getMainLooper())
    private var badge: View? = null

    fun isBadgeEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getBoolean(KEY_BADGE, true)

    fun setBadgeEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putBoolean(KEY_BADGE, enabled).apply()
    }

    /** Shows the notification (and badge) for `windows` open windows of `computer`, or removes them when there are none */
    @SuppressLint("MissingPermission")
    fun update(context: Context, computer: String, windows: Int, screen: Boolean) {
        val app = context.applicationContext
        if (windows == 0) {
            NotificationManagerCompat.from(app).cancel(NOTIFICATION_ID)
            hideBadge(app)
            return
        }
        NotificationManagerCompat.from(app).createNotificationChannel(
            NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName(app.getString(R.string.mirror_indicator_channel))
                .setVibrationEnabled(false)
                .build()
        )
        val stop = PendingIntent.getBroadcast(
            app, 0,
            Intent(ACTION_STOP).setComponent(ComponentName(app, SodutoMirrorStopReceiver::class.java)),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val text = app.getString(if (screen) R.string.mirror_indicator_screen else R.string.mirror_indicator_apps, computer)
        val notification = NotificationCompat.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(app.getString(R.string.mirror_indicator_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, app.getString(R.string.mirror_indicator_stop), stop)
            .build()
        try {
            NotificationManagerCompat.from(app).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            Log.w(TAG, "No permission to show the mirroring notification", e)
        }
        if (screen) showBadge(app, text) else hideBadge(app)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showBadge(context: Context, text: String) {
        if (!isBadgeEnabled(context) || !Settings.canDrawOverlays(context)) return
        handler.post {
            if (badge != null) return@post
            val density = context.resources.displayMetrics.density
            val view = TextView(context).apply {
                this.text = text
                setTextColor(Color.WHITE)
                textSize = 12f
                setPadding((12 * density).toInt(), (5 * density).toInt(), (12 * density).toInt(), (5 * density).toInt())
                background = GradientDrawable().apply {
                    setColor(0xCC000000.toInt())
                    cornerRadius = 40 * density
                }
            }
            @Suppress("DEPRECATION")
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else WindowManager.LayoutParams.TYPE_PHONE
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
                // Never takes touches or focus: the computer's taps and the user's own go to the apps underneath
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (28 * density).toInt()
            }
            try {
                (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(view, params)
                badge = view
            } catch (e: Exception) {
                Log.w(TAG, "Could not show the mirroring badge", e)
            }
        }
    }

    private fun hideBadge(context: Context) {
        handler.post {
            val view = badge ?: return@post
            badge = null
            try {
                (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(view)
            } catch (_: Exception) {
            }
        }
    }
}

/** The Stop button of the mirroring notification */
class SodutoMirrorStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == SodutoMirrorIndicator.ACTION_STOP) MirrorPlugin.stopFromPhone()
    }
}
