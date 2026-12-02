package com.zhishu.support.assistant;

import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

interface CustomerConversationStore {
    Turn begin(long accountId, UUID conversationId, Supplier<CustomerAssistantAdmission.Permit> acquire);

    void complete(Turn turn, String question);

    void fail(Turn turn);

    void end(long accountId, UUID conversationId);

    record Turn(long accountId, UUID id, List<String> history, boolean opening, CustomerAssistantAdmission.Permit permit) {
    }
}
