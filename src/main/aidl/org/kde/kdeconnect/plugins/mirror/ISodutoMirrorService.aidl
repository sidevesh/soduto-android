package org.kde.kdeconnect.plugins.mirror;

import org.kde.kdeconnect.plugins.mirror.IMirrorCallback;

/**
 * Runs in Shizuku's shell process: starts scrcpy's server there (it needs shell privileges to create
 * a virtual display and inject input into it) and carries its sockets to the app.
 */
interface ISodutoMirrorService {
    // Reserved by Shizuku: called when the service is asked to quit
    void destroy() = 16777114;

    // Writes the scrcpy server where the shell user can run it, one chunk at a time (a binder call
    // is limited to about 1 MB). Returns false when it couldn't be written.
    boolean writeServer(in byte[] chunk, boolean first, boolean last) = 1;

    // Starts the server with these key=value options. Its video and control sockets are relayed to
    // the callback. Returns false when it couldn't be started.
    boolean start(String version, in String[] options, IMirrorCallback callback) = 2;

    // A scrcpy control message to hand to the server (input, clipboard, app start, resize...)
    oneway void sendControl(in byte[] message) = 3;

    // Stops the server and closes everything
    void stop() = 4;
}
