package org.kde.kdeconnect.plugins.clipboard;

/** Called by the Shizuku helper whenever Android denied this app a background clipboard read. */
oneway interface IClipboardDeniedCallback {
    void onDenied();
}
