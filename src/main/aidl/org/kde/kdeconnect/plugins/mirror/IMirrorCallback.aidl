package org.kde.kdeconnect.plugins.mirror;

/** What the Shizuku-side helper reports about a running scrcpy server. */
interface IMirrorCallback {
    // A piece of the video socket, exactly as scrcpy's server wrote it (device name, codec id,
    // session and frame headers, frame data)
    void onVideo(in byte[] data);

    // A piece of the audio socket (when audio is on), exactly as scrcpy's server wrote it: the codec id,
    // then frame headers and raw 16-bit stereo PCM
    void onAudio(in byte[] data);

    // A piece of the control socket the server writes back (clipboard messages)
    void onDeviceMessage(in byte[] data);

    // Trouble the server reported while it keeps running (see SodutoMirrorRelay.RecentLog)
    void onNotice(String code);

    // The server stopped, or never got going. `log` holds the last lines it printed.
    void onEnded(int exitCode, String log);
}
