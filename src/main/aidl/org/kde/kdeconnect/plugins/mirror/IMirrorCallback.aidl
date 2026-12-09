package org.kde.kdeconnect.plugins.mirror;

/** What the Shizuku-side helper reports about a running scrcpy server. */
interface IMirrorCallback {
    // A piece of the video socket, exactly as scrcpy's server wrote it (device name, codec id,
    // session and frame headers, frame data)
    void onVideo(in byte[] data);

    // A piece of the control socket the server writes back (clipboard messages)
    void onDeviceMessage(in byte[] data);

    // The server stopped, or never got going. `log` holds the last lines it printed.
    void onEnded(int exitCode, String log);
}
