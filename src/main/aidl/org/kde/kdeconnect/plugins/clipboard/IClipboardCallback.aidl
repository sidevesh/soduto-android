package org.kde.kdeconnect.plugins.clipboard;

import android.content.ClipData;

/** Calls from the Shizuku helper back into the app. */
oneway interface IClipboardCallback {
    /** Android denied this app a background clipboard read (log-watching mode). */
    void onDenied();

    /** The clipboard changed and the helper read it directly (direct mode). */
    void onClip(in ClipData clip);
}
