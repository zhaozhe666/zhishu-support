package com.zhishu.support.assistant;

import com.zhishu.support.common.metrics.BoundedLatency;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.LongAdder;

/** 请求结果计数和固定延迟桶；不保留账号、会话、文本或文本摘要。 */
@Component
public class CustomerAssistantMetrics {
    private final LongAdder requests = new LongAdder(), accepted = new LongAdder(), rejected = new LongAdder(),
            errors = new LongAdder(), timeouts = new LongAdder(), answered = new LongAdder(), noMatch = new LongAdder();
    private final BoundedLatency latency = new BoundedLatency();

    void accepted() { accepted.increment(); }
    void complete(String result, long nanos, boolean admitted) {
        requests.increment();
        latency.record(nanos);
        if (!admitted) {
            rejected.increment();
            return;
        }
        switch (result) {
            case "ANSWERED" -> answered.increment();
            case "NO_MATCH" -> noMatch.increment();
            case "HTTP_504" -> timeouts.increment();
            default -> errors.increment();
        }
    }

    public Snapshot snapshot() {
        return new Snapshot(requests.sum(), accepted.sum(), rejected.sum(), errors.sum(), timeouts.sum(),
                answered.sum(), noMatch.sum(), latency.snapshot());
    }

    public record Snapshot(long requests, long accepted, long rejected, long errors, long timeouts,
                           long answered, long noMatch, BoundedLatency.Snapshot latency) {}
}
