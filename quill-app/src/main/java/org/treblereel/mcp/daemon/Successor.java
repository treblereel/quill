package org.treblereel.mcp.daemon;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * A newer Quill build that replaced the running one's executable, to hand a session to. A process
 * keeps the code it started with, so after a rebuild an old session that lost its daemon must not
 * become the next one: it starts the installed build with its own arguments and relays to it.
 */
public final class Successor {

    private Successor() {}

    /**
     * Answers a session served by a freshly started {@code command} when {@code installed} names
     * another build than {@code running}; null while the running build is still installed, when
     * the installed one cannot be read, or when it cannot be started.
     */
    public static Supplier<DaemonProxy.StandaloneSession> of(
            DaemonKey running,
            Supplier<Optional<DaemonKey>> installed,
            Supplier<List<String>> command) {
        return () -> {
            Optional<DaemonKey> now = installed.get();
            if (now.isEmpty() || now.get().key16().equals(running.key16())) return null;
            List<String> line = command.get();
            if (line == null || line.isEmpty()) return null;
            try {
                Process process =
                        new ProcessBuilder(line)
                                .redirectError(ProcessBuilder.Redirect.INHERIT)
                                .start();
                System.err.println(
                        "[quill] A newer Quill build is installed; the session continues in it.");
                return new DaemonProxy.StandaloneSession() {
                    @Override
                    public OutputStream toServer() {
                        return process.getOutputStream();
                    }

                    @Override
                    public InputStream fromServer() {
                        return process.getInputStream();
                    }
                };
            } catch (IOException | RuntimeException unavailable) {
                return null;
            }
        };
    }
}
