package com.zhishu.support.knowledge.embedding;

import com.zhishu.support.common.metrics.BoundedLatency;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.LongAdder;

/** 仅客户查询向量。HTTP 发送在 sendAsync 接受 exchange 后记录，与业务尝试次数分开。 */
@Component
public class CustomerVectorMetrics {
    private final LongAdder queries = new LongAdder(), success = new LongAdder(), errors = new LongAdder(),
            timeouts = new LongAdder(), sent = new LongAdder(), httpSuccess = new LongAdder(),
            httpFailures = new LongAdder(), httpTimeouts = new LongAdder(), httpCancelled = new LongAdder();
    private final BoundedLatency latency = new BoundedLatency();

    void query() { queries.increment(); }
    void complete(String outcome, long nanos) {
        latency.record(nanos);
        switch (outcome) {
            case "success" -> success.increment();
            case "timeout" -> timeouts.increment();
            default -> errors.increment();
        }
    }
    void sent() { sent.increment(); }
    void httpSuccess() { httpSuccess.increment(); }
    void httpFailure() { httpFailures.increment(); }
    void httpTimeout() { httpTimeouts.increment(); }
    void httpCancelled() { httpCancelled.increment(); }

    public Snapshot snapshot() {
        return new Snapshot(queries.sum(), success.sum(), errors.sum(), timeouts.sum(), sent.sum(),
                httpSuccess.sum(), httpFailures.sum(), httpTimeouts.sum(), httpCancelled.sum(), latency.snapshot());
    }

    public record Snapshot(long queries, long successes, long errors, long timeouts, long httpSent,
                           long httpSuccess, long httpFailures, long httpTimeouts, long httpCancelled,
                           BoundedLatency.Snapshot latency) {}
}
