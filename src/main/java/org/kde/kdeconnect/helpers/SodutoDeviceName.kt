/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.helpers

import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import androidx.core.content.edit

/**
 * The name this phone shows to computers. Unless the user typed one in Soduto's settings, it is the name they
 * gave the phone in Android's own settings ("Swapnil's S23 Ultra"), not the model's marketing name from the
 * device database ("Galaxy S23 Ultra"), which stays the fallback.
 */
internal object SodutoDeviceName {
    private const val KEY_AUTO = "device_name_auto"
    private const val KEY_MIGRATED = "device_name_source_v2"

    /** The name from Android's settings: About phone > Device name, or the Bluetooth name */
    private fun systemName(context: Context): String? {
        val resolver = context.contentResolver
        val raw = try {
            Settings.Global.getString(resolver, "device_name")
        } catch (_: Exception) {
            null
        } ?: try {
            Settings.Secure.getString(resolver, "bluetooth_name")
        } catch (_: Exception) {
            null
        }
        return raw?.let { DeviceHelper.filterInvalidCharactersFromDeviceNameAndLimitLength(it) }?.takeIf { it.isNotBlank() }
    }

    /**
     * The name to use when the user hasn't typed one, or null to carry on with the stored or looked-up name.
     * A stored name that Soduto picked itself (looked up, not typed) is replaced too, once, so phones that
     * already took the marketing name get the right one.
     */
    fun resolve(context: Context, preferences: SharedPreferences, nameKey: String, fetchedKey: String): String? {
        if (!preferences.getBoolean(KEY_MIGRATED, false)) {
            preferences.edit {
                putBoolean(KEY_MIGRATED, true)
                // An earlier version stored the looked-up name without saying so
                if (preferences.contains(nameKey) && preferences.getBoolean(fetchedKey, false)) putBoolean(KEY_AUTO, true)
            }
        }
        val system = systemName(context) ?: return null
        if (preferences.contains(nameKey) && !preferences.getBoolean(KEY_AUTO, false)) return null
        if (preferences.getString(nameKey, null) != system) {
            preferences.edit {
                putString(nameKey, system)
                putBoolean(KEY_AUTO, true)
            }
        }
        return system
    }

    /** A name Soduto looked up itself, which Android's own name may still replace */
    fun markAuto(context: Context, auto: Boolean) {
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit { putBoolean(KEY_AUTO, auto) }
    }
}
