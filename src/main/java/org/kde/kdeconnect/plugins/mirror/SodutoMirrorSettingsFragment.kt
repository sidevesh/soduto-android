/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.mirror

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.core.net.toUri
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import org.kde.kdeconnect.plugins.clipboard.SodutoShizuku
import org.kde.kdeconnect.ui.PluginSettingsFragment
import org.kde.kdeconnect_tp.R
import rikka.shizuku.Shizuku

/**
 * Phone Mirroring settings: the one thing to set up is Shizuku, so this is its status and the
 * tap that takes the next step (get it, start it, allow Soduto in it).
 */
class SodutoMirrorSettingsFragment : PluginSettingsFragment() {

    private var statusPreference: Preference? = null

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == SodutoShizuku.PERMISSION_REQUEST_CODE) {
            activity?.runOnUiThread { updateStatus() }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)
        statusPreference = preferenceScreen.findPreference(getString(R.string.mirror_preference_key_status))
        findPreference<SwitchPreference>(getString(R.string.mirror_preference_key_badge))?.apply {
            isChecked = SodutoMirrorIndicator.isBadgeEnabled(requireContext())
            setOnPreferenceChangeListener { _, newValue ->
                val on = newValue == true
                SodutoMirrorIndicator.setBadgeEnabled(requireContext(), on)
                if (on && !Settings.canDrawOverlays(requireContext())) {
                    // The badge is drawn over other apps: Android wants the user to allow that on its own screen
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${requireContext().packageName}".toUri()))
                    } catch (_: Exception) {
                    }
                }
                true
            }
        }
        statusPreference?.setOnPreferenceClickListener {
            onStatusClicked()
            true
        }
    }

    override fun onStart() {
        super.onStart()
        try {
            Shizuku.addRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }
    }

    override fun onStop() {
        try {
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        } catch (_: Throwable) {
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val context = context ?: return
        statusPreference?.setSummary(
            when {
                !SodutoShizuku.isBinderAlive() ->
                    if (SodutoShizuku.isInstalled(context)) R.string.mirror_status_not_running
                    else R.string.mirror_status_not_installed
                SodutoShizuku.isUnsupported() -> R.string.clipboard_shizuku_status_unsupported
                !SodutoShizuku.hasPermission() -> R.string.mirror_status_needs_permission
                else -> R.string.mirror_status_ready
            }
        )
    }

    private fun onStatusClicked() {
        val context = requireContext()
        when {
            !SodutoShizuku.isBinderAlive() -> {
                val intent = context.packageManager.getLaunchIntentForPackage(SodutoShizuku.PACKAGE_NAME)
                    ?: Intent(Intent.ACTION_VIEW, SodutoShizuku.DOWNLOAD_URL.toUri())
                try {
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }
            SodutoShizuku.isUnsupported() -> Unit
            !SodutoShizuku.hasPermission() -> {
                if (SodutoShizuku.isPermissionPermanentlyDenied()) {
                    Toast.makeText(context, R.string.clipboard_shizuku_permission_denied, Toast.LENGTH_LONG).show()
                    context.packageManager.getLaunchIntentForPackage(SodutoShizuku.PACKAGE_NAME)?.let {
                        try {
                            startActivity(it)
                        } catch (_: Exception) {
                        }
                    }
                } else {
                    SodutoShizuku.requestPermission()
                }
            }
            else -> updateStatus()
        }
    }

    companion object {
        fun newInstance(pluginKey: String, deviceId: String, layout: Int): SodutoMirrorSettingsFragment {
            return SodutoMirrorSettingsFragment().apply {
                setArguments(pluginKey, deviceId, layout)
            }
        }
    }
}
