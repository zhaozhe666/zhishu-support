package com.zhishu.support.knowledge.embedding.cache;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.MessageDigest;
import java.util.Arrays;

/** BE: magic(4), format(4), dimension(4), configuration SHA256(32), float32[n], SHA256(all prior bytes). */
public final class QueryVectorCodec {
    public static final int MAX_PAYLOAD_BYTES = 8268;
    private static final int MAGIC = 0x51455643; // QEVC
    private static final int FORMAT = 1;
    private static final int HEADER = 44;
    private static final int CHECKSUM = 32;
    private final int dimensions;
    private final byte[] fingerprint;

    public QueryVectorCodec(int dimensions, byte[] fingerprint) {
        if (dimensions < 1 || dimensions > 2048 || fingerprint.length != 32) throw invalid();
        this.dimensions = dimensions;
        this.fingerprint = fingerprint.clone();
    }

    public int payloadBytes() {
        return HEADER + dimensions * Float.BYTES + CHECKSUM;
    }

    public byte[] encode(float[] vector) {
        VectorValidation.validate(vector, dimensions);
        byte[] bytes = new byte[payloadBytes()];
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        buffer.putInt(MAGIC).putInt(FORMAT).putInt(dimensions).put(fingerprint);
        for (float value : vector) buffer.putFloat(value);
        buffer.put(QueryVectorIdentity.digest(Arrays.copyOf(bytes, bytes.length - CHECKSUM)));
        return bytes;
    }

    public float[] decode(byte[] bytes) {
        // Check length before any vector allocation; ignore untrusted dimension fields for allocation.
        if (bytes == null || bytes.length != payloadBytes()) throw invalid();
        var buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        if (buffer.getInt() != MAGIC || buffer.getInt() != FORMAT || buffer.getInt() != dimensions) throw invalid();
        byte[] storedFingerprint = new byte[32];
        buffer.get(storedFingerprint);
        if (!MessageDigest.isEqual(storedFingerprint, fingerprint)
                || !MessageDigest.isEqual(Arrays.copyOfRange(bytes, bytes.length - CHECKSUM, bytes.length),
                QueryVectorIdentity.digest(Arrays.copyOf(bytes, bytes.length - CHECKSUM)))) throw invalid();
        float[] vector = new float[dimensions];
        for (int i = 0; i < dimensions; i++) vector[i] = buffer.getFloat();
        VectorValidation.validate(vector, dimensions);
        return vector;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid query cache payload");
    }
}
