package org.kde.kdeconnect.plugins.clipboard;

import org.kde.kdeconnect.plugins.clipboard.IClipboardCallback;

/**
 * Runs in Shizuku's shell process, which Android lets read the clipboard in the background and
 * read the system log, neither of which our app may do.
 */
interface IShizukuLogService {
    // Reserved by Shizuku: called when the service is asked to quit
    void destroy() = 16777114;

    // Log-watching mode: report whenever Android denied us a background clipboard read
    void startWatching(String packageName, IClipboardCallback callback) = 1;

    void stopWatching() = 2;

    // Lets the app start its invisible clipboard activity from the background (appops, no kill)
    boolean grantOverlay(String packageName) = 3;

    // Direct mode: listen to the clipboard and hand over every new clip.
    // Returns false when this Android version's clipboard service isn't usable this way.
    boolean startClipboardListener(IClipboardCallback callback) = 4;

    void stopClipboardListener() = 5;
}
