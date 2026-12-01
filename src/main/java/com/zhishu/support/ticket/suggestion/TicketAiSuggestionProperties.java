package com.zhishu.support.ticket.suggestion;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties("app.ticket.ai-suggestions")
record TicketAiSuggestionProperties(Retrieval retrieval, Chat chat) {
    record Retrieval(int topK, double minScore) {
        Retrieval {
            if (topK < 1 || topK > 50 || !Double.isFinite(minScore) || minScore < -1 || minScore > 1) {
                throw new IllegalArgumentException("工单 AI 建议检索参数无效：TopK 必须为 1～50，相似度必须为 -1～1");
            }
        }
    }

    record Chat(String endpoint, String model, String apiKey, Duration connectTimeout, Duration readTimeout) {
        Chat {
            if (!validTimeout(connectTimeout) || !validTimeout(readTimeout)) {
                throw new IllegalArgumentException("工单 AI 建议 Chat 超时必须为 1ms～5min");
            }
        }

        private static boolean validTimeout(Duration duration) {
            return duration != null && duration.compareTo(Duration.ofMillis(1)) >= 0
                    && duration.compareTo(Duration.ofMinutes(5)) <= 0;
        }

        @Override
        public String toString() {
            return "Chat[connectTimeout=" + connectTimeout + ", readTimeout=" + readTimeout + "]";
        }
    }
}
