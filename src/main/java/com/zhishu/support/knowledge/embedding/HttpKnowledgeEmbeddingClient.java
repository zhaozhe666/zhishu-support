package com.zhishu.support.knowledge.embedding;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

@Component
class HttpKnowledgeEmbeddingClient implements KnowledgeEmbeddingClient {

    private final KnowledgeEmbeddingProperties properties;
    private final Function<Duration, RestClient> restClient;

    @Autowired
    HttpKnowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties) {
        this(properties, createClients(properties));
    }

    HttpKnowledgeEmbeddingClient(KnowledgeEmbeddingProperties properties, Function<Duration, RestClient> restClient) {
        this.properties = properties;
        this.restClient = restClient;
    }

    private static Function<Duration, RestClient> createClients(KnowledgeEmbeddingProperties properties) {
        var client = HttpClient.newBuilder().connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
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
