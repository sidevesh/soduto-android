/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.clipboard

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.core.net.toUri
import androidx.preference.Preference
import androidx.preference.SwitchPreference
import org.kde.kdeconnect.ui.PluginSettingsFragment
import org.kde.kdeconnect_tp.R
import rikka.shizuku.Shizuku

/**
 * Clipboard plugin settings plus the app-wide Shizuku option for automatic sync.
 * The preferences are declared in clipboardplugin_preferences.xml but kept out of the plugin's
 * per-device preferences, because which source reads the clipboard is not a per-device choice.
 */
class SodutoClipboardSettingsFragment : PluginSettingsFragment() {

    private var shizukuSwitch: SwitchPreference? = null
    private var logsSwitch: SwitchPreference? = null
    private var statusPreference: Preference? = null

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == SodutoShizuku.PERMISSION_REQUEST_CODE) {
            SodutoClipboardWatcher.refresh()
            activity?.runOnUiThread { updateStatus() }
        }
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        super.onCreatePreferences(savedInstanceState, rootKey)

        shizukuSwitch = preferenceScreen.findPreference(getString(R.string.clipboard_preference_key_shizuku))
        logsSwitch = preferenceScreen.findPreference(getString(R.string.clipboard_preference_key_logs))
        statusPreference = preferenceScreen.findPreference(getString(R.string.clipboard_preference_key_shizuku_status))

        shizukuSwitch?.apply {
            isChecked = SodutoShizuku.isEnabled(requireContext())
            setOnPreferenceChangeListener { _, newValue ->
                SodutoShizuku.setEnabled(requireContext(), newValue == true)
                logsSwitch?.isEnabled = newValue == true
                SodutoClipboardWatcher.refresh()
                updateStatus()
                true
            }
        }
        logsSwitch?.apply {
            isChecked = SodutoShizuku.prefersLogs(requireContext())
            isEnabled = SodutoShizuku.isEnabled(requireContext())
            setOnPreferenceChangeListener { _, newValue ->
                SodutoShizuku.setPrefersLogs(requireContext(), newValue == true)
                SodutoClipboardWatcher.refresh()
                updateStatus()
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
                    if (SodutoShizuku.isInstalled(context)) R.string.clipboard_shizuku_status_not_running
                    else R.string.clipboard_shizuku_status_not_installed
                SodutoShizuku.isUnsupported() -> R.string.clipboard_shizuku_status_unsupported
                !SodutoShizuku.hasPermission() -> R.string.clipboard_shizuku_status_needs_permission
                else -> when (SodutoClipboardWatcher.shizukuMode) {
                    SodutoShizukuSource.Mode.Direct -> R.string.clipboard_shizuku_status_ready_direct
                    SodutoShizukuSource.Mode.Logs -> R.string.clipboard_shizuku_status_ready_logs
                    null -> R.string.clipboard_shizuku_status_ready
                }
            }
        )
    }

    private fun onStatusClicked() {
        val context = requireContext()
        when {
            !SodutoShizuku.isBinderAlive() -> {
                // Open Shizuku so it can be started, or its download page when it isn't installed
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
        fun newInstance(pluginKey: String, deviceId: String, layout: Int): SodutoClipboardSettingsFragment {
            return SodutoClipboardSettingsFragment().apply {
                setArguments(pluginKey, deviceId, layout)
            }
        }
    }
}
