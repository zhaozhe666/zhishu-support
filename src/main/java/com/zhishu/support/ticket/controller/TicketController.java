package com.zhishu.support.ticket.controller;

import com.zhishu.support.common.security.LoginUser;
import com.zhishu.support.common.config.OpenApiConfig;
import com.zhishu.support.ticket.dto.AssignTicketRequest;
import com.zhishu.support.ticket.dto.CreateTicketMessageRequest;
import com.zhishu.support.ticket.dto.CreateTicketRequest;
import com.zhishu.support.ticket.dto.ReopenTicketRequest;
import com.zhishu.support.ticket.dto.TicketDetailResponse;
import com.zhishu.support.ticket.dto.TicketHistoryResponse;
import com.zhishu.support.ticket.dto.TicketMessageResponse;
import com.zhishu.support.ticket.dto.TicketPageQuery;
import com.zhishu.support.ticket.dto.TicketPageResponse;
import com.zhishu.support.ticket.service.TicketService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Positive;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.List;

@Tag(name = "工单", description = "工单创建、查询、处理和消息")
@SecurityRequirement(name = OpenApiConfig.BEARER_SCHEME)
@RestController
@RequestMapping("/api/tickets")
public class TicketController {

    private final TicketService ticketService;

    public TicketController(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    @Operation(summary = "创建工单", description = "仅 CUSTOMER 可创建；客户身份来自 JWT 认证。"
            + "工单号由数据库生成，初始状态为 PENDING_ASSIGNMENT，负责人为空。"
            + "请选择一个分类。固定分类省略 categoryCustomName 或传 null；"
            + "OTHER 必须提供自定义名称，去除首尾空白后为 1 至 100 个字符。description 始终必填。",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = CreateTicketRequest.class),
                            examples = {
                                    @ExampleObject(name = "固定分类", value = """
                                            {
                                              "product": "知枢智能服务",
                                              "category": "ACCOUNT_LOGIN",
                                              "title": "无法登录",
                                              "description": "输入凭据后页面报错",
                                              "priority": "MEDIUM"
                                            }
                                            """),
                                    @ExampleObject(name = "自定义分类", value = """
                                            {
                                              "product": "知枢智能服务",
                                              "category": "OTHER",
                                              "categoryCustomName": "数据迁移咨询",
                                              "title": "咨询迁移支持",
                                              "description": "请问如何将旧系统的工单导入新系统？",
                                              "priority": "MEDIUM"
                                            }
                                            """)
                            })))
    @ApiResponse(responseCode = "201", description = "工单已创建", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "请求参数或分类组合无效")
    @ApiResponse(responseCode = "403", description = "当前用户没有 CUSTOMER 角色")
    @PostMapping
    public ResponseEntity<TicketDetailResponse> create(@AuthenticationPrincipal LoginUser user,
                                                       @Valid @RequestBody CreateTicketRequest request) {
        TicketDetailResponse ticket = ticketService.create(user, request);
        return ResponseEntity.created(URI.create("/api/tickets/" + ticket.id())).body(ticket);
    }

    @Operation(summary = "分页查询可见工单", description = "CUSTOMER 看自己创建的，AGENT 看分配给自己的；"
            + "多角色取并集，ADMIN 看全部。按创建时间倒序，同一时间按 ID 倒序。")
    @GetMapping
    public TicketPageResponse list(@AuthenticationPrincipal LoginUser user,
                                    @Valid @ModelAttribute @ParameterObject TicketPageQuery query) {
        return ticketService.list(user, query);
    }

    @Operation(summary = "查询工单详情", description = "仅工单创建者（CUSTOMER）、负责客服（AGENT）或 ADMIN 可查看；"
            + "无权查看与工单不存在均返回 404。")
    @ApiResponse(responseCode = "200", description = "工单详情", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "工单不存在或当前用户不可见")
    @GetMapping("/{id}")
    public TicketDetailResponse get(@AuthenticationPrincipal LoginUser user,
                                    @Parameter(description = "工单内部 ID，不是展示用工单号")
                                    @PathVariable @Positive(message = "工单 ID 必须大于 0") long id) {
        return ticketService.get(user, id);
    }

    @Operation(summary = "首次指派工单", description = "仅 ADMIN 可操作。选定启用且具有 AGENT 角色的用户，"
            + "将待分配工单变为待处理，记录负责人和状态变化。")
    @ApiResponse(responseCode = "200", description = "已指派", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "请求参数错误或用户不符合客服资格")
    @ApiResponse(responseCode = "403", description = "当前用户没有 ADMIN 角色")
    @ApiResponse(responseCode = "404", description = "工单不存在")
    @ApiResponse(responseCode = "409", description = "当前状态不允许指派、已指派或工单已被并发更新")
    @PostMapping("/{id}/assign")
    public TicketDetailResponse assign(@AuthenticationPrincipal LoginUser user,
                                       @PathVariable @Positive(message = "工单 ID 必须大于 0") long id,
                                       @Valid @RequestBody AssignTicketRequest request) {
        return ticketService.assign(user, id, request.assigneeId());
    }

    @Operation(summary = "开始处理工单", description = "仅具有 AGENT 角色的当前负责人可操作。"
            + "将待处理工单变为处理中并记录状态变化。")
    @ApiResponse(responseCode = "200", description = "已开始处理", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "403", description = "工单可见，但当前用户不是负责客服")
    @ApiResponse(responseCode = "404", description = "工单不存在或当前用户不可见")
    @ApiResponse(responseCode = "409", description = "当前状态不允许开始处理或工单已被并发更新")
    @PostMapping("/{id}/start")
    public TicketDetailResponse start(@AuthenticationPrincipal LoginUser user,
                                      @PathVariable @Positive(message = "工单 ID 必须大于 0") long id) {
        return ticketService.start(user, id);
    }

    @Operation(summary = "查询工单变更历史", description = "沿用工单详情的资源归属校验。按记录时间和 ID 升序返回。")
    @ApiResponse(responseCode = "200", description = "工单变更历史", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "404", description = "工单不存在或当前用户不可见")
    @GetMapping("/{id}/history")
    public List<TicketHistoryResponse> history(@AuthenticationPrincipal LoginUser user,
                                               @PathVariable @Positive(message = "工单 ID 必须大于 0") long id) {
        return ticketService.history(user, id);
    }

    @Operation(summary = "发送工单消息", description = "负责客服在处理中回复后，工单进入待客户确认。"
            + "客服每次回复重新计算连续 72 小时的自动关闭期限。创建者补充后回到处理中并取消本轮期限。发送者和类型由服务端确定。仅客服正式回复可携带 suggestionId；关联后按正文判定采纳类型。",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = CreateTicketMessageRequest.class),
                            examples = {
                                    @ExampleObject(name = "客服回复", value = "{\"content\":\"已重置登录配置，请重试。\"}"),
                                    @ExampleObject(name = "关联 AI 建议", value = "{\"content\":\"请在登录页重设密码。\",\"suggestionId\":18}"),
                                    @ExampleObject(name = "客户补充", value = "{\"content\":\"重试后仍出现同样的提示。\"}")
                            })))
    @ApiResponse(responseCode = "201", description = "消息已保存，工单状态已更新", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "消息请求无效")
    @ApiResponse(responseCode = "403", description = "工单可见，但当前用户不能发送，或客户补充尝试关联建议")
    @ApiResponse(responseCode = "404", description = "工单不可见，或关联的 AI 建议不属于本工单")
    @ApiResponse(responseCode = "409", description = "当前状态不允许此消息动作，工单已被并发更新，或建议不可用/反馈冲突")
    @PostMapping("/{id}/messages")
    @ResponseStatus(HttpStatus.CREATED)
    public TicketMessageResponse sendMessage(@AuthenticationPrincipal LoginUser user,
                                             @PathVariable @Positive(message = "工单 ID 必须大于 0") long id,
                                             @Valid @RequestBody CreateTicketMessageRequest request) {
        return ticketService.sendMessage(user, id, request.content(), request.suggestionId());
    }

    @Operation(summary = "查询工单消息", description = "沿用工单详情的归属校验，按时间和 ID 升序返回；关联建议 ID 仅向当前负责客服展示。")
    @ApiResponse(responseCode = "200", description = "工单消息",
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                    array = @ArraySchema(schema = @Schema(implementation = TicketMessageResponse.class)),
                    examples = @ExampleObject(name = "消息列表", value = """
                            [
                              {
                                "id": 321,
                                "senderId": 42,
                                "senderType": "AGENT",
                                "content": "已重置登录配置，请重试。",
                                "createdAt": "2026-01-01T12:00:00Z"
                              }
                            ]
                            """)))
    @ApiResponse(responseCode = "404", description = "工单不存在或当前用户不可见")
    @GetMapping("/{id}/messages")
    public List<TicketMessageResponse> messages(@AuthenticationPrincipal LoginUser user,
                                                 @PathVariable @Positive(message = "工单 ID 必须大于 0") long id) {
        return ticketService.messages(user, id);
    }

    @Operation(summary = "客户确认解决", description = "仅工单创建者可确认。待客户确认的工单变为已解决，"
            + "确认会取消本轮自动关闭期限。此后可由创建者重新打开，或由负责客服、管理员关闭。无需请求体。")
    @ApiResponse(responseCode = "200", description = "已确认解决", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "403", description = "工单可见，但当前用户不是创建者")
    @ApiResponse(responseCode = "404", description = "工单不存在或当前用户不可见")
    @ApiResponse(responseCode = "409", description = "当前状态不允许确认或工单已被并发更新")
    @PostMapping("/{id}/confirm")
    public TicketDetailResponse confirm(@AuthenticationPrincipal LoginUser user,
                                        @PathVariable @Positive(message = "工单 ID 必须大于 0") long id) {
        return ticketService.confirm(user, id);
    }

    @Operation(summary = "客户重新打开工单", description = "仅工单创建者可重新打开已解决的工单。"
            + "必须提交说明，说明会保存为客户消息。工单回到处理中，保留原负责人。已关闭的工单无法重新打开。",
            requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(required = true,
                    content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                            schema = @Schema(implementation = ReopenTicketRequest.class),
                            examples = @ExampleObject(name = "客户重开说明",
                                    value = "{\"content\":\"更新后，原来的登录问题再次出现。\"}"))))
    @ApiResponse(responseCode = "200", description = "已重新打开并保存说明", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "400", description = "缺少说明或请求格式无效")
    @ApiResponse(responseCode = "403", description = "工单可见，但当前用户不是创建者")
    @ApiResponse(responseCode = "404", description = "工单不存在或当前用户不可见")
    @ApiResponse(responseCode = "409", description = "当前状态不允许重新打开或工单已被并发更新")
    @PostMapping("/{id}/reopen")
    public TicketDetailResponse reopen(@AuthenticationPrincipal LoginUser user,
                                       @PathVariable @Positive(message = "工单 ID 必须大于 0") long id,
                                       @Valid @RequestBody ReopenTicketRequest request) {
        return ticketService.reopen(user, id, request.content());
    }

    @Operation(summary = "客服或管理员关闭工单", description = "仅负责客服或管理员可关闭已解决的工单。"
            + "手动关闭是客户确认解决后的独立动作。待客户确认的工单满 72 小时未回应时，由后续定时扫描自动关闭。已关闭是终态。无需请求体。")
    @ApiResponse(responseCode = "200", description = "已关闭", useReturnTypeSchema = true)
    @ApiResponse(responseCode = "403", description = "工单可见，但当前用户不是负责客服或管理员")
    @ApiResponse(responseCode = "404", description = "工单不存在或当前用户不可见")
    @ApiResponse(responseCode = "409", description = "当前状态不允许关闭或工单已被并发更新")
    @PostMapping("/{id}/close")
    public TicketDetailResponse close(@AuthenticationPrincipal LoginUser user,
                                      @PathVariable @Positive(message = "工单 ID 必须大于 0") long id) {
        return ticketService.close(user, id);
    }
}
