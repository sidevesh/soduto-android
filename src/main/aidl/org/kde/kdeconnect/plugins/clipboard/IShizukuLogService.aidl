package org.kde.kdeconnect.plugins.clipboard;

import org.kde.kdeconnect.plugins.clipboard.IClipboardDeniedCallback;

/** Runs in Shizuku's shell process: watches the system log on our behalf without the log-access prompt. */
interface IShizukuLogService {
    // Reserved by Shizuku: called when the service is asked to quit
    void destroy() = 16777114;

    void startWatching(String packageName, IClipboardDeniedCallback callback) = 1;

    void stopWatching() = 2;

    // Lets the app start its invisible clipboard activity from the background (appops, no kill)
    boolean grantOverlay(String packageName) = 3;
}
