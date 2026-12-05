package com.zhishu.support.knowledge.embedding;

import com.zhishu.support.common.http.ModelHttpExchange;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

@Component
public class HttpKnowledgeEmbeddingClient implements KnowledgeEmbeddingClient {

    private final KnowledgeEmbeddingProperties properties;
    private final Function<Duration, RestClient> restClient;
    private final HttpClient customerHttp;
    private final ObjectMapper json;
    private final CustomerVectorMetrics metrics;

    @Autowired
    HttpKnowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties, ObjectMapper json, CustomerVectorMetrics metrics) {
        this(properties, json, HttpClient.newBuilder().connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build(), metrics);
    }

    public HttpKnowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties, ObjectMapper json, HttpClient http) {
        this(properties, json, http, new CustomerVectorMetrics());
    }

    public HttpKnowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties, ObjectMapper json, HttpClient http,
                                        CustomerVectorMetrics metrics) {
        this(properties, createClients(http), json, http, metrics);
    }

    HttpKnowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties, Function<Duration, RestClient> restClient) {
        this(properties, restClient, new ObjectMapper(), HttpClient.newHttpClient(), new CustomerVectorMetrics());
    }

    private HttpKnowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties, Function<Duration, RestClient> restClient,
                                         ObjectMapper json, HttpClient customerHttp, CustomerVectorMetrics metrics) {
        this.properties = properties;
        this.restClient = restClient;
        this.customerHttp = customerHttp;
        this.json = json;
        this.metrics = metrics;
    }

    private static Function<Duration, RestClient> createClients(HttpClient client) {
        var template = RestClient.builder().requestFactory(new JdkClientHttpRequestFactory(client)).build();
        return timeout -> {
            // 共用连接池，但不并发修改同一个工厂的超时设置。
            var factory = new JdkClientHttpRequestFactory(client);
            factory.setReadTimeout(timeout);
            return template.mutate().requestFactory(factory).build();
        };
    }

    @Override
    public List<float[]> embed(String model, List<String> inputs, Duration timeout) {
        if (properties.apiKey().isBlank()) {
            throw KnowledgeEmbeddings.unavailable();
        }
        try {
            return restClient.apply(timeout).post().uri(properties.endpoint())
                    .headers(headers -> headers.setBearerAuth(properties.apiKey()))
                    .contentType(MediaType.APPLICATION_JSON).accept(MediaType.APPLICATION_JSON)
                    // MRL 模型默认输出原生维度（Qwen3-8B 为 4096），必须显式要求与 vector(2048) 一致的维度。
                    .body(Map.of("model", model, "input", inputs, "dimensions", properties.dimensions()))
                    .exchange((request, response) -> {
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            throw KnowledgeEmbeddings.badResponse();
                        }
                        return decode(response.bodyTo(JsonNode.class), model, inputs.size(), properties.dimensions());
                    });
        } catch (RuntimeException e) {
            // 不传播网关返回体、HTTP 客户端异常、带凭据的请求或原文。
            throw KnowledgeEmbeddings.badResponse();
        }
    }

    @Override
    public void requireCustomerAvailable() {
        if (properties.apiKey() == null || properties.apiKey().isBlank()) {
            throw KnowledgeEmbeddings.unavailable();
        }
    }

    @Override
    public List<float[]> embedForCustomer(String model, List<String> inputs, Duration timeout) {
        requireCustomerAvailable();
        if (Thread.currentThread().isInterrupted()) {
            throw KnowledgeEmbeddings.unavailable();
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        boolean[] dispatched = {false};
        try {
            var request = HttpRequest.newBuilder(properties.endpoint()).timeout(timeout)
                    .header("Authorization", "Bearer " + properties.apiKey())
                    .header("Content-Type", "application/json").header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(
                            "model", model, "input", inputs, "dimensions", properties.dimensions())), StandardCharsets.UTF_8))
                    .build();
            var remaining = Duration.ofNanos(deadline - System.nanoTime());
            var response = ModelHttpExchange.await(customerHttp, request, remaining, () -> {
                dispatched[0] = true;
                metrics.sent();
            });
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw KnowledgeEmbeddings.badResponse();
            }
            var decoded = decode(json.readTree(response.body()), model, inputs.size(), properties.dimensions());
            for (var vector : decoded) {
                com.zhishu.support.knowledge.embedding.cache.VectorValidation.validate(vector, properties.dimensions());
            }
            metrics.httpSuccess();
            return decoded;
        } catch (TimeoutException failure) {
            if (dispatched[0]) {
                metrics.httpTimeout();
                metrics.httpCancelled(); // ModelHttpExchange 已向底层 exchange 发出取消。
            }
            throw customerTimedOut();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            if (dispatched[0]) metrics.httpCancelled();
            throw KnowledgeEmbeddings.unavailable();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof HttpTimeoutException) {
                metrics.httpTimeout();
                metrics.httpCancelled(); // JDK 请求级截止时间已终止 exchange。
                throw customerTimedOut();
            }
            if (dispatched[0]) metrics.httpFailure();
            throw KnowledgeEmbeddings.badResponse();
        } catch (RuntimeException failure) {
            if (dispatched[0]) metrics.httpFailure();
            throw KnowledgeEmbeddings.badResponse();
        }
    }

    private static ResponseStatusException customerTimedOut() {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "客户问答 Embedding 调用超时，请稍后重试");
    }

    static List<float[]> decode(JsonNode response, String model, int count, int dimensions) {
        if (response == null || !model.equals(response.path("model").asString())) {
            throw KnowledgeEmbeddings.badResponse();
        }
        JsonNode data = response.path("data");
        if (!data.isArray() || data.size() != count) {
            throw KnowledgeEmbeddings.badResponse();
        }
        var ordered = new float[count][];
        for (JsonNode row : data) {
            JsonNode index = row.path("index");
            if (!index.isIntegralNumber() || !index.canConvertToInt()) {
                throw KnowledgeEmbeddings.badResponse();
            }
            int i = index.intValue();
            JsonNode values = row.path("embedding");
            if (i < 0 || i >= count || ordered[i] != null || !values.isArray() || values.size() != dimensions) {
                throw KnowledgeEmbeddings.badResponse();
            }
            var vector = new float[dimensions];
            for (int j = 0; j < dimensions; j++) {
                if (!values.get(j).isNumber()) {
                    throw KnowledgeEmbeddings.badResponse();
                }
                vector[j] = values.get(j).floatValue();
            }
            ordered[i] = vector;
        }
        return Arrays.asList(ordered);
    }
}
