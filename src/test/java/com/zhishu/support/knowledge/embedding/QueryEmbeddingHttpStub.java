package com.zhishu.support.knowledge.embedding;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Actual loopback HTTPS, with generated test-only trust material and input-dependent vectors. */
public final class QueryEmbeddingHttpStub implements AutoCloseable {
    private final ObjectMapper json = new ObjectMapper();
    private final HttpsServer server;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(8, 8, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), r -> { var thread = new Thread(r, "query-cache-test-model"); thread.setDaemon(true); return thread; });
    private final SSLContext ssl;
    private final AtomicInteger received = new AtomicInteger();
    private final AtomicInteger completed = new AtomicInteger();
    private final AtomicInteger disconnected = new AtomicInteger();
    private volatile Duration delay = Duration.ofMillis(2);
    private volatile int status = 200;
    private volatile CountDownLatch entered;
    private volatile CountDownLatch release;

    public QueryEmbeddingHttpStub() {
        try {
            Path directory = Files.createTempDirectory(Path.of("target"), "query-cache-tls-");
            Path store = directory.resolve("test.p12");
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "loopback", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                    "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-storetype", "PKCS12",
                    "-keystore", store.toString(), "-storepass", "synthetic-test-only", "-keypass", "synthetic-test-only")
                    .redirectErrorStream(true).redirectOutput(directory.resolve("keytool.log").toFile()).start();
            if (!process.waitFor(20, TimeUnit.SECONDS) || process.exitValue() != 0) {
                process.destroyForcibly();
                throw new IllegalStateException("Cannot create loopback test TLS fixture");
            }
            var keys = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(store)) { keys.load(input, "synthetic-test-only".toCharArray()); }
            var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            km.init(keys, "synthetic-test-only".toCharArray());
            var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tm.init(keys);
            ssl = SSLContext.getInstance("TLS");
            ssl.init(km.getKeyManagers(), tm.getTrustManagers(), null);
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            server.setHttpsConfigurator(new HttpsConfigurator(ssl));
            server.setExecutor(workers);
            server.createContext("/v1/embeddings", exchange -> {
                received.incrementAndGet();
                try {
                    var body = json.readTree(exchange.getRequestBody().readNBytes(100_000));
                    var activeEntered = entered;
                    var activeRelease = release;
                    if (activeEntered != null) activeEntered.countDown();
                    if (activeRelease != null && !activeRelease.await(10, TimeUnit.SECONDS)) {
                        throw new IOException("Test fixture pause exceeded watchdog");
                    }
                    Thread.sleep(delay.toMillis());
                    var data = new ArrayList<Map<String, Object>>();
                    for (int i = 0; i < body.path("input").size(); i++) {
                        data.add(Map.of("index", i, "embedding", vector(body.path("input").get(i).asString())));
                    }
                    byte[] response = json.writeValueAsBytes(Map.of("model", body.path("model").asString(), "data", data));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(status, response.length);
                    exchange.getResponseBody().write(response);
                    exchange.getResponseBody().flush();
                    completed.incrementAndGet();
                } catch (IOException e) {
                    disconnected.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.start();
        } catch (Exception e) {
            workers.shutdownNow();
            throw new IllegalStateException("Cannot start isolated model fixture", e);
        }
    }

    public URI endpoint() { return URI.create("https://localhost:" + server.getAddress().getPort() + "/v1/embeddings"); }
    public HttpClient httpClient() { return HttpClient.newBuilder().sslContext(ssl).connectTimeout(Duration.ofSeconds(2)).build(); }
    public KnowledgeEmbeddingClient client(KnowledgeEmbeddingProperties model) {
        return new HttpKnowledgeEmbeddingClient(model, new ObjectMapper(), httpClient());
    }
    public KnowledgeEmbeddingClient client(KnowledgeEmbeddingProperties model, CustomerVectorMetrics metrics) {
        return new HttpKnowledgeEmbeddingClient(model, new ObjectMapper(), httpClient(), metrics);
    }
    public int received() { return received.get(); }
    public int completed() { return completed.get(); }
    public int disconnected() { return disconnected.get(); }
    public void delay(Duration value) { delay = value; }
    public void status(int value) { status = value; }
    public void pause(CountDownLatch entered, CountDownLatch release) { this.entered = entered; this.release = release; }
    public void resetBehavior() { delay = Duration.ofMillis(2); status = 200; entered = null; release = null; }

    public static float[] vector(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            var vector = new float[2048];
            for (int i = 0; i < vector.length; i++) vector[i] = (digest[i % digest.length] + 128 + 1) / 256f;
            return vector;
        } catch (Exception impossible) { throw new AssertionError(impossible); }
    }

    public static String literal(String text) {
        var values = vector(text);
        var result = new StringBuilder("[");
        for (int i = 0; i < values.length; i++) { if (i > 0) result.append(','); result.append(values[i]); }
        return result.append(']').toString();
    }

    @Override public void close() { server.stop(0); workers.shutdownNow(); }
}
