package com.zhishu.support.knowledge.embedding.cache;

import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;

/** Optional foreground cache. A cache failure is a miss; model invocation belongs exclusively to the caller. */
@Component
@EnableConfigurationProperties(QueryVectorCacheProperties.class)
public class QueryVectorCache {
    private final QueryVectorCacheProperties properties;
    private final RedisVectorTransport redis;
    private final QueryVectorIdentity identity;
    private final QueryVectorCodec codec;
    private final LongAdder reads = new LongAdder();
    private final LongAdder hits = new LongAdder();
    private final LongAdder misses = new LongAdder();
    private final LongAdder corrupt = new LongAdder();
    private final LongAdder readFailures = new LongAdder();
    private final LongAdder writeFailures = new LongAdder();
    private final LongAdder writes = new LongAdder();

    @Autowired
    public QueryVectorCache(QueryVectorCacheProperties properties, KnowledgeEmbeddingProperties model) {
        this(properties, model, properties.enabled() ? new NioRedisVectorTransport(properties) : null);
    }

    public QueryVectorCache(QueryVectorCacheProperties properties, KnowledgeEmbeddingProperties model, RedisVectorTransport redis) {
        this.properties = properties;
        this.redis = redis;
        identity = properties.enabled() ? new QueryVectorIdentity(properties, model) : null;
        codec = properties.enabled() ? new QueryVectorCodec(model.dimensions(), identity.fingerprint()) : null;
    }

    public boolean enabled() {
        return properties.enabled();
    }

    public float[] get(String exactHttpInput, Duration remaining) {
        if (!enabled() || !usable(remaining)) return null;
        long deadline = System.nanoTime() + cap(remaining, properties.readTimeout()).toNanos();
        final byte[] value;
        try {
            String key = identity.key(exactHttpInput);
            Duration wait = remaining(deadline);
            if (!usable(wait)) return null;
            reads.increment();
            value = redis.getRange(key, codec.payloadBytes(), wait);
            if (Thread.currentThread().isInterrupted() || deadline - System.nanoTime() <= 0) {
                readFailures.increment();
                return null;
            }
        } catch (IOException | RuntimeException failure) {
            readFailures.increment();
            return null;
        }
        if (value == null) {
            misses.increment();
            return null;
        }
        try {
            float[] vector = codec.decode(value);
            if (Thread.currentThread().isInterrupted() || deadline - System.nanoTime() <= 0) {
                readFailures.increment();
                return null;
            }
            hits.increment();
            return vector;
        } catch (IllegalArgumentException failure) {
            corrupt.increment();
            return null;
        }
    }

    public void put(String exactHttpInput, float[] vector, Duration remaining) {
        if (!enabled() || !usable(remaining)) return;
        long deadline = System.nanoTime() + cap(remaining, properties.writeTimeout()).toNanos();
        try {
            // Atomic SET PX; never a separate EXPIRE and never refresh expiry on a read.
            long upper = properties.ttl().toMillis();
            long lower = Math.max(1, upper * 9 / 10);
            long ttl = lower == upper ? upper : ThreadLocalRandom.current().nextLong(lower, upper + 1);
            String key = identity.key(exactHttpInput);
            byte[] payload = codec.encode(vector);
            Duration wait = remaining(deadline);
            if (!usable(wait)) return;
            redis.set(key, payload, ttl, wait);
            writes.increment();
        } catch (IOException | RuntimeException failure) {
            writeFailures.increment();
        }
    }

    public Stats stats() {
        return new Stats(reads.sum(), hits.sum(), misses.sum(), corrupt.sum(), readFailures.sum(),
                writeFailures.sum(), writes.sum(), 0);
    }

    public record Stats(long reads, long hits, long misses, long corrupt, long readFailures,
                        long writeFailures, long writes, long coalescedWaits) {}

    private static boolean usable(Duration remaining) {
        return !Thread.currentThread().isInterrupted() && remaining != null && remaining.toMillis() >= 1;
    }

    private static Duration cap(Duration remaining, Duration limit) {
        return remaining.compareTo(limit) < 0 ? remaining : limit;
    }

    private static Duration remaining(long deadline) {
        return Duration.ofNanos(deadline - System.nanoTime());
    }
}
