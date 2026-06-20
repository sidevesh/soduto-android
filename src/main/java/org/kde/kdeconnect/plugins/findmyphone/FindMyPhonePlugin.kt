/*
 * SPDX-FileCopyrightText: 2015 David Edmundson <david@davidedmundson.co.uk>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.findmyphone

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import org.kde.kdeconnect.DeviceType
import org.kde.kdeconnect.NetworkPacket
import org.kde.kdeconnect.helpers.DeviceHelper
import org.kde.kdeconnect.helpers.LifecycleHelper
import org.kde.kdeconnect.helpers.NotificationHelper
import org.kde.kdeconnect.plugins.Plugin
import org.kde.kdeconnect.plugins.PluginFactory.LoadablePlugin
import org.kde.kdeconnect.ui.PluginSettingsFragment
import org.kde.kdeconnect_tp.R
import java.io.IOException

@LoadablePlugin
class FindMyPhonePlugin : Plugin() {

    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager
    private lateinit var powerManager: PowerManager
    private lateinit var flashlightManager: FlashlightManager
    private lateinit var ringTimeout: SodutoRingTimeout
    private lateinit var ringStopper: SodutoRingStopper
    private var mediaPlayer: MediaPlayer? = null
    private var previousVolume: Int = -1
    private val notificationId: Int = SystemClock.elapsedRealtime().toInt()

    override val displayName: String
        get() = when (DeviceHelper.deviceType) {
            DeviceType.TV -> context.getString(R.string.findmyphone_title_tv)
            DeviceType.TABLET -> context.getString(R.string.findmyphone_title_tablet)
            DeviceType.PHONE -> context.getString(R.string.findmyphone_title)
            else -> context.getString(R.string.findmyphone_title)
        }

    override val description: String
        get() = context.getString(R.string.findmyphone_description)

    override fun onCreate() {
        notificationManager = context.getSystemService<NotificationManager>()!!
        audioManager = context.getSystemService<AudioManager>()!!
        powerManager = context.getSystemService<PowerManager>()!!
        flashlightManager = FlashlightManager(context)
        // Stop ringing by itself after a while so a lost device can't ring forever (Find My Device parity)
        ringTimeout = SodutoRingTimeout { stopRinging() }
        // Let a power-button press silence the ring like an incoming call
        ringStopper = SodutoRingStopper(context) { stopRinging() }

        val ringtoneString = preferences.getString(context.getString(R.string.findmyphone_preference_key_ringtone), "")

        // The chosen sound may not be playable (e.g. it was deleted, or the system default
        // ringtone is set to "None"), so fall back to other system sounds.
        val ringtoneCandidates = listOfNotNull(
            ringtoneString?.takeIf { it.isNotEmpty() }?.toUri(),
            Settings.System.DEFAULT_RINGTONE_URI,
            Settings.System.DEFAULT_ALARM_ALERT_URI,
            Settings.System.DEFAULT_NOTIFICATION_URI,
        ).distinct()

        mediaPlayer = ringtoneCandidates.firstNotNullOfOrNull { createMediaPlayer(it) }
        if (mediaPlayer == null) {
            Log.e(TAG, "No playable ringtone found, FindMyPhone will not play a sound")
        }
    }

    private fun createMediaPlayer(ringtone: Uri): MediaPlayer? {
        val player = MediaPlayer()
        return try {
            player.apply {
                setDataSource(context, ringtone)
                val audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                    .build()
                @Suppress("DEPRECATION")
                setWakeMode(context, PowerManager.SCREEN_DIM_WAKE_LOCK)
                setAudioAttributes(audioAttributes)
                isLooping = true
                prepare()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not use ringtone $ringtone", e)
            player.release()
            null
        }
    }

    override fun onDestroy() {
        ringTimeout.cancel()
        ringStopper.stop()
        if (mediaPlayer?.isPlaying == true) {
            stopPlaying()
        }
        mediaPlayer?.release()
        mediaPlayer = null
        stopFlashing()
    }

    override fun onPacketReceived(np: NetworkPacket): Boolean {
        // Ring/flash immediately so the device can be located by sound; the notification
        // below is only there to let the user silence it again once found.
        startPlaying()
        startFlashing()

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || LifecycleHelper.isInForeground) {
            val intent = Intent(context, FindMyPhoneActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(FindMyPhoneActivity.EXTRA_DEVICE_ID, device.deviceId)
            }
            context.startActivity(intent)
        } else if (powerManager.isInteractive) {
            // Screen on: an ongoing "Found it" notification, like a call notification
            showBroadcastNotification()
        } else if (SodutoFindMyPhone.canUseFullScreenIntent(context)) {
            // Screen off, full-screen access granted: wake the screen with the ring activity, like a call
            showActivityNotification()
        }
        // Screen off without full-screen access: just ring. The power button or the auto-stop
        // timeout silences it — no lingering notification, the way Google Find My Device behaves.
        return true
    }

    private fun foundItPendingIntent(): PendingIntent {
        val intent = Intent(context, FindMyPhoneReceiver::class.java).apply {
            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            action = FindMyPhoneReceiver.ACTION_FOUND_IT
            putExtra(FindMyPhoneReceiver.EXTRA_DEVICE_ID, device.deviceId)
        }

        return PendingIntent.getBroadcast(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun showBroadcastNotification() {
        // Screen on: tapping the notification body (or its action) silences the ring. No full-screen
        // intent here — the screen is already on, so it just shows as an ongoing heads-up.
        createNotification(foundItPendingIntent(), null)
    }

    private fun showActivityNotification() {
        val intent = Intent(context, FindMyPhoneActivity::class.java).apply {
            putExtra(FindMyPhoneActivity.EXTRA_DEVICE_ID, device.deviceId)
        }

        val pi = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        createNotification(pi, pi)
    }

    private fun createNotification(contentIntent: PendingIntent, fullScreenIntent: PendingIntent?) {
        // Persistent and call-like: stays put while ringing, with a "Found it" action to silence it.
        val notification = NotificationCompat.Builder(context, NotificationHelper.Channels.HIGHPRIORITY)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setOngoing(true)
            .setContentTitle(context.getString(R.string.findmyphone_ringing_title))
            .addAction(R.drawable.ic_notification, context.getString(R.string.findmyphone_found), foundItPendingIntent())
            .setGroup("BackgroundService")
        if (fullScreenIntent != null) {
            notification.setFullScreenIntent(fullScreenIntent, true)
        }

        notificationManager.notify(notificationId, notification.build())
    }

    fun startPlaying() {
        val player = mediaPlayer ?: return
        if (!player.isPlaying) {
            previousVolume = audioManager.getStreamVolume(AudioManager.STREAM_ALARM)
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            player.start()
            ringTimeout.schedule()
            ringStopper.start()
        }
    }

    /**
     * Single funnel for ending a ring from any trigger: the activity, the notification action,
     * the power-button stopper or the auto-stop timeout.
     */
    fun stopRinging() {
        stopPlaying()
        stopFlashing()
        hideNotification()
    }

    fun startFlashing() {
        if (isFlashlightEnabledInSettings() && isPermissionGranted(Manifest.permission.CAMERA)) {
            flashlightManager.startFlashing()
        }
    }

    fun hideNotification() {
        notificationManager.cancel(notificationId)
    }

    fun stopPlaying() {
        if (::ringTimeout.isInitialized) ringTimeout.cancel()
        if (::ringStopper.isInitialized) ringStopper.stop()
        if (previousVolume != -1) {
            audioManager.setStreamVolume(AudioManager.STREAM_ALARM, previousVolume, 0)
        }
        mediaPlayer?.let { player ->
            player.stop()
            try {
                player.prepare()
            } catch (e: IOException) {
                e.printStackTrace()
            }
        }
    }

    fun stopFlashing() {
        flashlightManager.stopFlashing()
    }

    override val supportedPacketTypes: Array<String> = arrayOf(PACKET_TYPE_FINDMYPHONE_REQUEST)

    override val outgoingPacketTypes: Array<String> = emptyArray()

    override val hasSettings: Boolean = true

    override val settingsScope = SettingsScope.APP_WIDE

    override fun getSettingsFragment(activity: Activity): PluginSettingsFragment =
        FindMyPhoneSettingsFragment.newInstance(pluginKey, device.deviceId, R.xml.findmyphoneplugin_preferences)

    override val requiredPermissions: Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyArray()
        }

    override val permissionExplanation: Int = R.string.findmyphone_notifications_explanation

    private fun isFlashlightEnabledInSettings(): Boolean {
        return preferences.getBoolean(context.getString(R.string.findmyphone_preference_key_flashlight), false)
    }

    companion object {
        const val PACKET_TYPE_FINDMYPHONE_REQUEST: String = "kdeconnect.findmyphone.request"
        private const val TAG = "FindMyPhonePlugin"
    }
}
