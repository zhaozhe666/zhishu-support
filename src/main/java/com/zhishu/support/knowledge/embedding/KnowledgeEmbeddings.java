package com.zhishu.support.knowledge.embedding;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

@Component
@EnableConfigurationProperties(KnowledgeEmbeddingProperties.class)
public class KnowledgeEmbeddings {

    private final KnowledgeEmbeddingProperties properties;
    private final KnowledgeEmbeddingClient client;
    private final LongSupplier nanoTime;

    @Autowired
    KnowledgeEmbeddings(KnowledgeEmbeddingProperties properties, KnowledgeEmbeddingClient client) {
        this(properties, client, System::nanoTime);
    }

    KnowledgeEmbeddings(KnowledgeEmbeddingProperties properties, KnowledgeEmbeddingClient client, LongSupplier nanoTime) {
        this.properties = properties;
        this.client = client;
        this.nanoTime = nanoTime;
    }

    public String model() {
        return properties.model();
    }

    public List<String> documentVectors(List<String> texts) {
        long deadline = nanoTime.getAsLong() + properties.documentTimeout().toNanos();
        var vectors = new ArrayList<String>(texts.size());
        for (int start = 0; start < texts.size(); start += properties.batchSize()) {
            var batch = texts.subList(start, Math.min(start + properties.batchSize(), texts.size()));
            var remaining = Duration.ofNanos(deadline - nanoTime.getAsLong());
            // HTTP 工厂以毫秒计时。不在预算不足 1ms 时开始新请求。
            if (remaining.toMillis() < 1) {
                throw documentTimedOut();
            }
            var perBatch = properties.readTimeout();
            // 向上取整到 HTTP 工厂的毫秒精度；仍以单调时钟判定结果是否已超总时限。
            var timeout = remaining.compareTo(perBatch) < 0
                    ? Duration.ofMillis(Math.ceilDiv(remaining.toNanos(), 1_000_000L)) : perBatch;
            try {
                appendBatch(batch, timeout, vectors);
            } catch (RuntimeException failure) {
                if (deadline - nanoTime.getAsLong() <= 0) {
                    throw documentTimedOut();
                }
                throw failure;
            }
            if (deadline - nanoTime.getAsLong() <= 0) {
                throw documentTimedOut();
            }
        }
        return vectors;
    }

    public String queryVector(String question) {
        var vectors = new ArrayList<String>(1);
        appendBatch(List.of(question), properties.readTimeout(), vectors);
        return vectors.getFirst();
    }

    public String customerQueryVector(String question, Duration budget) {
        Duration timeout = budget.compareTo(properties.readTimeout()) < 0 ? budget : properties.readTimeout();
        return checkedVectors(client.embedForCustomer(model(), List.of(question), timeout), 1).getFirst();
    }

    private void appendBatch(List<String> batch, Duration timeout, List<String> vectors) {
        vectors.addAll(checkedVectors(client.embed(model(), batch, timeout), batch.size()));
    }

    private List<String> checkedVectors(List<float[]> embedded, int expectedSize) {
        if (embedded == null || embedded.size() != expectedSize) {
            throw badResponse();
        }
        return embedded.stream().map(this::toLiteral).toList();
    }

    private String toLiteral(float[] vector) {
        if (vector == null || vector.length != properties.dimensions()) {
            throw badResponse();
        }
        // 拒绝零向量或单精度点积可能溢出的向量，避免无效余弦分数。
        double normSquared = 0;
        var text = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            float value = vector[i];
            if (!Float.isFinite(value)) {
                throw badResponse();
            }
            normSquared += (double) value * value;
            if (i != 0) {
                text.append(',');
            }
            text.append(value);
        }
        if (normSquared < Float.MIN_NORMAL || normSquared >= Float.MAX_VALUE) {
            throw badResponse();
        }
        return text.append(']').toString();
    }

    public static ResponseStatusException unavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "知识库向量服务暂不可用");
    }

    public static ResponseStatusException documentTimedOut() {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "知识文档向量生成超时，请稍后重试");
    }

    public static ResponseStatusException badResponse() {
        return new ResponseStatusException(HttpStatus.BAD_GATEWAY, "知识库向量生成失败，请稍后重试");
    }
}
