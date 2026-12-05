package com.zhishu.support.knowledge.embedding.cache;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Small RESP2 client for precisely AUTH, GETRANGE and atomic SET PX. No DNS, pool, queue,
 * reconnect or background work. Nonblocking connect/read/write share an absolute deadline.
 * Plain TCP is intended for a private local network or a trusted local TLS tunnel.
 */
public final class NioRedisVectorTransport implements RedisVectorTransport {
    // Load native NIO providers while the optional component is constructed, before request budgets.
    // This opens local descriptors only: no Redis connection, DNS, authentication or readiness dependency.
    private static final boolean NATIVE_RUNTIME_INITIALIZED = initializeNativeRuntime();
    private final QueryVectorCacheProperties properties;
    private final InetSocketAddress address;

    public NioRedisVectorTransport(QueryVectorCacheProperties properties) {
        this.properties = properties;
        try {
            String[] parts = properties.redisHost().split("\\.");
            byte[] ip = new byte[4];
            for (int i = 0; i < ip.length; i++) ip[i] = (byte) Integer.parseInt(parts[i]);
            address = new InetSocketAddress(InetAddress.getByAddress(ip), properties.redisPort());
        } catch (IOException | RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid query cache Redis address");
        }
    }

    @Override
    public byte[] getRange(String key, int inclusiveLastByte, Duration budget) throws IOException {
        if (inclusiveLastByte < 0 || inclusiveLastByte > QueryVectorCodec.MAX_PAYLOAD_BYTES) throw protocol();
        try (var connection = new Connection(budget)) {
            connection.authenticate();
            connection.command("GETRANGE", key, "0", Integer.toString(inclusiveLastByte));
            return connection.bulk(inclusiveLastByte + 1);
        }
    }

    @Override
    public void set(String key, byte[] value, long ttlMillis, Duration budget) throws IOException {
        if (value == null || value.length > QueryVectorCodec.MAX_PAYLOAD_BYTES || ttlMillis < 1
                || ttlMillis > Duration.ofHours(24).toMillis()) throw protocol();
        try (var connection = new Connection(budget)) {
            connection.authenticate();
            connection.command(new byte[][] {utf8("SET"), utf8(key), value, utf8("PX"), utf8(Long.toString(ttlMillis))});
            connection.ok();
        }
    }

    private final class Connection implements AutoCloseable {
        private final long deadline;
        private long commandDeadline;
        private final SocketChannel channel;
        private final Selector selector;
        private final SelectionKey selection;
        private final ByteBuffer one = ByteBuffer.allocate(1);

        Connection(Duration budget) throws IOException {
            checkInterrupted();
            if (budget.isNegative() || budget.isZero()) throw timedOut();
            deadline = System.nanoTime() + budget.toNanos();
            commandDeadline = nextCommandDeadline();
            channel = SocketChannel.open();
            Selector openedSelector = null;
            try {
                channel.configureBlocking(false);
                channel.socket().setTcpNoDelay(true);
                openedSelector = Selector.open();
                selector = openedSelector;
                selection = channel.register(selector, 0);
                if (!channel.connect(address)) {
                    while (!channel.finishConnect()) ready(SelectionKey.OP_CONNECT);
                }
                checkDeadline();
            } catch (IOException | RuntimeException failure) {
                channel.close();
                if (openedSelector != null) openedSelector.close();
                throw failure;
            }
        }

        void authenticate() throws IOException {
            if (properties.redisUsername().isEmpty()) command("AUTH", properties.redisPassword());
            else command("AUTH", properties.redisUsername(), properties.redisPassword());
            ok();
        }

        void command(String... fields) throws IOException {
            byte[][] bytes = new byte[fields.length][];
            for (int i = 0; i < fields.length; i++) bytes[i] = utf8(fields[i]);
            command(bytes);
        }

        void command(byte[][] fields) throws IOException {
            commandDeadline = nextCommandDeadline();
            var bytes = new ByteArrayOutputStream();
            bytes.writeBytes(utf8("*" + fields.length + "\r\n"));
            for (byte[] field : fields) {
                bytes.writeBytes(utf8("$" + field.length + "\r\n"));
                bytes.writeBytes(field);
                bytes.writeBytes(utf8("\r\n"));
            }
            var buffer = ByteBuffer.wrap(bytes.toByteArray());
            while (buffer.hasRemaining()) {
                checkDeadline();
                if (channel.write(buffer) == 0) ready(SelectionKey.OP_WRITE);
            }
            checkDeadline();
        }

        void ok() throws IOException {
            if (!"+OK".equals(line())) throw protocol();
        }

        byte[] bulk(int maximum) throws IOException {
            String header = line();
            if (!header.startsWith("$")) throw protocol();
            final int size;
            try {
                size = Integer.parseInt(header.substring(1));
            } catch (NumberFormatException invalid) {
                throw protocol();
            }
            if (size == -1) return null;
            // Reject attacker-controlled lengths before allocation or body consumption.
            if (size < 0 || size > maximum) throw protocol();
            byte[] result = new byte[size];
            read(ByteBuffer.wrap(result));
            if (readByte() != '\r' || readByte() != '\n') throw protocol();
            checkDeadline();
            return size == 0 ? null : result;
        }

        String line() throws IOException {
            var result = new StringBuilder();
            for (int i = 0; i < 256; i++) {
                int next = readByte();
                if (next == '\r') {
                    if (readByte() != '\n') throw protocol();
                    return result.toString();
                }
                if (next < 32 || next > 126) throw protocol();
                result.append((char) next);
            }
            throw protocol();
        }

        int readByte() throws IOException {
            one.clear();
            read(one);
            return one.get(0) & 0xff;
        }

        void read(ByteBuffer buffer) throws IOException {
            while (buffer.hasRemaining()) {
                checkDeadline();
                int count = channel.read(buffer);
                if (count < 0) throw protocol();
                if (count == 0) ready(SelectionKey.OP_READ);
            }
        }

        void ready(int operation) throws IOException {
            checkDeadline();
            selection.interestOps(operation);
            long remaining = Math.min(deadline - System.nanoTime(), commandDeadline - System.nanoTime());
            if (remaining <= 0) throw timedOut();
            selector.select(Math.max(1L, Math.ceilDiv(remaining, 1_000_000L)));
            selector.selectedKeys().clear();
            checkDeadline();
        }

        long nextCommandDeadline() throws IOException {
            checkInterrupted();
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) throw timedOut();
            return System.nanoTime() + Math.min(remaining, properties.commandTimeout().toNanos());
        }

        void checkDeadline() throws IOException {
            checkInterrupted();
            long now = System.nanoTime();
            if (deadline - now <= 0 || commandDeadline - now <= 0) throw timedOut();
        }

        @Override
        public void close() throws IOException {
            try { channel.close(); } finally { selector.close(); }
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static boolean initializeNativeRuntime() {
        try (var channel = SocketChannel.open(); var selector = Selector.open()) {
            channel.configureBlocking(false);
            channel.register(selector, 0);
            selector.selectNow();
            return true;
        } catch (IOException | RuntimeException unavailable) {
            // Startup remains usable; a foreground operation will fail within its normal path.
            return false;
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Query cache operation interrupted");
    }

    private static IOException timedOut() {
        return new IOException("Query cache wait budget exhausted");
    }

    private static IOException protocol() {
        return new IOException("Invalid query cache Redis reply");
    }
}
