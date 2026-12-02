package com.zhishu.support.assistant;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static com.zhishu.support.assistant.CustomerAssistantGatewayManualIT.ChatOutcome.ANSWERED;
import static com.zhishu.support.assistant.CustomerAssistantGatewayManualIT.ChatOutcome.NO_MATCH;
import static com.zhishu.support.assistant.CustomerAssistantGatewayManualIT.ChatOutcome.NO_VALID_REPLY;
import static com.zhishu.support.assistant.CustomerAssistantGatewayManualIT.classify;
import static com.zhishu.support.assistant.CustomerAssistantGatewayManualIT.verifiedAbstention;
import static org.assertj.core.api.Assertions.assertThat;

class CustomerAssistantGatewayEvidenceTests {
    private final CustomerModelReply decoder = new CustomerModelReply(new ObjectMapper());

    @Test
    void noMatchWithoutChatOrWithAChatAnswerIsNotModelAbstention() {
        assertThat(verifiedAbstention("NO_MATCH", true, List.of())).isFalse();
        var answer = classify(decoder, """
                {"status":"ANSWERED","answer":"合成答案","sourceNumbers":[1]}
                """, 1);
        assertThat(answer).isEqualTo(ANSWERED);
        assertThat(verifiedAbstention("NO_MATCH", true, List.of(answer))).isFalse();
    }

    @Test
    void onlyExplicitValidModelAbstentionAndMatchingHttpResultCount() {
        var abstained = classify(decoder, """
                {"status":"NO_MATCH"}
                """, 1);
        var invalid = classify(decoder, """
                {"status":"NO_MATCH","extra":"非法额外字段"}
                """, 1);
        assertThat(abstained).isEqualTo(NO_MATCH);
        assertThat(invalid).isEqualTo(NO_VALID_REPLY);
        assertThat(verifiedAbstention("NO_MATCH", true, List.of(abstained))).isTrue();
        assertThat(verifiedAbstention("NO_MATCH", false, List.of(abstained))).isFalse();
        assertThat(verifiedAbstention("ANSWERED", true, List.of(abstained))).isFalse();
        assertThat(verifiedAbstention("NO_MATCH", true, List.of(invalid))).isFalse();
    }
}
