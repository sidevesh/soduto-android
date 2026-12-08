/*
 * SPDX-FileCopyrightText: 2026 Sannidhya Roy <sannidhya@thenoton.com>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */

package org.kde.kdeconnect.plugins.lockreceiver

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import org.kde.kdeconnect.KdeConnect

class KdeConnectDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onEnabled(context: Context, intent: Intent) {
        // The lock receiver plugin needs the admin permission to load, so reload the plugins now
        KdeConnect.getInstance().reloadAllDevicePlugins()
    }

    companion object {
        fun getComponentName(context: Context): ComponentName =
            ComponentName(context, KdeConnectDeviceAdminReceiver::class.java)
    }
}
