package com.zhishu.support.common.chat;

import com.zhishu.support.common.chat.ChatCompletionsClient.Settings;
import com.zhishu.support.common.http.ModelBodyTestStub;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class ChatCompletionsClientTests {
    private static final Duration CONNECT = Duration.ofMillis(500);
    private static final Settings CONFIG = new Settings("https://chat.invalid/v1/chat/completions", "test-chat-model",
            "synthetic-key", CONNECT, Duration.ofSeconds(2));
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = mock(HttpClient.class);
    private final ChatCompletionsClient transport = spy(new ChatCompletionsClient(json));

    @BeforeEach
    void setup() {
        doReturn(http).when(transport).clientFor(CONNECT);
    }

    @Test
    void serializesSeparateSystemAndUserMessagesAndReturnsPlainDraft() {
        var user = Map.of("ticket", "synthetic question", "knowledge", List.of("synthetic excerpt"));
        when(http.<String>sendAsync(any(HttpRequest.class), any())).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            assertThat(request.uri()).isEqualTo(URI.create(CONFIG.endpoint()));
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.timeout()).contains(CONFIG.readTimeout());
            assertThat(request.headers().firstValue("Authorization")).contains("Bearer synthetic-key");
            assertThat(request.headers().firstValue("Content-Type")).contains("application/json");
            var body = json.readTree(readBody(request));
            assertThat(body.path("model").asString()).isEqualTo(CONFIG.model());
            assertThat(body.path("stream").isBoolean()).isTrue();
            assertThat(body.path("stream").asBoolean()).isFalse();
            var messages = body.path("messages");
            assertThat(messages.size()).isEqualTo(2);
            assertThat(messages.path(0).path("role").asString()).isEqualTo("system");
            assertThat(messages.path(0).path("content").asString()).isEqualTo("synthetic system prompt");
            assertThat(messages.path(1).path("role").asString()).isEqualTo("user");
            assertThat(json.readTree(messages.path(1).path("content").asString())).isEqualTo(json.readTree(json.writeValueAsString(user)));
            return CompletableFuture.completedFuture(response(200, """
                    {"choices":[{"message":{"content":"工单草稿"},"finish_reason":"stop"}]}
                    """));
        });
        assertThat(transport.complete(CONFIG, "synthetic system prompt", user, "工单 AI 建议")).isEqualTo("工单草稿");
    }

    @Test
    void keepsGatewayErrorsSeparateAndDoesNotExposeUpstreamBody() {
        var truncated = response(200, """
                {"choices":[{"message":{"content":"synthetic private body"},"finish_reason":"length"}]}
                """);
        var upstreamFailure = response(400, "synthetic private body");
        when(http.<String>sendAsync(any(HttpRequest.class), any())).thenReturn(
                CompletableFuture.completedFuture(truncated), CompletableFuture.completedFuture(upstreamFailure));
        assertFailure(CONFIG, 502, "工单 AI 建议生成失败");
        assertFailure(CONFIG, 502, "工单 AI 建议生成失败");
        var notConfigured = new Settings("", "", "", CONNECT, Duration.ofSeconds(2));
        assertFailure(notConfigured, 503, "工单 AI 建议 Chat 服务暂不可用");
    }

    @Test
    void deadlineCancelsPendingBodyRead() {
        var pending = new CompletableFuture<HttpResponse<String>>();
        when(http.<String>sendAsync(any(HttpRequest.class), any())).thenReturn(pending);
        var shortDeadline = new Settings(CONFIG.endpoint(), CONFIG.model(), CONFIG.apiKey(), CONNECT, Duration.ofMillis(5));
        assertFailure(shortDeadline, 504, "工单 AI 建议生成超时");
        assertThat(pending.isCancelled()).isTrue();
    }

    @Test
    void customerAndTicketChatReturn502ForOversizedBodyWithoutLeakingPayload() {
        var chat = ChatTransportTestSupport.withHttpClient(json, ModelBodyTestStub.oversizedBody());
        for (String operation : List.of("客户问答", "工单 AI 建议")) {
            assertThatExceptionOfType(ResponseStatusException.class)
                    .isThrownBy(() -> chat.complete(CONFIG, "synthetic system", Map.of(), operation))
                    .satisfies(error -> {
                        assertThat(error.getStatusCode().value()).isEqualTo(502);
                        assertThat(error.getReason()).startsWith(operation + "生成失败")
                                .doesNotContain(ModelBodyTestStub.PRIVATE_BODY);
                    });
        }
        System.out.println("WEEK7_BODY_CHAT customer and ticket chat oversized subscriber body -> 502");
    }

    private void assertFailure(Settings settings, int status, String detail) {
        assertThatExceptionOfType(ResponseStatusException.class)
                .isThrownBy(() -> transport.complete(settings, "prompt", Map.of(), "工单 AI 建议"))
                .satisfies(error -> {
                    assertThat(error.getStatusCode().value()).isEqualTo(status);
                    assertThat(error.getReason()).startsWith(detail).doesNotContain("synthetic private body", "synthetic-key");
                });
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(int status, String body) {
        var response = (HttpResponse<String>) mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        return response;
    }

    private static String readBody(HttpRequest request) throws Exception {
        var bytes = new ByteArrayOutputStream();
        var result = new CompletableFuture<String>();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<>() {
            @Override public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            @Override public void onNext(ByteBuffer item) {
                byte[] copy = new byte[item.remaining()];
                item.get(copy);
                bytes.writeBytes(copy);
            }
            @Override public void onError(Throwable error) { result.completeExceptionally(error); }
            @Override public void onComplete() { result.complete(bytes.toString(StandardCharsets.UTF_8)); }
        });
        return result.get(2, TimeUnit.SECONDS);
    }
}
