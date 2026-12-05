package com.zhishu.support.knowledge.embedding.cache;

import com.zhishu.support.knowledge.embedding.KnowledgeEmbeddingProperties;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

/** Fixed field order and 32-bit byte lengths prevent delimiter ambiguity. Never log this object or keys. */
public final class QueryVectorIdentity {
    private final String prefix;
    private final byte[] fingerprint;
    private final SecretKeySpec secret;

    public QueryVectorIdentity(QueryVectorCacheProperties cache, KnowledgeEmbeddingProperties model) {
        if (cache.hmacSecret().equals(model.apiKey())) {
            throw new IllegalArgumentException("查询向量缓存必须使用独立摘要密钥");
        }
        var endpoint = model.endpoint();
        // Explicit effective port and request path describe the actual route, not a mutable provider alias alone.
        fingerprint = digest(fields("qe-config-1", cache.environment(), "customer-qa", cache.provider(),
                endpoint.getScheme().toLowerCase(Locale.ROOT), endpoint.getHost().toLowerCase(Locale.ROOT),
                Integer.toString(endpoint.getPort() == -1 ? 443 : endpoint.getPort()),
                endpoint.getRawPath().isEmpty() ? "/" : endpoint.getRawPath(), model.model(),
                Integer.toString(model.dimensions()), cache.spaceVersion(), cache.inputVersion()));
        prefix = "qe:1:" + cache.environment() + ":customer-qa:" + HexFormat.of().formatHex(fingerprint) + ":";
        secret = new SecretKeySpec(cache.hmacSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        // Initialize JCE providers at component construction, outside the first request's cache budget.
        key("");
    }

    public String key(String exactHttpInput) {
        try {
            // Mac is mutable: a per-call instance avoids both shared races and global serialization.
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            return prefix + HexFormat.of().formatHex(mac.doFinal(exactHttpInput.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("Query cache digest unavailable");
        }
    }

    public byte[] fingerprint() {
        return fingerprint.clone();
    }

    static byte[] digest(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("Query cache checksum unavailable");
        }
    }

    private static byte[] fields(String... fields) {
        try {
            var buffer = new ByteArrayOutputStream();
            var out = new DataOutputStream(buffer);
            out.writeInt(fields.length);
            for (String field : fields) {
                byte[] bytes = field.getBytes(StandardCharsets.UTF_8);
                out.writeInt(bytes.length);
                out.write(bytes);
            }
            return buffer.toByteArray();
        } catch (IOException impossible) {
            throw new IllegalStateException("Query cache encoding unavailable");
        }
    }
}
