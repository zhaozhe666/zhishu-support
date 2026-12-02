package com.zhishu.support.assistant;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CustomerConversationContextTests {
    @Test
    void usesOnlyTheLatestRecognizableTopicForShortFollowUps() {
        var context = CustomerConversationContext.resolve("那，要等多久？",
                List.of("怎么申请退款？", "怎么重置密码？", "然后呢？"));
        assertThat(context.topic()).isEqualTo("怎么重置密码？");
        assertThat(context.retrievalText()).isEqualTo("怎么重置密码？\n那，要等多久？");
    }

    @Test
    void keepsExplicitAndUnrecognizedQuestionsIndependentAndRespectsRetrievalLimit() {
        var history = List.of("怎么重置密码？");
        assertThat(CustomerConversationContext.resolve("那，怎么申请退款？", history).retrievalText())
                .isEqualTo("那，怎么申请退款？");
        assertThat(CustomerConversationContext.resolve("那第二项有什么例外？", history).topic()).isNull();
        assertThat(CustomerConversationContext.resolve("然后呢？", List.of("那要等多久？")).topic()).isNull();
        assertThat(CustomerConversationContext.resolve("然后呢？", List.of("密".repeat(10_000))).topic()).isNull();
    }
}
