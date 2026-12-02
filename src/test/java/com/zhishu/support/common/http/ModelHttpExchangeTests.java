package com.zhishu.support.common.http;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class ModelHttpExchangeTests {

    @Test
    void acceptsExactly256KiBAndAbortsOversizedChunkedBodyBeforeEnd() throws Exception {
        // 每个汉字占 UTF-8 的 3 字节；总字符数远小于旧的 262144 字符后置检查。
        String exact = "中".repeat(87381) + "a";
        byte[] bytes = exact.getBytes(StandardCharsets.UTF_8);
        assertThat(bytes).hasSize(ModelHttpExchange.MAX_RESPONSE_BYTES);
        var releaseServer = new CountDownLatch(1);
        var serverFinished = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/exact", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0); // 分块发送，不设置 Content-Length
                exchange.getResponseBody().write(bytes);
            }
        });
        server.createContext("/overflow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                var output = exchange.getResponseBody();
                output.write(bytes);
                output.flush();
                output.write('b');
                output.flush();
                // 不发送终止块。只有客户端已经判定超限后，测试才会释放服务端。
                if (releaseServer.await(15, TimeUnit.SECONDS)) {
                    byte[] block = new byte[65536];
                    for (int i = 0; i < 512; i++) {
                        output.write(block);
                        output.flush();
                    }
                }
            } catch (IOException expected) {
                disconnected.countDown();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                serverFinished.countDown();
            }
        });
        server.start();
        try (var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
             var waiter = Executors.newSingleThreadExecutor()) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var ok = ModelHttpExchange.await(http, HttpRequest.newBuilder(URI.create(base + "/exact")).GET().build(),
                    Duration.ofSeconds(5));
            assertThat(ok.headers().firstValue("Content-Length")).isEmpty();
            assertThat(ok.headers().firstValue("Transfer-Encoding")).contains("chunked");
            assertThat(ok.body()).isEqualTo(exact);

            var response = waiter.submit(() -> ModelHttpExchange.await(http,
                    HttpRequest.newBuilder(URI.create(base + "/overflow")).GET().build(), Duration.ofSeconds(10)));
            try {
                assertThatExceptionOfType(ExecutionException.class).isThrownBy(() -> response.get(5, TimeUnit.SECONDS))
                        .withRootCauseInstanceOf(ModelHttpExchange.BodyTooLargeException.class);
                assertThat(serverFinished.getCount()).isEqualTo(1);
            } finally {
                releaseServer.countDown();
            }
            assertThat(disconnected.await(5, TimeUnit.SECONDS)).isTrue();
            System.out.println("WEEK7_BODY_CHUNKED boundary 262144 bytes accepted; 262145 bytes rejected as size error before EOF (not timeout); server observed disconnect");
        } finally {
            releaseServer.countDown();
            server.stop(0);
        }
    }

    @Test
    void realLoopbackConnectionIsCancelledDuringBodyRead() throws Exception {
        var bodyStarted = new CountDownLatch(1);
        var resumeWrites = new CountDownLatch(1);
        var disconnected = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/slow", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                try (var body = exchange.getResponseBody()) {
                    body.write('x');
                    body.flush();
                    bodyStarted.countDown();
                    if (resumeWrites.await(8, TimeUnit.SECONDS)) {
                        // 写到超过正常的 socket 缓冲区大小，以观察取消导致的对端断开。
                        byte[] block = new byte[65536];
                        for (int i = 0; i < 512; i++) {
                            body.write(block);
                            body.flush();
                        }
                    }
                }
            } catch (IOException expected) {
                disconnected.countDown();
            } catch (InterruptedException interruption) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try (var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            // 此处测试共享传输的真实连接取消；生产适配器仍只接受 HTTPS。
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/slow");
            var request = HttpRequest.newBuilder(uri).GET().build();
            assertThatExceptionOfType(TimeoutException.class)
                    .isThrownBy(() -> ModelHttpExchange.await(http, request, Duration.ofSeconds(2)));
            assertThat(bodyStarted.getCount()).isZero();
            resumeWrites.countDown();
            assertThat(disconnected.await(5, TimeUnit.SECONDS)).isTrue();
            System.out.println("WEEK7_GUARD_LOOPBACK real HTTP body started; deadline cancelled exchange; server observed disconnect");
        } finally {
            resumeWrites.countDown();
            server.stop(0);
        }
    }
}
