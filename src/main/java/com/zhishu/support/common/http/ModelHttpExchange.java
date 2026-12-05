package com.zhishu.support.common.http;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class ModelHttpExchange {
    // 含模型响应 JSON 包装在内的实际字节数；适用于分块正文，不依赖 Content-Length。
    static final int MAX_RESPONSE_BYTES = 256 * 1024;

    private ModelHttpExchange() {
    }

    /** 等待完整响应体；超时或中断时取消的是 HTTP exchange，而非外层业务任务。 */
    public static HttpResponse<String> await(HttpClient client, HttpRequest request, Duration timeout)
            throws TimeoutException, InterruptedException, ExecutionException {
        return await(client, request, timeout, () -> {});
    }

    /** onSent 不包含文本、凭据或标签，只用于真实传输边界的有界计数。 */
    public static HttpResponse<String> await(HttpClient client, HttpRequest request, Duration timeout, Runnable onSent)
            throws TimeoutException, InterruptedException, ExecutionException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
        if (timeout.toNanos() < 1_000_000L) throw new TimeoutException();
        long deadline = System.nanoTime() + timeout.toNanos();
        var pending = client.sendAsync(request, response -> new BoundedBody());
        onSent.run();
        try {
            long nanos = deadline - System.nanoTime();
            if (nanos <= 0) throw new TimeoutException();
            return pending.get(nanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException | InterruptedException failure) {
            pending.cancel(true);
            throw failure;
        }
    }
    private static final class BoundedBody implements HttpResponse.BodySubscriber<String> {
        private final CompletableFuture<String> body = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private byte[] bytes = new byte[0];
        private int size;

        @Override
        public CompletionStage<String> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(1);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) {
                return;
            }
            int required = size;
            for (var buffer : buffers) {
                if (buffer.remaining() > MAX_RESPONSE_BYTES - required) {
                    // 先报告明确的大小错误，再停止读取；不复制超限数据，不等待 EOF。
                    body.completeExceptionally(new BodyTooLargeException());
                    subscription.cancel();
                    return;
                }
                required += buffer.remaining();
            }
            if (required > bytes.length) {
                bytes = Arrays.copyOf(bytes, Math.min(MAX_RESPONSE_BYTES, Math.max(required, bytes.length * 2)));
            }
            for (var buffer : buffers) {
                int count = buffer.remaining();
                buffer.get(bytes, size, count);
                size += count;
            }
            subscription.request(1);
        }

        @Override
        public void onError(Throwable failure) {
            body.completeExceptionally(failure);
        }

        @Override
        public void onComplete() {
            if (!body.isDone()) {
                body.complete(new String(bytes, 0, size, StandardCharsets.UTF_8));
            }
        }
    }

    static final class BodyTooLargeException extends IOException {
        BodyTooLargeException() {
            super("Model response exceeds the byte limit");
        }
    }
}
