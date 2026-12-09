package de.tubyoub.velocitypteropower.scaling;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Read-only C04 wire client. No method can authorize or perform a transfer. */
public final class ShadowClient {
    private static final int MAX = 1024;
    private static final Pattern RESPONSE = Pattern.compile(
        "\\{\"version\":1,\"mode\":\"shadow\",\"status\":\"([A-Z_]+)\",\"server_id\":(null|\"([a-z][a-z0-9_-]{0,63})\")\\}");
    public enum Status {
        EXISTING, WAIT_EXISTING, WAIT_RESERVATION, WOULD_ASSIGN,
        NO_CANDIDATE, UNAVAILABLE, BAD_REQUEST, DENIED
    }
    public record Result(Status status, String serverId) {}
    private final Path path;
    private final long timeoutNanos;

    public ShadowClient(Path path, int timeoutMs) {
        if (!path.isAbsolute() || timeoutMs < 100 || timeoutMs > 3000)
            throw new IllegalArgumentException("invalid socket or deadline");
        this.path = path;
        this.timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    }

    static Result parse(String text) throws IOException {
        var match = RESPONSE.matcher(text);
        if (!match.matches()) throw new IOException("invalid shadow response");
        try {
            Status status = Status.valueOf(match.group(1));
            String server = match.group(3);
            boolean needsServer = switch (status) {
                case EXISTING, WAIT_EXISTING, WAIT_RESERVATION, WOULD_ASSIGN -> true;
                default -> false;
            };
            if (needsServer != (server != null)) throw new IOException("inconsistent response");
            return new Result(status, server);
        } catch (IllegalArgumentException ex) {
            throw new IOException("unknown status");
        }
    }

    private static void await(Selector selector, SelectionKey key, int op, long deadline)
            throws IOException {
        key.interestOps(op);
        for (;;) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("interrupted");
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw new IOException("deadline");
            selector.selectedKeys().clear();
            if (selector.select(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining))) > 0)
                return;
        }
    }

    private static void checkDeadline(long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted() || deadline - System.nanoTime() <= 0)
            throw new IOException("deadline or interrupted");
    }

    public Result preview(UUID player) throws IOException {
        if (player == null || player.equals(new UUID(0, 0))) throw new IOException("invalid UUID");
        return parse(exchange("{\"version\":1,\"op\":\"preview\",\"player_uuid\":\"" + player + "\"}\n"));
    }

    String exchange(String requestText) throws IOException {
        long deadline = System.nanoTime() + timeoutNanos;
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
             var selector = Selector.open()) {
            channel.configureBlocking(false);
            var key = channel.register(selector, 0);
            if (!channel.connect(UnixDomainSocketAddress.of(path))) {
                while (!channel.finishConnect()) await(selector, key, SelectionKey.OP_CONNECT, deadline);
            }
            var request = ByteBuffer.wrap(requestText.getBytes(StandardCharsets.US_ASCII));
            while (request.hasRemaining()) {
                checkDeadline(deadline);
                if (channel.write(request) == 0) await(selector, key, SelectionKey.OP_WRITE, deadline);
            }
            var response = ByteBuffer.allocate(MAX);
            int newline = -1;
            // Server closes the one-request connection. Reject trailing bytes even if fragmented.
            while (true) {
                checkDeadline(deadline);
                if (!response.hasRemaining()) throw new IOException("response too large");
                int start = response.position();
                int n = channel.read(response);
                if (n < 0) break;
                if (n == 0) {
                    await(selector, key, SelectionKey.OP_READ, deadline);
                    continue;
                }
                for (int i = start; i < response.position(); i++) {
                    int b = response.get(i) & 255;
                    if (newline >= 0) throw new IOException("trailing response");
                    if (b == 10) newline = i;
                    else if (b < 32 || b > 126) throw new IOException("non-ASCII response");
                }
            }
            if (newline < 0) throw new IOException("incomplete response");
            return new String(response.array(), 0, newline, StandardCharsets.US_ASCII);
        }
    }
}
