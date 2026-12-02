package com.zhishu.support.common.http;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Flow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 在 HTTP 客户端边界替换上游，同时实际运行调用方安装的响应订阅器。 */
public final class ModelBodyTestStub {
    private ModelBodyTestStub() {
    }

    public static final String PRIVATE_BODY = "SYNTHETIC_UPSTREAM_BODY_NOT_FOR_RESPONSE";

    public static HttpClient oversizedBody() {
        var http = mock(HttpClient.class);
        when(http.<String>sendAsync(any(HttpRequest.class), any())).thenAnswer(call -> {
            HttpResponse.BodyHandler<String> handler = call.getArgument(1);
            var subscriber = handler.apply(mock(HttpResponse.ResponseInfo.class));
            var subscription = mock(Flow.Subscription.class);
            subscriber.onSubscribe(subscription);
            byte[] buffer = new byte[ModelHttpExchange.MAX_RESPONSE_BYTES];
            subscriber.onNext(List.of(ByteBuffer.wrap(buffer)));
            var overflow = ByteBuffer.wrap(PRIVATE_BODY.getBytes(StandardCharsets.UTF_8));
            subscriber.onNext(List.of(overflow));
            verify(subscription).cancel();
            assertThat(overflow.position()).isZero(); // 超限块没有被复制
            // 故意不调用 onComplete，超限错误须由订阅器立即完成。
            return subscriber.getBody().toCompletableFuture().thenApply(body -> {
                throw new AssertionError("Oversized body must not complete successfully");
            });
        });
        return http;
    }
}
