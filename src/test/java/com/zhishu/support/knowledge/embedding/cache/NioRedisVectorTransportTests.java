package com.zhishu.support.knowledge.embedding.cache;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NioRedisVectorTransportTests {
    @Test
    void authenticatesAndReadsOnlyTheBoundedRangeIncludingOversizeSentinel() throws Exception {
        byte[] payload = new byte[8269];
        payload[8192] = (byte) 0xff;
        var commands = new ArrayList<List<byte[]>>();
        try (var redis = new ScriptedRedis(socket -> {
            commands.add(readCommand(socket));
            reply(socket, "+OK\r\n");
            commands.add(readCommand(socket));
            reply(socket, "$" + payload.length + "\r\n");
            socket.getOutputStream().write(payload);
            reply(socket, "\r\n");
        })) {
            var transport = new NioRedisVectorTransport(properties(redis.port(), "", 500));
            assertThat(transport.getRange("synthetic-key", 8268, Duration.ofSeconds(1))).containsExactly(payload);
            redis.finish();
            assertThat(strings(commands.getFirst())).containsExactly("AUTH", "synthetic-password");
            assertThat(strings(commands.getLast())).containsExactly("GETRANGE", "synthetic-key", "0", "8268");
        }
    }

    @Test
    void writesBinaryWithAtomicSetPxAndOptionalAclUsername() throws Exception {
        byte[] payload = new byte[] {0, -1, '\r', '\n', 42};
        var commands = new ArrayList<List<byte[]>>();
        try (var redis = new ScriptedRedis(socket -> {
            commands.add(readCommand(socket));
            reply(socket, "+OK\r\n");
            commands.add(readCommand(socket));
            reply(socket, "+OK\r\n");
        })) {
            var transport = new NioRedisVectorTransport(properties(redis.port(), "cache-user", 500));
            transport.set("synthetic-key", payload, 12345, Duration.ofSeconds(1));
            redis.finish();
            assertThat(strings(commands.getFirst())).containsExactly("AUTH", "cache-user", "synthetic-password");
            var set = commands.getLast();
            assertThat(set).hasSize(5);
            assertThat(strings(set.subList(0, 2))).containsExactly("SET", "synthetic-key");
            assertThat(set.get(2)).containsExactly(payload);
            assertThat(strings(set.subList(3, 5))).containsExactly("PX", "12345");
        }
    }

    @Test
    void rejectsUntrustedBulkLengthBeforeWaitingForOrAllocatingBody() throws Exception {
        try (var redis = new ScriptedRedis(socket -> {
            readCommand(socket);
            reply(socket, "+OK\r\n");
            readCommand(socket);
            reply(socket, "$2147483647\r\n");
            assertThat(socket.getInputStream().read()).isEqualTo(-1);
        })) {
            var transport = new NioRedisVectorTransport(properties(redis.port(), "", 500));
            assertThatThrownBy(() -> transport.getRange("synthetic-key", 8268, Duration.ofSeconds(1)))
                    .isInstanceOf(IOException.class).hasMessage("Invalid query cache Redis reply");
            redis.finish();
        }
    }

    @Test
    void authenticationAndGetShareOneOperationDeadline() throws Exception {
        try (var redis = new ScriptedRedis(socket -> {
            readCommand(socket);
            Thread.sleep(80);
            reply(socket, "+OK\r\n");
            readCommand(socket);
            // Each individual wait fits commandTimeout, but the sum exceeds the original 200ms.
            Thread.sleep(150);
            try { reply(socket, "$1\r\nx\r\n"); } catch (IOException expectedClosed) { /* request has ended */ }
        })) {
            var transport = new NioRedisVectorTransport(properties(redis.port(), "", 500));
            assertThatThrownBy(() -> transport.getRange("synthetic-key", 8268, Duration.ofMillis(200)))
                    .isInstanceOf(IOException.class).hasMessage("Query cache wait budget exhausted");
            redis.finish();
        }
    }

    @Test
    void setAuthenticationAndWriteShareOneOperationDeadline() throws Exception {
        try (var redis = new ScriptedRedis(socket -> {
            readCommand(socket);
            Thread.sleep(80);
            reply(socket, "+OK\r\n");
            readCommand(socket);
            Thread.sleep(150);
            try { reply(socket, "+OK\r\n"); } catch (IOException expectedClosed) { /* request has ended */ }
        })) {
            var transport = new NioRedisVectorTransport(properties(redis.port(), "", 500));
            assertThatThrownBy(() -> transport.set("synthetic-key", new byte[] {1}, 1000, Duration.ofMillis(200)))
                    .isInstanceOf(IOException.class).hasMessage("Query cache wait budget exhausted");
            redis.finish();
        }
    }

    @Test
    void perCommandWaitIsBoundedWithinLargerOperationAndClosesSocket() throws Exception {
        var observedClose = new AtomicBoolean();
        try (var redis = new ScriptedRedis(socket -> {
            readCommand(socket);
            reply(socket, "+OK\r\n");
            readCommand(socket);
            observedClose.set(socket.getInputStream().read() == -1);
        })) {
            var transport = new NioRedisVectorTransport(properties(redis.port(), "", 100));
            long started = System.nanoTime();
            assertThatThrownBy(() -> transport.getRange("synthetic-key", 8268, Duration.ofSeconds(1)))
                    .isInstanceOf(IOException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(700));
            redis.finish();
            assertThat(observedClose).isTrue();
        }
    }

    @Test
    void interruptionWakesSelectorClosesSocketAndKeepsTheFlag() throws Exception {
        var waiting = new CountDownLatch(1);
        var observedClose = new AtomicBoolean();
        var interruptedFlag = new AtomicBoolean();
        var finished = new CountDownLatch(1);
        try (var redis = new ScriptedRedis(socket -> {
            readCommand(socket);
            reply(socket, "+OK\r\n");
            readCommand(socket);
            waiting.countDown();
            observedClose.set(socket.getInputStream().read() == -1);
        })) {
            var transport = new NioRedisVectorTransport(properties(redis.port(), "", 1000));
            Thread client = Thread.ofVirtual().start(() -> {
                try {
                    transport.getRange("synthetic-key", 8268, Duration.ofSeconds(1));
                } catch (IOException expected) {
                    interruptedFlag.set(Thread.currentThread().isInterrupted());
                } finally {
                    finished.countDown();
                }
            });
            assertThat(waiting.await(1, TimeUnit.SECONDS)).isTrue();
            client.interrupt();
            assertThat(finished.await(1, TimeUnit.SECONDS)).isTrue();
            redis.finish();
            assertThat(interruptedFlag).isTrue();
            assertThat(observedClose).isTrue();
        }
    }

    @Test
    void authenticationErrorDoesNotRetainRedisResponseOrCredentials() throws Exception {
        try (var redis = new ScriptedRedis(socket -> {
            readCommand(socket);
            reply(socket, "-WRONGPASS synthetic-private-error\r\n");
        })) {
            var transport = new NioRedisVectorTransport(properties(redis.port(), "", 500));
            assertThatThrownBy(() -> transport.getRange("synthetic-key", 8268, Duration.ofSeconds(1)))
                    .isInstanceOf(IOException.class).hasMessage("Invalid query cache Redis reply")
                    .hasMessageNotContaining("synthetic-private-error").hasMessageNotContaining("synthetic-password").hasNoCause();
            redis.finish();
        }
    }

    @Test
    void connectionRefusedIsBoundedAndDoesNotRequireRedisAtConstruction() throws Exception {
        int closedPort;
        try (var listener = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            closedPort = listener.getLocalPort();
        }
        var transport = new NioRedisVectorTransport(properties(closedPort, "", 100));
        long started = System.nanoTime();
        assertThatThrownBy(() -> transport.getRange("synthetic-key", 8268, Duration.ofMillis(150)))
                .isInstanceOf(IOException.class);
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));
    }

    @Test
    void alreadyInterruptedOperationNeverConnectsAndKeepsTheFlag() throws Exception {
        try (var listener = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            var transport = new NioRedisVectorTransport(properties(listener.getLocalPort(), "", 100));
            Thread.currentThread().interrupt();
            try {
                assertThatThrownBy(() -> transport.getRange("synthetic-key", 8268, Duration.ofMillis(150)))
                        .isInstanceOf(java.io.InterruptedIOException.class);
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
            } finally {
                Thread.interrupted();
            }
            listener.setSoTimeout(50);
            assertThatThrownBy(listener::accept).isInstanceOf(java.net.SocketTimeoutException.class);
        }
    }

    private static QueryVectorCacheProperties properties(int port, String username, long commandMillis) {
        return new QueryVectorCacheProperties(true, "test", "stub", "127.0.0.1", port, username, "synthetic-password",
                "synthetic-independent-hmac-secret-32-bytes", "1", "rules", Duration.ofHours(24),
                Duration.ofSeconds(1), Duration.ofMillis(commandMillis), Duration.ofSeconds(1));
    }

    private static List<String> strings(List<byte[]> values) {
        return values.stream().map(value -> new String(value, StandardCharsets.UTF_8)).toList();
    }

    private static List<byte[]> readCommand(Socket socket) throws IOException {
        var input = socket.getInputStream();
        String header = line(input);
        if (!header.startsWith("*")) throw new IOException("Expected array");
        int fields = Integer.parseInt(header.substring(1));
        var result = new ArrayList<byte[]>(fields);
        for (int i = 0; i < fields; i++) {
            int size = Integer.parseInt(line(input).substring(1));
            byte[] field = input.readNBytes(size);
            if (field.length != size || input.read() != '\r' || input.read() != '\n') throw new IOException("Truncated command");
            result.add(field);
        }
        return result;
    }

    private static String line(InputStream input) throws IOException {
        var out = new ByteArrayOutputStream();
        while (out.size() < 100) {
            int next = input.read();
            if (next < 0) throw new IOException("EOF");
            if (next == '\r') {
                if (input.read() != '\n') throw new IOException("Bad line");
                return out.toString(StandardCharsets.UTF_8);
            }
            out.write(next);
        }
        throw new IOException("Long line");
    }

    private static void reply(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    @FunctionalInterface
    private interface Script { void run(Socket socket) throws Exception; }

    private static final class ScriptedRedis implements AutoCloseable {
        private final ServerSocket server;
        private final Thread worker;
        private final AtomicReference<Throwable> error = new AtomicReference<>();
        private final AtomicReference<Socket> client = new AtomicReference<>();

        ScriptedRedis(Script script) throws IOException {
            server = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
            worker = Thread.ofVirtual().start(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(2000);
                    socket.setTcpNoDelay(true);
                    client.set(socket);
                    script.run(socket);
                } catch (Throwable failure) {
                    error.set(failure);
                }
            });
        }

        int port() { return server.getLocalPort(); }

        void finish() throws Exception {
            worker.join(2500);
            assertThat(worker.isAlive()).isFalse();
            assertThat(error.get()).isNull();
        }

        public void close() throws Exception {
            server.close();
            Socket socket = client.get();
            if (socket != null) socket.close();
            worker.interrupt();
            worker.join(1000);
        }
    }
}
