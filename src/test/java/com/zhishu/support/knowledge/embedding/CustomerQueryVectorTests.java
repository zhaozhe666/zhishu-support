package com.zhishu.support.knowledge.embedding;

import com.zhishu.support.knowledge.embedding.cache.QueryVectorCache;
import com.zhishu.support.knowledge.embedding.cache.QueryVectorCacheProperties;
import com.zhishu.support.knowledge.embedding.cache.RedisVectorTransport;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CustomerQueryVectorTests {
    private final KnowledgeEmbeddingProperties model = new KnowledgeEmbeddingProperties(
            URI.create("https://example.invalid/v1/embeddings"), "synthetic-only", "test-model", 2048,
            16, Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(60));
    private final KnowledgeEmbeddingClient client = mock(KnowledgeEmbeddingClient.class);
    private final QueryVectorCache cache = mock(QueryVectorCache.class);

    @Test
    void cacheTimeIsSubtractedBeforeTheOnlyModelLoadAndWriteGetsTheNewRemainingBudget() {
        var left = new AtomicLong(1_000);
        when(cache.get(eq("退款？\n那要等多久"), any())).thenAnswer(call -> {
            assertThat(call.<Duration>getArgument(1)).isEqualTo(Duration.ofSeconds(1));
            left.addAndGet(-40);
            return null;
        });
        when(client.embedForCustomer(eq(model.model()), eq(List.of("退款？\n那要等多久")), any()))
                .thenAnswer(call -> {
                    assertThat(call.<Duration>getArgument(2)).isEqualTo(Duration.ofMillis(960));
                    left.addAndGet(-60);
                    return List.of(vector());
                });
        var embeddings = new KnowledgeEmbeddings(model, client, cache);
        assertThat(embeddings.customerQueryVector("退款？\n那要等多久", remaining(left))).startsWith("[1.0,");
        verify(cache).put(eq("退款？\n那要等多久"), any(), eq(Duration.ofMillis(900)));
        verify(client, times(1)).embedForCustomer(any(), any(), any());
        verify(client).requireCustomerAvailable();
    }

    @Test
    void timedOutCacheMissDoesNotSendModelAndLateModelDoesNotWrite() {
        var left = new AtomicLong(10);
        when(cache.get(anyString(), any())).thenAnswer(call -> { left.set(0); return null; });
        var embeddings = new KnowledgeEmbeddings(model, client, cache);
        assertStatus(() -> embeddings.customerQueryVector("synthetic", remaining(left)), HttpStatus.GATEWAY_TIMEOUT);
        verify(client, never()).embedForCustomer(any(), any(), any());
        verify(cache, never()).put(anyString(), any(), any());

        reset(cache, client);
        left.set(10);
        when(client.embedForCustomer(any(), any(), any())).thenAnswer(call -> {
            left.set(0);
            return List.of(vector());
        });
        assertStatus(() -> embeddings.customerQueryVector("synthetic", remaining(left)), HttpStatus.GATEWAY_TIMEOUT);
        verify(client, times(1)).embedForCustomer(any(), any(), any());
        verify(cache, never()).put(anyString(), any(), any());
    }

    @Test
    void interruptionDuringCacheFallbackPreservesFlagAndPreventsModelSend() {
        when(cache.get(anyString(), any())).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            return null;
        });
        try {
            assertStatus(() -> new KnowledgeEmbeddings(model, client, cache)
                    .customerQueryVector("synthetic", () -> Duration.ofSeconds(1)), HttpStatus.SERVICE_UNAVAILABLE);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(client, never()).embedForCustomer(any(), any(), any());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void hitAvoidsModelButCannotMaskMissingActualModelCredentials() {
        when(cache.get(anyString(), any())).thenReturn(vector());
        var embeddings = new KnowledgeEmbeddings(model, client, cache);
        assertThat(embeddings.customerQueryVector("exact \n input", Duration.ofSeconds(1))).startsWith("[1.0,");
        verify(cache).get(eq("exact \n input"), any());
        verify(client, never()).embedForCustomer(any(), any(), any());

        reset(cache);
        var noKey = new KnowledgeEmbeddingProperties(model.endpoint(), "", model.model(), 2048,
                16, Duration.ofSeconds(1), Duration.ofSeconds(30), Duration.ofSeconds(60));
        var http = mock(HttpClient.class);
        var actual = new HttpKnowledgeEmbeddingClient(noKey, new ObjectMapper(), http);
        clearInvocations(http);
        assertStatus(() -> new KnowledgeEmbeddings(noKey, actual, cache)
                .customerQueryVector("synthetic", Duration.ofSeconds(1)), HttpStatus.SERVICE_UNAVAILABLE);
        verifyNoInteractions(cache, http);
    }

    @Test
    void modelErrorsAndInvalidVectorsAreNotCachedOrRetried() {
        var embeddings = new KnowledgeEmbeddings(model, client, cache);
        var failure = KnowledgeEmbeddings.badResponse();
        when(client.embedForCustomer(any(), any(), any())).thenThrow(failure);
        assertThatThrownBy(() -> embeddings.customerQueryVector("synthetic", Duration.ofSeconds(1))).isSameAs(failure);
        verify(client, times(1)).embedForCustomer(any(), any(), any());
        verify(cache, never()).put(anyString(), any(), any());

        reset(client);
        when(client.embedForCustomer(any(), any(), any())).thenReturn(List.of(new float[2048]));
        assertStatus(() -> embeddings.customerQueryVector("synthetic", Duration.ofSeconds(1)), HttpStatus.BAD_GATEWAY);
        verify(client, times(1)).embedForCustomer(any(), any(), any());
        verify(cache, never()).put(anyString(), any(), any());
    }

    @Test
    void realCacheReadAndWriteFailuresStillUseOneModelResult() {
        var transport = mock(RedisVectorTransport.class);
        try {
            when(transport.getRange(anyString(), anyInt(), any())).thenThrow(new IOException("synthetic"));
            doThrow(new IOException("synthetic")).when(transport).set(anyString(), any(), anyLong(), any());
        } catch (IOException impossible) { throw new AssertionError(impossible); }
        var props = new QueryVectorCacheProperties(true, "isolated", "stub", "127.0.0.1", 6379,
                "", "synthetic-only", "synthetic-independent-hmac-secret-32bytes", "1", "1", Duration.ofHours(24),
                Duration.ofMillis(50), Duration.ofMillis(20), Duration.ofMillis(20));
        var actualCache = new QueryVectorCache(props, model, transport);
        when(client.embedForCustomer(any(), any(), any())).thenReturn(List.of(vector()));
        assertThat(new KnowledgeEmbeddings(model, client, actualCache)
                .customerQueryVector("synthetic", Duration.ofSeconds(1))).startsWith("[1.0,");
        assertThat(actualCache.stats().readFailures()).isEqualTo(1);
        assertThat(actualCache.stats().writeFailures()).isEqualTo(1);
        verify(client, times(1)).embedForCustomer(any(), any(), any());
    }

    @Test
    void uploadReprocessAndInternalQueryDoNotUseCustomerCache() {
        when(client.embed(any(), any(), any())).thenReturn(List.of(vector()));
        var embeddings = new KnowledgeEmbeddings(model, client, cache);
        assertThat(embeddings.documentVectors(List.of("synthetic document"))).hasSize(1);
        assertThat(embeddings.queryVector("synthetic ticket")).startsWith("[1.0,");
        verifyNoInteractions(cache);
        verify(client, never()).embedForCustomer(any(), any(), any());
    }

    private static Supplier<Duration> remaining(AtomicLong millis) {
        return () -> Duration.ofMillis(millis.get());
    }

    private static float[] vector() {
        var vector = new float[2048];
        vector[0] = 1;
        return vector;
    }

    private static void assertStatus(Runnable operation, HttpStatus status) {
        assertThatThrownBy(operation::run).isInstanceOfSatisfying(ResponseStatusException.class,
                failure -> assertThat(failure.getStatusCode()).isEqualTo(status));
    }
}
