package com.zhishu.support.ticket.suggestion;

import java.time.OffsetDateTime;
import java.util.List;

record TicketAiSuggestion(long id, long ticketId, long generatorId, Result result, String content,
                          String embeddingModel, String chatModel, int topK, double threshold,
                          OffsetDateTime createdAt, TicketAiSuggestionFeedbackService.Feedback feedback,
                          OffsetDateTime feedbackAt, Long feedbackBy, List<Citation> citations) {
    TicketAiSuggestion {
        citations = List.copyOf(citations);
    }

    enum Result { GENERATED, NO_MATCH }

    record Citation(int order, long documentId, String documentName, long chunkId, int chunkIndex,
                    List<String> headingPath, Integer pageNumber, String excerpt, double score) {
        Citation {
            headingPath = List.copyOf(headingPath);
        }
    }

    record Page(int page, int size, long total, List<TicketAiSuggestion> items) {}
}
