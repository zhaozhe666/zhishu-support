package com.zhishu.support.knowledge.embedding.cache;

import java.io.IOException;
import java.time.Duration;

/** No retries. One foreground operation owns its connection and complete wait budget. */
public interface RedisVectorTransport {
    byte[] getRange(String key, int inclusiveLastByte, Duration budget) throws IOException;
    void set(String key, byte[] value, long ttlMillis, Duration budget) throws IOException;
}
