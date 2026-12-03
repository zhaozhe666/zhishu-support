package com.zhishu.support.ticket.suggestion;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.common.config.OpenApiConfig;
import com.zhishu.support.ticket.dto.CreateTicketMessageRequest.ContentDeserializer;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.annotation.JsonDeserialize;

@RestController
@RequestMapping("/api/ai-suggestions/{id}/feedback")
@SecurityRequirement(name = OpenApiConfig.BEARER_SCHEME)
class TicketAiSuggestionFeedbackController {
    private final TicketAiSuggestionFeedbackService feedback;

    TicketAiSuggestionFeedbackController(TicketAiSuggestionFeedbackService feedback) {
        this.feedback = feedback;
    }

    @PostMapping
    @Operation(summary = "记录工单 AI 建议反馈", description = "仅当前负责客服可记录 ADOPTED、MODIFIED 或 DISCARDED。"
            + "相同反馈重复提交返回原结果，不同反馈返回 409；本接口不发送消息。")
    public TicketAiSuggestionFeedbackService.FeedbackResponse record(@AuthenticationPrincipal LoginUser user,
            @PathVariable @Positive long id, @Valid @RequestBody FeedbackRequest request) {
        return feedback.record(user, id, TicketAiSuggestionFeedbackService.Feedback.valueOf(request.feedback()));
    }

    record FeedbackRequest(@NotNull @Pattern(regexp = "ADOPTED|MODIFIED|DISCARDED")
                           @JsonDeserialize(using = ContentDeserializer.class) String feedback) {
        @JsonAnySetter
        public void rejectUnknownProperty(String name, Object value) {
            throw new IllegalArgumentException("反馈请求只接受 feedback");
        }
    }
}
