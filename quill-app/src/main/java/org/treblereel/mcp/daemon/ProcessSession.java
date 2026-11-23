package org.treblereel.mcp.daemon;

/**
 * The daemon's own session. A process started by a client session belongs to that session's process
 * group, and a signal to the group would end it with its starter; the daemon serves other sessions
 * too, so it leaves: {@code setsid(2)} makes it the leader of a new session and group.
 */
final class ProcessSession {
    private ProcessSession() {}

    /**
     * Makes this process the leader of a new session. False where libc cannot be called (Windows,
     * or no native access): the daemon then stays in its starter's group.
     */
    static boolean leave() {
        try {
            // The plain function call: no library interface, so no proxy for the native image.
            return com.sun.jna.NativeLibrary.getInstance("c")
                            .getFunction("setsid")
                            .invokeInt(new Object[0])
                    != -1;
        } catch (Throwable unavailable) {
            return false;
        }
    }
}
