package com.zhishu.support.assistant;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.common.config.OpenApiConfig;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/customer-assistant")
@SecurityRequirement(name = OpenApiConfig.BEARER_SCHEME)
class CustomerAssistantController {
    private final CustomerAssistantService assistant;

    CustomerAssistantController(CustomerAssistantService assistant) {
        this.assistant = assistant;
    }

    @Operation(summary = "客户单轮问答", description = "仅 CUSTOMER 可用；资料不足时提示客户提交工单，不会自动建单。")
    @PostMapping("/ask")
    public CustomerAnswer ask(@AuthenticationPrincipal LoginUser user, @Valid @RequestBody AskRequest request) {
        return assistant.ask(user.userId(), readQuestion(request.question()));
    }

    @Operation(summary = "发送客户会话消息", description = "仅 CUSTOMER 可用；省略会话 ID 开启新会话。")
    @PostMapping("/conversations/messages")
    public ConversationResponse message(@AuthenticationPrincipal LoginUser user, @Valid @RequestBody MessageRequest request) {
        var id = request.conversationId();
        if (id != null && !id.isString()) {
            throw invalidId();
        }
        var exchange = assistant.message(user.userId(), readQuestion(request.question()), id == null ? null : readId(id.asString()));
        var answer = exchange.answer();
        return new ConversationResponse(answer.result(), answer.answer(), answer.sources(), answer.message(), exchange.conversationId());
    }

    @Operation(summary = "结束客户会话", description = "仅 CUSTOMER 可用；只结束当前账号的活动会话。")
    @DeleteMapping("/conversations/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void end(@AuthenticationPrincipal LoginUser user, @PathVariable String id) {
        assistant.end(user.userId(), readId(id));
    }

    private static String readQuestion(JsonNode question) {
        if (!question.isString()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "问题必须为字符串");
        }
        return question.asString();
    }

    private static UUID readId(String raw) {
        UUID id;
        try {
            id = UUID.fromString(raw);
        } catch (IllegalArgumentException failure) {
            throw invalidId();
        }
        if (!id.toString().equalsIgnoreCase(raw)) {
            throw invalidId();
        }
        return id;
    }

    private static ResponseStatusException invalidId() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "会话 ID 必须为 UUID 字符串");
    }

    record AskRequest(@NotNull(message = "问题不能为空")
                      @Schema(type = "string", description = "长度上限由客户问答配置决定，默认 1000 个 Java 字符单元") JsonNode question) {
    }

    record MessageRequest(@NotNull(message = "问题不能为空")
                          @Schema(type = "string", description = "长度上限与单轮问答一致") JsonNode question,
                          @Schema(type = "string", format = "uuid", description = "省略时开启新会话") JsonNode conversationId) {
    }

    record ConversationResponse(CustomerAnswer.Result result, String answer, List<CustomerAnswer.Source> sources,
                                String message, UUID conversationId) {
    }
}
