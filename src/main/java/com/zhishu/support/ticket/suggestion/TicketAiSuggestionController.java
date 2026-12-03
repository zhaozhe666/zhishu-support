package com.zhishu.support.ticket.suggestion;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.common.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Positive;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/tickets/{id}/ai-suggestions")
@SecurityRequirement(name = OpenApiConfig.BEARER_SCHEME)
class TicketAiSuggestionController {
    private final TicketAiSuggestionService suggestions;

    TicketAiSuggestionController(TicketAiSuggestionService suggestions) {
        this.suggestions = suggestions;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @Operation(summary = "生成工单 AI 回复建议", description = "仅当前负责客服、工单处于可回复状态时可调用。记录草稿或 NO_MATCH，不改变状态、不发送回复。")
    public TicketAiSuggestion generate(@AuthenticationPrincipal LoginUser user, @PathVariable @Positive long id) {
        return suggestions.generate(user, id);
    }

    @GetMapping
    @Operation(summary = "查询工单 AI 建议历史", description = "仅当前负责客服可查看内部草稿及知识摘录，按生成时间和 ID 倒序分页。")
    public TicketAiSuggestion.Page history(@AuthenticationPrincipal LoginUser user, @PathVariable @Positive long id,
                                         @RequestParam(defaultValue = "1") @Positive int page,
                                         @RequestParam(defaultValue = "20") @Positive @Max(100) int size) {
        return suggestions.history(user, id, page, size);
    }
}
