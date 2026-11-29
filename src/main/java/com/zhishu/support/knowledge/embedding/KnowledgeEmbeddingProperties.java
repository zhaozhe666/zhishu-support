package com.zhishu.support.knowledge.embedding;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.time.Duration;

@ConfigurationProperties("app.knowledge.embedding")
public record KnowledgeEmbeddingProperties(
        URI endpoint,
        String apiKey,
        String model,
        int dimensions,
        @DefaultValue("16") int batchSize,
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("30s") Duration readTimeout,
        @DefaultValue("60s") Duration documentTimeout
) {
    public KnowledgeEmbeddingProperties {
        if (endpoint == null || !"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getHost() == null
                || endpoint.getUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getFragment() != null
                || model == null || !model.matches("[A-Za-z0-9_./:-]{1,100}") || dimensions != 2048
                || batchSize < 1 || batchSize > 32 || connectTimeout.toMillis() < 1 || readTimeout.toMillis() < 1) {
            throw new IllegalArgumentException("知识库 Embedding 配置无效，维度须与 V6 的 vector(2048) 一致");
        }
        if (documentTimeout.compareTo(Duration.ofMillis(1)) < 0 || documentTimeout.compareTo(Duration.ofMinutes(30)) > 0) {
            throw new IllegalArgumentException("单篇文档 Embedding 总时限必须为 1ms 到 30min");
        }
    }

    @Override
    public String toString() {
        return "KnowledgeEmbeddingProperties[model=" + model + ", dimensions=" + dimensions + "]";
    }
}
