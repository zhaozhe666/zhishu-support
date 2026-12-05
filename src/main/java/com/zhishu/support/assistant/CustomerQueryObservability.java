package com.zhishu.support.assistant;

import com.zhishu.support.knowledge.embedding.CustomerVectorMetrics;
import com.zhishu.support.knowledge.embedding.cache.QueryVectorCache;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 固定周期的聚合观测，无文本、摘要、键、账号或会话标签，无新增 HTTP 管理接口。 */
@Component
class CustomerQueryObservability {
    private static final Logger log = LoggerFactory.getLogger(CustomerQueryObservability.class);
    private final QueryVectorCache cache;
    private final CustomerVectorMetrics vectors;
    private final CustomerAssistantMetrics assistant;

    CustomerQueryObservability(QueryVectorCache cache, CustomerVectorMetrics vectors, CustomerAssistantMetrics assistant) {
        this.cache = cache;
        this.vectors = vectors;
        this.assistant = assistant;
    }

    @Scheduled(initialDelay = 60_000, fixedDelay = 60_000)
    void report() {
        log.info("客户查询聚合 cacheEnabled={} cache={} vector={} assistant={}",
                cache.enabled(), cache.stats(), vectors.snapshot(), assistant.snapshot());
    }
}
