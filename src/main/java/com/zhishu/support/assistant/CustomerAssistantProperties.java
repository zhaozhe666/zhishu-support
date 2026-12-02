package com.zhishu.support.assistant;

import com.zhishu.support.common.chat.ChatCompletionsClient.Settings;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("app.customer-assistant")
record CustomerAssistantProperties(int topK, double minScore, Settings chat, int maxQuestionLength,
                                   int quotaRequests, Duration quotaWindow, int maxTrackedAccounts,
                                   int maxConcurrent, Duration requestTimeout) {
    CustomerAssistantProperties {
        if (topK < 1 || topK > 50 || !Double.isFinite(minScore) || minScore < -1 || minScore > 1) {
            throw new IllegalArgumentException("客户问答 TopK 必须为 1～50，相似度必须为 -1～1");
        }
        if (maxQuestionLength < 1 || maxQuestionLength > 10000 || quotaRequests < 1 || quotaRequests > 10000
                || maxTrackedAccounts < 1 || maxTrackedAccounts > 100000 || maxConcurrent < 1 || maxConcurrent > 1000
                || !between(quotaWindow, Duration.ofSeconds(1), Duration.ofHours(24))
                || !between(requestTimeout, Duration.ofMillis(1), Duration.ofMinutes(5))) {
            throw new IllegalArgumentException("客户问答输入、调用额度、并发或超时配置无效");
        }
    }

    private static boolean between(Duration value, Duration min, Duration max) {
        return value != null && value.compareTo(min) >= 0 && value.compareTo(max) <= 0;
    }
}
