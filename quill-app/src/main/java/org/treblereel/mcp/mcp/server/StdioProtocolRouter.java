package org.treblereel.mcp.mcp.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Consumer;
import org.treblereel.mcp.diagnostics.QuillLog;

/**
 * Splits one stdio stream between the two MCP protocol eras. A request whose {@code params._meta}
 * names a protocol version ({@code io.modelcontextprotocol/protocolVersion}, MCP 2026-07-28 and
 * later) goes to the modern server; everything else, from initialize on, to the legacy one. A
 * cancellation follows the request it names. Both servers write whole lines to the shared output,
 * one line at a time.
 */
final class StdioProtocolRouter {
    static final String PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion";

    enum Route {
        LEGACY,
        MODERN
    }

    private final InputStream input;
    private final OutputStream output;
    private final ObjectMapper json;
    private final Object writeLock = new Object();
    private final Set<String> modernIds = ConcurrentHashMap.newKeySet();
    private final LineQueue legacyInput = new LineQueue();
    private final LineQueue modernInput = new LineQueue();
    private volatile Consumer<String> modernIncoming = line -> {};
    private volatile Consumer<String> modernOutgoing = line -> {};

    StdioProtocolRouter(InputStream input, OutputStream output, ObjectMapper json) {
        this.input = input;
        this.output = output;
        this.json = json;
    }

    /** Lines read for, and written by, the modern server; the legacy session records its own. */
    void observeModern(Consumer<String> incoming, Consumer<String> outgoing) {
        this.modernIncoming = incoming;
        this.modernOutgoing = outgoing;
    }

    InputStream legacyInput() {
        return legacyInput;
    }

    InputStream modernInput() {
        return modernInput;
    }

    OutputStream legacyOutput() {
        return new LineOutput(line -> {});
    }

    OutputStream modernOutput() {
        return new LineOutput(
                line -> {
                    answered(line);
                    modernOutgoing.accept(line);
                });
    }

    /** Reads until EOF, then ends both queues so each server sees the end of its input. */
    void start() {
        Thread reader = new Thread(this::pump, "quill-mcp-stdio-router");
        reader.setDaemon(true);
        reader.start();
    }

    private void pump() {
        try (var lines = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) {
                if (line.isBlank()) continue;
                Route route = route(line);
                if (route == Route.MODERN) modernIncoming.accept(line);
                (route == Route.MODERN ? modernInput : legacyInput).offer(line);
            }
        } catch (IOException closed) {
            QuillLog.debug("stdio input ended: " + closed.getMessage());
        } finally {
            legacyInput.end();
            modernInput.end();
        }
    }

    Route route(String line) {
        JsonNode message;
        try {
            message = json.readTree(line);
        } catch (IOException | RuntimeException unreadable) {
            return Route.LEGACY;
        }
        if (message == null || !message.isObject() || !message.path("method").isTextual())
            return Route.LEGACY;
        JsonNode params = message.path("params");
        if ("notifications/cancelled".equals(message.path("method").asText())) {
            JsonNode requestId = params.path("requestId");
            // The SDK answers nothing for a cancelled request, so the cancel frees its id.
            return !requestId.isMissingNode() && modernIds.remove(requestId.toString())
                    ? Route.MODERN
                    : Route.LEGACY;
        }
        if (!params.path("_meta").has(PROTOCOL_VERSION)) return Route.LEGACY;
        if (message.has("id")) modernIds.add(message.get("id").toString());
        return Route.MODERN;
    }

    /** A response the modern server wrote: its id can no longer be cancelled. */
    void answered(String line) {
        try {
            JsonNode message = json.readTree(line);
            if (message != null && message.has("id") && !message.has("method"))
                modernIds.remove(message.get("id").toString());
        } catch (IOException | RuntimeException unreadable) {
            QuillLog.swallowed(unreadable);
        }
    }

    /** Buffers one writer's bytes and writes each complete line under the shared lock. */
    private final class LineOutput extends OutputStream {
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private final Consumer<String> written;

        LineOutput(Consumer<String> written) {
            this.written = written;
        }

        @Override
        public synchronized void write(int b) throws IOException {
            pending.write(b);
            if (b == '\n') emit();
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
            int start = offset;
            for (int i = offset; i < offset + length; i++) {
                if (bytes[i] != '\n') continue;
                pending.write(bytes, start, i + 1 - start);
                emit();
                start = i + 1;
            }
            pending.write(bytes, start, offset + length - start);
        }

        private void emit() throws IOException {
            byte[] line = pending.toByteArray();
            pending.reset();
            synchronized (writeLock) {
                output.write(line);
                output.flush();
            }
            written.accept(new String(line, StandardCharsets.UTF_8).strip());
        }

        @Override
        public void flush() {
            // Lines are flushed as they complete; a partial line waits for its newline.
        }

        @Override
        public void close() {
            // The shared output belongs to the process; its owner closes it.
        }
    }

    /**
     * Lines handed to one server's transport. Unlike a pipe it does not tie the stream to the
     * thread that last read it, so a transport may read from any thread.
     */
    private static final class LineQueue extends InputStream {
        private static final byte[] END = new byte[0];
        private final BlockingQueue<byte[]> lines = new LinkedBlockingQueue<>();
        private byte[] current;
        private int position;

        void offer(String line) {
            lines.add((line + "\n").getBytes(StandardCharsets.UTF_8));
        }

        void end() {
            lines.add(END);
        }

        private boolean fill() throws IOException {
            while (current == null || position == current.length) {
                if (current == END) return false;
                try {
                    current = lines.take();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new java.io.InterruptedIOException("stdio read interrupted");
                }
                position = 0;
                if (current == END) {
                    lines.add(END);
                    return false;
                }
            }
            return true;
        }

        @Override
        public synchronized int read() throws IOException {
            return fill() ? current[position++] & 0xff : -1;
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (!fill()) return -1;
            int count = Math.min(length, current.length - position);
            System.arraycopy(current, position, buffer, offset, count);
            position += count;
            return count;
        }

        @Override
        public synchronized int available() {
            return current == null || current == END ? 0 : current.length - position;
        }
    }
}
