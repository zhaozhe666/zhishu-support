package com.zhishu.support.ticket.suggestion;

import com.zhishu.support.common.chat.ChatCompletionsClient.Settings;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("app.ticket.ai-suggestions")
record TicketAiSuggestionProperties(Retrieval retrieval, Settings chat) {
    record Retrieval(int topK, double minScore) {
        Retrieval {
            if (topK < 1 || topK > 50 || !Double.isFinite(minScore) || minScore < -1 || minScore > 1) {
                throw new IllegalArgumentException("工单 AI 建议检索参数无效：TopK 必须为 1～50，相似度必须为 -1～1");
            }
        }
    }
}
