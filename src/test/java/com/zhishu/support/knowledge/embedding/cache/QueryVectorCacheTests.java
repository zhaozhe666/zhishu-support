package com.zhishu.support.knowledge.embedding.cache;

import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingProperties;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QueryVectorCacheTests {
    private static final Duration BUDGET = Duration.ofSeconds(1);
    private static final String SECRET = "synthetic-independent-hmac-secret-32-bytes";

    @Test
    void isolatesActualRoutesModelEnvironmentVersionsAndExactUtf8InputButNotAccountsOrCredentials() {
        var base = properties("test", "provider", "1", "strip-followup-topic-newline-v1");
        String input = "怎么申请退款？\n那要等多久";
        var identity = new QueryVectorIdentity(base, model("https://model.invalid/v1/embeddings", "model-a", "one"));
        String key = identity.key(input);
        assertThat(key).isEqualTo(identity.key(input));
        assertThat(key).isEqualTo(new QueryVectorIdentity(base, model("https://model.invalid:443/v1/embeddings", "model-a", "two")).key(input));
        assertThat(key).startsWith("qe:1:test:customer-qa:").doesNotContain(input, "one", "账号", "会话");
        for (var changed : new QueryVectorCacheProperties[] {
                properties("prod", "provider", "1", "strip-followup-topic-newline-v1"),
                properties("test", "other-provider", "1", "strip-followup-topic-newline-v1"),
                properties("test", "provider", "2", "strip-followup-topic-newline-v1"),
                properties("test", "provider", "1", "rules-v2") }) {
            assertThat(new QueryVectorIdentity(changed, model("https://model.invalid/v1/embeddings", "model-a", "one")).key(input)).isNotEqualTo(key);
        }
        for (var changed : new KnowledgeEmbeddingProperties[] {
                model("https://other.invalid/v1/embeddings", "model-a", "one"),
                model("https://model.invalid/v2/embeddings", "model-a", "one"),
                model("https://model.invalid:444/v1/embeddings", "model-a", "one"),
                model("https://model.invalid/v1/embeddings", "model-b", "one") }) {
            assertThat(new QueryVectorIdentity(base, changed).key(input)).isNotEqualTo(key);
        }
        for (String changed : new String[] {"怎么重置密码？\n那要等多久", input + " ", input.replace("？", "?"), input.toUpperCase() + "A", "那要等多久"}) {
            assertThat(identity.key(changed)).isNotEqualTo(key);
        }
    }

    @Test
    void disabledCacheNeedsNoRedisOrSecretAndRedactsConfiguration() {
        var disabled = new QueryVectorCacheProperties(false, null, null, null, 0, null, null, null,
                null, null, null, null, null, null);
        var cache = new QueryVectorCache(disabled, null);
        assertThat(cache.enabled()).isFalse();
        assertThat(cache.get("synthetic", BUDGET)).isNull();
        cache.put("synthetic", null, BUDGET);
        assertThat(cache.stats().reads()).isZero();
        assertThat(properties("test", "provider", "1", "rules").toString()).doesNotContain(SECRET, "synthetic-password");
    }

    @Test
    void enabledConfigurationRequiresBoundedWaitsIndependentSecretAndNumericAddress() {
        assertThatThrownBy(() -> config("redis.local", SECRET, Duration.ofHours(24), Duration.ofMillis(20)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("查询向量缓存配置无效").hasNoCause();
        assertThatThrownBy(() -> config("127.0.0.1", "short", Duration.ofHours(24), Duration.ofMillis(20)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> config("127.0.0.1", SECRET, Duration.ofHours(25), Duration.ofMillis(20)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> config("127.0.0.1", SECRET, Duration.ofHours(24), Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(QueryVectorCacheProperties.numericIpv4("999.0.0.1")).isFalse();
        assertThatThrownBy(() -> new QueryVectorIdentity(properties("test", "provider", "1", "rules"),
                model("https://model.invalid/v1/embeddings", "model-a", SECRET)))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("查询向量缓存必须使用独立摘要密钥").hasNoCause();
    }

    @Test
    void binaryCodecRoundTripsEveryFloat32BitAndChecksBeforeAllocating() {
        var codec = codec();
        float[] vector = vector();
        vector[1] = -0.0f;
        vector[2] = Float.intBitsToFloat(0x3f123456);
        byte[] encoded = codec.encode(vector);
        assertThat(encoded).hasSize(8268);
        assertThat(ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN).getInt()).isEqualTo(0x51455643);
        assertThat(codec.decode(encoded)).containsExactly(vector);
        for (int size : new int[] {0, 1, 8267, 8269, 20000}) {
            assertThatThrownBy(() -> codec.decode(Arrays.copyOf(encoded, size))).isInstanceOf(IllegalArgumentException.class);
        }
        for (int offset : new int[] {0, 4, 8, 12, 44, 8267}) {
            byte[] corrupt = encoded.clone();
            corrupt[offset] ^= 1;
            assertThatThrownBy(() -> codec.decode(corrupt)).isInstanceOf(IllegalArgumentException.class);
        }
        byte[] wrongDimension = encoded.clone();
        ByteBuffer.wrap(wrongDimension).putInt(8, Integer.MAX_VALUE);
        repairChecksum(wrongDimension);
        assertThatThrownBy(() -> codec.decode(wrongDimension)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void cacheRejectsNonFiniteZeroUnderflowAndDotProductOverflowEvenWithValidChecksum() {
        var codec = codec();
        for (float value : new float[] {Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0, Float.MIN_VALUE, Float.MAX_VALUE}) {
            float[] invalid = new float[2048];
            Arrays.fill(invalid, value);
            assertThatThrownBy(() -> VectorValidation.validate(invalid, 2048)).isInstanceOf(IllegalArgumentException.class);
            byte[] encoded = codec.encode(vector());
            var buffer = ByteBuffer.wrap(encoded).order(ByteOrder.BIG_ENDIAN);
            for (int i = 0; i < 2048; i++) buffer.putFloat(44 + i * Float.BYTES, value);
            repairChecksum(encoded);
            assertThatThrownBy(() -> codec.decode(encoded)).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> VectorValidation.validate(new float[2047], 2048)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void distinguishesHitsMissesCorruptionAndReadWriteFaultsWithoutRetainingText() {
        var redis = new FakeRedis();
        var cache = cache(redis);
        assertThat(cache.get("合成资料", BUDGET)).isNull();
        cache.put("合成资料", vector(), BUDGET);
        long ttl = redis.ttl;
        assertThat(ttl).isBetween(77_760_000L, 86_400_000L);
        assertThat(cache.get("合成资料", BUDGET)).containsExactly(vector());
        assertThat(redis.ttl).isEqualTo(ttl); // GET does not issue SET/EXPIRE.
        assertThat(redis.lastReadLimit).isEqualTo(8268);
        assertThat(redis.lastBudget).isPositive().isLessThanOrEqualTo(Duration.ofMillis(50));
        redis.value = new byte[8269];
        assertThat(cache.get("合成资料", BUDGET)).isNull();
        redis.fail = true;
        assertThat(cache.get("合成资料", BUDGET)).isNull();
        cache.put("合成资料", vector(), BUDGET);
        var stats = cache.stats();
        assertThat(stats.reads()).isEqualTo(4);
        assertThat(stats.hits()).isEqualTo(1);
        assertThat(stats.misses()).isEqualTo(1);
        assertThat(stats.corrupt()).isEqualTo(1);
        assertThat(stats.readFailures()).isEqualTo(1);
        assertThat(stats.writeFailures()).isEqualTo(1);
        assertThat(stats.writes()).isEqualTo(1);
        assertThat(stats.coalescedWaits()).isZero();
    }

    @Test
    void exhaustedOrInterruptedCallsDoNotTouchRedisAndPreserveInterrupt() {
        var redis = new FakeRedis();
        var cache = cache(redis);
        assertThat(cache.get("synthetic", Duration.ofNanos(999999))).isNull();
        cache.put("synthetic", vector(), Duration.ZERO);
        Thread.currentThread().interrupt();
        try {
            assertThat(cache.get("synthetic", BUDGET)).isNull();
            cache.put("synthetic", vector(), BUDGET);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            assertThat(redis.calls.get()).isZero();
        } finally {
            Thread.interrupted();
        }
    }

    private static void repairChecksum(byte[] encoded) {
        byte[] checksum = QueryVectorIdentity.digest(Arrays.copyOf(encoded, encoded.length - 32));
        System.arraycopy(checksum, 0, encoded, encoded.length - 32, 32);
    }

    private static QueryVectorCodec codec() {
        var props = properties("test", "provider", "1", "rules");
        var identity = new QueryVectorIdentity(props, model("https://model.invalid/v1/embeddings", "model-a", "token"));
        return new QueryVectorCodec(2048, identity.fingerprint());
    }

    private static QueryVectorCache cache(FakeRedis redis) {
        return new QueryVectorCache(properties("test", "provider", "1", "rules"),
                model("https://model.invalid/v1/embeddings", "model-a", "token"), redis);
    }

    static float[] vector() {
        float[] value = new float[2048];
        value[0] = 1;
        return value;
    }

    static KnowledgeEmbeddingProperties model(String endpoint, String model, String token) {
        return new KnowledgeEmbeddingProperties(URI.create(endpoint), token, model, 2048, 16,
                Duration.ofSeconds(5), Duration.ofSeconds(30), Duration.ofSeconds(60));
    }

    static QueryVectorCacheProperties properties(String environment, String provider, String space, String input) {
        return new QueryVectorCacheProperties(true, environment, provider, "127.0.0.1", 6379, "", "synthetic-password", SECRET,
                space, input, Duration.ofHours(24), Duration.ofMillis(50), Duration.ofMillis(20), Duration.ofMillis(20));
    }

    private static QueryVectorCacheProperties config(String host, String secret, Duration ttl, Duration command) {
        return new QueryVectorCacheProperties(true, "test", "provider", host, 6379, "", "synthetic-password", secret,
                "1", "rules", ttl, Duration.ofMillis(50), command, Duration.ofMillis(20));
    }

    private static final class FakeRedis implements RedisVectorTransport {
        byte[] value;
        boolean fail;
        long ttl;
        int lastReadLimit;
        Duration lastBudget;
        final AtomicInteger calls = new AtomicInteger();

        public byte[] getRange(String key, int lastByte, Duration budget) throws IOException {
            calls.incrementAndGet();
            lastReadLimit = lastByte;
            lastBudget = budget;
            if (fail) throw new IOException("synthetic-failure");
            return value;
        }

        public void set(String key, byte[] vector, long ttlMillis, Duration budget) throws IOException {
            calls.incrementAndGet();
            lastBudget = budget;
            if (fail) throw new IOException("synthetic-failure");
            ttl = ttlMillis;
            value = vector;
        }
    }
}
