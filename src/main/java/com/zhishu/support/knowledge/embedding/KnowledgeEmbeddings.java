package com.zhishu.support.knowledge.embedding;

import com.zhishu.support.knowledge.embedding.cache.QueryVectorCache;
import com.zhishu.support.knowledge.embedding.cache.VectorValidation;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

@Component
@EnableConfigurationProperties(KnowledgeEmbeddingProperties.class)
public class KnowledgeEmbeddings {

    private final KnowledgeEmbeddingProperties properties;
    private final KnowledgeEmbeddingClient client;
    private final LongSupplier nanoTime;
    private final QueryVectorCache queryCache;
    private final CustomerVectorMetrics metrics;

    @Autowired
    KnowledgeEmbeddings(KnowledgeEmbeddingProperties properties, KnowledgeEmbeddingClient client,
                        QueryVectorCache queryCache, CustomerVectorMetrics metrics) {
        this(properties, client, System::nanoTime, queryCache, metrics);
    }

    KnowledgeEmbeddings(KnowledgeEmbeddingProperties properties, KnowledgeEmbeddingClient client) {
        this(properties, client, System::nanoTime, null, new CustomerVectorMetrics());
    }

    public KnowledgeEmbeddings(KnowledgeEmbeddingProperties properties, KnowledgeEmbeddingClient client,
                               QueryVectorCache queryCache) {
        this(properties, client, System::nanoTime, queryCache, new CustomerVectorMetrics());
    }

    KnowledgeEmbeddings(KnowledgeEmbeddingProperties properties, KnowledgeEmbeddingClient client, LongSupplier nanoTime) {
        this(properties, client, nanoTime, null, new CustomerVectorMetrics());
    }

    private KnowledgeEmbeddings(KnowledgeEmbeddingProperties properties, KnowledgeEmbeddingClient client, LongSupplier nanoTime,
                                QueryVectorCache queryCache, CustomerVectorMetrics metrics) {
        this.properties = properties;
        this.client = client;
        this.nanoTime = nanoTime;
        this.queryCache = queryCache;
        this.metrics = metrics;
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
        long deadline = nanoTime.getAsLong() + budget.toNanos();
        return customerQueryVector(question, () -> Duration.ofNanos(deadline - nanoTime.getAsLong()));
    }

    /** Supplier 始终指向原请求截止时间；GET、模型与 SET 之间重新取剩余时间。 */
    public String customerQueryVector(String question, Supplier<Duration> remaining) {
        long started = nanoTime.getAsLong();
        metrics.query();
        String outcome = "error";
        try {
            requireRemaining(remaining);
            client.requireCustomerAvailable();
            float[] vector = queryCache == null ? null : queryCache.get(question, requireRemaining(remaining));
            requireRemaining(remaining);
            if (vector == null) {
                Duration budget = requireRemaining(remaining);
                Duration timeout = budget.compareTo(properties.readTimeout()) < 0 ? budget : properties.readTimeout();
                // 唯一模型加载点。不把模型异常包在任何缓存故障回退 catch 中。
                var embedded = client.embedForCustomer(model(), List.of(question), timeout);
                requireRemaining(remaining);
                if (embedded == null || embedded.size() != 1) {
                    throw badResponse();
                }
                vector = embedded.getFirst();
                validate(vector);
                if (queryCache != null) {
                    queryCache.put(question, vector, requireRemaining(remaining));
                }
            }
            requireRemaining(remaining);
            String literal = toLiteral(vector);
            requireRemaining(remaining);
            outcome = "success";
            return literal;
        } catch (ResponseStatusException failure) {
            outcome = failure.getStatusCode().value() == 504 ? "timeout" : "error";
            throw failure;
        } finally {
            metrics.complete(outcome, nanoTime.getAsLong() - started);
        }
    }

    private static Duration requireRemaining(Supplier<Duration> remaining) {
        // isInterrupted 不清除标志；已取消请求不能因 Redis 回退再发送 HTTP。
        if (Thread.currentThread().isInterrupted()) {
            throw unavailable();
        }
        Duration budget = remaining.get();
        if (budget.toMillis() < 1) {
            throw new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "客户问答调用超时，请稍后重试");
        }
        return budget;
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
        validate(vector);
        var text = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            float value = vector[i];
            if (i != 0) {
                text.append(',');
            }
            text.append(value);
        }
        return text.append(']').toString();
    }

    private void validate(float[] vector) {
        try {
            VectorValidation.validate(vector, properties.dimensions());
        } catch (IllegalArgumentException failure) {
            throw badResponse();
        }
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
