package com.zhishu.support.knowledge.embedding;

import com.zhishu.support.common.http.ModelBodyTestStub;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.http.HttpMethod.POST;

class KnowledgeEmbeddingClientTests {

    private static final String MODEL = "Qwen/Qwen3-Embedding-8B";
    private static final String ENDPOINT = "https://example.invalid/v1/embeddings";
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    @Test
    void usesVerifiedWireContractAndRestoresResponseOrderFromIndices() {
        var properties = properties("test-only-token");
        var http = new HttpKnowledgeEmbeddingClient(properties, timeout -> builder.build());
        server.expect(requestTo(ENDPOINT)).andExpect(method(POST))
                .andExpect(header("Authorization", "Bearer test-only-token"))
                .andExpect(content().json("""
                        {"model":"Qwen/Qwen3-Embedding-8B","input":["正文","问题"],"dimensions":2048}
                        """, org.springframework.test.json.JsonCompareMode.STRICT))
                .andRespond(withSuccess("""
                        {"model":"Qwen/Qwen3-Embedding-8B","data":[{"index":1,"embedding":%s},{"index":0,"embedding":%s}]}
                        """.formatted(jsonVector("2"), jsonVector("1")), MediaType.APPLICATION_JSON));
        var result = new KnowledgeEmbeddings(properties, http).documentVectors(List.of("正文", "问题"));
        assertThat(result.getFirst()).startsWith("[1.0,");
        assertThat(result.getLast()).startsWith("[2.0,");
        server.verify();
    }

    @Test
    void rejectsWrongModelOrDimensionsAndDoesNotExposeResponseContent() {
        var http = new HttpKnowledgeEmbeddingClient(properties("test-only-token"), timeout -> builder.build());
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("""
                {"model":"UNEXPECTED_PRIVATE_MODEL","data":[{"index":0,"embedding":%s}]}
                """.formatted(jsonVector("1")), MediaType.APPLICATION_JSON));
        server.expect(requestTo(ENDPOINT)).andRespond(withSuccess("""
                {"model":"Qwen/Qwen3-Embedding-8B","data":[{"index":0,"embedding":[1,2]}]}
                """, MediaType.APPLICATION_JSON));
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> http.embed(MODEL, List.of("正文"), Duration.ofSeconds(30)))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                        assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
                        assertThat(e).hasNoCause().hasMessageNotContaining("UNEXPECTED_PRIVATE_MODEL");
                    });
        }
        server.verify();
    }

    @Test
    void refusesGatewayErrorWithoutRetainingItsBodyAndMissingKeyWithoutSendingRequest() {
        var http = new HttpKnowledgeEmbeddingClient(properties("test-only-token"), timeout -> builder.build());
        server.expect(requestTo(ENDPOINT)).andRespond(withStatus(HttpStatus.UNAUTHORIZED).body("PRIVATE_GATEWAY_ERROR"));
        assertThatThrownBy(() -> http.embed(MODEL, List.of("正文"), Duration.ofSeconds(30)))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> {
                    assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(e).hasNoCause().hasMessageNotContaining("PRIVATE_GATEWAY_ERROR");
                });
        var noKeyClient = new HttpKnowledgeEmbeddingClient(properties(""), timeout -> builder.build());
        assertThatThrownBy(() -> noKeyClient.embed(MODEL, List.of("正文"), Duration.ofSeconds(30)))
                .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        server.verify();
    }

    @Test
    void rejectsZeroAndNonFiniteCoordinatesBeforeAnyVectorIsPersistedOrUsed() {
        float[] zeros = new float[2048];
        float[] nonFinite = new float[2048];
        nonFinite[0] = Float.NaN;
        for (float[] invalid : List.of(zeros, nonFinite)) {
            var embeddings = new KnowledgeEmbeddings(properties(""), (model, texts, timeout) -> List.of(invalid));
            assertThatThrownBy(() -> embeddings.documentVectors(List.of("正文")))
                    .isInstanceOfSatisfying(ResponseStatusException.class, e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        }
    }

    @Test
    void documentBatchesShareOneBudgetAndLateResultsAreDiscarded() {
        var nanos = new AtomicLong();
        var requested = new ArrayList<String>();
        var timeouts = new ArrayList<Duration>();
        var config = new KnowledgeEmbeddingProperties(URI.create(ENDPOINT), "", MODEL, 2048, 1,
                Duration.ofSeconds(2), Duration.ofSeconds(6), Duration.ofSeconds(10));
        var embeddings = new KnowledgeEmbeddings(config, (model, texts, timeout) -> {
            requested.add(texts.getFirst());
            timeouts.add(timeout);
            nanos.addAndGet(Duration.ofMillis(requested.size() == 1 ? 4500 : 5500).toNanos());
            float[] vector = new float[2048];
            vector[0] = 1;
            return List.of(vector);
        }, nanos::get);

        assertThatThrownBy(() -> embeddings.documentVectors(List.of("第一批", "第二批", "不应调用")))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT));
        assertThat(requested).containsExactly("第一批", "第二批");
        assertThat(timeouts).containsExactly(Duration.ofSeconds(6), Duration.ofMillis(5500));

        assertThat(embeddings.documentVectors(List.of("另一篇文档"))).hasSize(1);
        assertThat(timeouts.getLast()).isEqualTo(Duration.ofSeconds(6));
    }

    @Test
    void queryKeepsItsOwnSingleRequestTimeout() {
        var config = new KnowledgeEmbeddingProperties(URI.create(ENDPOINT), "", MODEL, 2048, 1,
                Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(3));
        var embeddings = new KnowledgeEmbeddings(config, (model, texts, timeout) -> {
            assertThat(texts).containsExactly("只发送问题");
            assertThat(timeout).isEqualTo(Duration.ofSeconds(10));
            float[] vector = new float[2048];
            vector[0] = 1;
            return List.of(vector);
        });
        assertThat(embeddings.queryVector("只发送问题")).startsWith("[1.0,");
    }

    @Test
    void customerBodyDeadlineCancelsTransportAndReturns504() {
        var client = mock(HttpClient.class);
        var pending = new CompletableFuture<HttpResponse<String>>();
        Duration budget = Duration.ofMillis(50);
        when(client.<String>sendAsync(any(HttpRequest.class), any())).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            assertThat(request.timeout()).contains(budget);
            assertThat(request.uri()).isEqualTo(URI.create(ENDPOINT));
            return pending;
        });
        var http = new HttpKnowledgeEmbeddingClient(properties("test-only-token"), new ObjectMapper(), client);
        assertThatThrownBy(() -> http.embedForCustomer(MODEL, List.of("synthetic"), budget))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT));
        assertThat(pending.isCancelled()).isTrue();
        System.out.println("WEEK7_GUARD_EMBED_TRANSPORT 50ms request/body deadline -> 504; HTTP future cancelled (mock)");
    }

    @Test
    void customerTransportDistinguishesConnectTimeoutBadPayloadAndMissingCredentials() {
        var client = mock(HttpClient.class);
        @SuppressWarnings("unchecked")
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200);
        when(response.body()).thenReturn("not a model response");
        when(client.<String>sendAsync(any(HttpRequest.class), any())).thenReturn(
                CompletableFuture.failedFuture(new HttpConnectTimeoutException("synthetic")),
                CompletableFuture.completedFuture(response));
        var http = new HttpKnowledgeEmbeddingClient(properties("test-only-token"), new ObjectMapper(), client);
        assertThatThrownBy(() -> http.embedForCustomer(MODEL, List.of("synthetic"), Duration.ofSeconds(2)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT));
        assertThatThrownBy(() -> http.embedForCustomer(MODEL, List.of("synthetic"), Duration.ofSeconds(2)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
        var unavailable = new HttpKnowledgeEmbeddingClient(properties(""), new ObjectMapper(), client);
        assertThatThrownBy(() -> unavailable.embedForCustomer(MODEL, List.of("synthetic"), Duration.ofSeconds(2)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        error -> assertThat(error.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
    }

    @Test
    void customerEmbeddingReturns502ForOversizedBodyWithoutLeakingPayload() {
        var http = new HttpKnowledgeEmbeddingClient(properties("test-only-token"), new ObjectMapper(), ModelBodyTestStub.oversizedBody());
        assertThatThrownBy(() -> http.embedForCustomer(MODEL, List.of("synthetic"), Duration.ofSeconds(2)))
                .isInstanceOfSatisfying(ResponseStatusException.class, error -> {
                    assertThat(error.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(error.getReason()).doesNotContain(ModelBodyTestStub.PRIVATE_BODY);
                });
        System.out.println("WEEK7_BODY_EMBEDDING customer embedding oversized subscriber body -> 502");
    }

    private static KnowledgeEmbeddingProperties properties(String token) {
        return new KnowledgeEmbeddingProperties(URI.create(ENDPOINT), token, MODEL, 2048, 16,
                Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(60));
    }

    private static String jsonVector(String firstValue) {
        return "[" + firstValue + "," + String.join(",", Collections.nCopies(2047, "0")) + "]";
    }
}
