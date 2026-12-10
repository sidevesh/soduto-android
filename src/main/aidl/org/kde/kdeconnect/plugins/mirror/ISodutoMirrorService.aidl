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

    // Starts a server with these key=value options. Its video, audio and control sockets are relayed to
    // the callback. Returns the session id (more than 0), or 0 when it couldn't be started. Several servers
    // can run at once, one per mirroring window.
    int start(String version, in String[] options, IMirrorCallback callback) = 2;

    // A scrcpy control message to hand to a session's server (input, clipboard, app start, resize...)
    oneway void sendControl(int id, in byte[] message) = 3;

    // Stops one session's server and closes its sockets
    void stop(int id) = 4;

    // How many bytes the server file written earlier has (0 if none), to skip writing it again
    long serverSize() = 5;
}
