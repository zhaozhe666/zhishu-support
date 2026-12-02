package com.zhishu.support.ticket.service;

import com.zhishu.support.audit.AuditAction;
import com.zhishu.support.audit.AuditService;
import com.zhishu.support.audit.AuditTargetType;
import com.zhishu.support.auth.security.LoginUser;
import com.zhishu.support.ticket.dto.CreateTicketRequest;
import com.zhishu.support.ticket.dto.TicketDetailResponse;
import com.zhishu.support.ticket.dto.TicketHistoryResponse;
import com.zhishu.support.ticket.dto.TicketListItem;
import com.zhishu.support.ticket.dto.TicketMessageResponse;
import com.zhishu.support.ticket.dto.TicketPageQuery;
import com.zhishu.support.ticket.dto.TicketPageResponse;
import com.zhishu.support.ticket.entity.Ticket;
import com.zhishu.support.ticket.entity.TicketHistory;
import com.zhishu.support.ticket.entity.TicketMessage;
import com.zhishu.support.ticket.enums.TicketCategory;
import com.zhishu.support.ticket.enums.TicketChangeType;
import com.zhishu.support.ticket.enums.TicketOperatorSource;
import com.zhishu.support.ticket.enums.TicketPriority;
import com.zhishu.support.ticket.enums.TicketSenderType;
import com.zhishu.support.ticket.enums.TicketStatus;
import com.zhishu.support.ticket.mapper.TicketHistoryMapper;
import com.zhishu.support.ticket.mapper.TicketMapper;
import com.zhishu.support.ticket.mapper.TicketMapper.AutoCloseCandidate;
import com.zhishu.support.ticket.mapper.TicketMessageMapper;
import com.zhishu.support.ticket.service.TicketStateMachine.Action;
import com.zhishu.support.ticket.suggestion.TicketAiSuggestionFeedbackService;
import com.zhishu.support.user.entity.AppUser;
import com.zhishu.support.user.mapper.AppUserMapper;
import com.zhishu.support.user.mapper.UserRoleMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class TicketService {

    private static final String AUTO_CLOSE_REASON = "客户 72 小时未回应，系统自动关闭";

    private final TicketMapper ticketMapper;
    private final TicketHistoryMapper historyMapper;
    private final TicketMessageMapper messageMapper;
    private final AppUserMapper appUserMapper;
    private final UserRoleMapper userRoleMapper;
    private final TicketAiSuggestionFeedbackService suggestionFeedback;
    private final AuditService auditService;

    public TicketService(TicketMapper ticketMapper, TicketHistoryMapper historyMapper,
                         TicketMessageMapper messageMapper, AppUserMapper appUserMapper,
                         UserRoleMapper userRoleMapper, TicketAiSuggestionFeedbackService suggestionFeedback,
                         AuditService auditService) {
        this.ticketMapper = ticketMapper;
        this.historyMapper = historyMapper;
        this.messageMapper = messageMapper;
        this.appUserMapper = appUserMapper;
        this.userRoleMapper = userRoleMapper;
        this.suggestionFeedback = suggestionFeedback;
        this.auditService = auditService;
    }

    @Transactional
    public TicketDetailResponse create(LoginUser user, CreateTicketRequest request) {
        if (!ReadScope.from(user).customer()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅客户可创建工单");
        }
        if (request.category() == TicketCategory.OTHER && request.categoryCustomName() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "选择其他分类时必须填写自定义分类名称");
        }
        if (request.category() != TicketCategory.OTHER && request.categoryCustomName() != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "固定分类不能填写自定义分类名称");
        }
        Ticket ticket = new Ticket();
        ticket.setProduct(request.product());
        ticket.setCategory(request.category());
        ticket.setCategoryCustomName(request.categoryCustomName());
        ticket.setTitle(request.title());
        ticket.setDescription(request.description());
        ticket.setPriority(TicketPriority.valueOf(request.priority()));
        ticket.setCustomerId(user.userId());
        ticketMapper.insert(ticket);
        // 审计以数据库实际生成的工单号和初始状态为准。
        Ticket saved = ticketMapper.selectById(ticket.getId());
        auditService.logSuccessInTransaction(user.userId(), AuditAction.CREATE_TICKET, AuditTargetType.TICKET,
                saved.getId(), Map.of("ticketNo", saved.getTicketNo(), "status", saved.getStatus().name()));
        return toDetail(saved);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TicketPageResponse list(LoginUser user, TicketPageQuery query) {
        ReadScope scope = ReadScope.from(user);
        long total = ticketMapper.countVisible(scope.userId(), scope.admin(), scope.customer(), scope.agent());
        List<TicketListItem> items = query.offset() >= total ? List.of() : ticketMapper.selectVisiblePage(
                        scope.userId(), scope.admin(), scope.customer(), scope.agent(), query.size(), query.offset())
                .stream().map(TicketService::toListItem).toList();
        return new TicketPageResponse(items, query.page(), query.size(), total);
    }

    public TicketDetailResponse get(LoginUser user, long id) {
        return toDetail(requireVisibleTicket(user, id));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketDetailResponse assign(LoginUser admin, long id, long assigneeId) {
        if (!ReadScope.from(admin).admin()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅管理员可分配工单");
        }
        Ticket ticket = requireVisibleTicket(admin, id);
        TicketStatus nextStatus = requireTransition(ticket, Action.ASSIGN);
        if (ticket.getAssigneeId() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "工单已有负责人，不能重复指派");
        }
        // 共享锁阻止期间的角色替换和账号状态更新，同时允许其他事务插入引用该用户的记录。
        AppUser assignee = appUserMapper.selectByIdForShare(assigneeId);
        if (assignee == null || !"ENABLED".equals(assignee.getStatus())
                || userRoleMapper.selectRolesByUserId(assigneeId).stream().noneMatch(role -> "AGENT".equals(role.getCode()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "负责人必须是存在、启用且具有 AGENT 角色的用户");
        }

        Ticket updated = applyTransition(ticket, nextStatus, assigneeId, admin.userId());

        // 工单分配审计 - 在同一事务中记录
        auditService.logSuccessInTransaction(
                admin.userId(),
                AuditAction.ASSIGN_TICKET,
                AuditTargetType.TICKET,
                id,
                Map.of(
                        "ticketNo", ticket.getTicketNo(),
                        "assigneeId", assigneeId,
                        "fromStatus", ticket.getStatus().name(),
                        "toStatus", nextStatus.name()
                )
        );

        return toDetail(updated);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketDetailResponse start(LoginUser user, long id) {
        Ticket ticket = requireVisibleTicket(user, id);
        if (!ReadScope.from(user).isAssignedAgent(ticket)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅负责客服可开始处理工单");
        }
        TicketStatus nextStatus = requireTransition(ticket, Action.START);
        return toDetail(applyTransition(ticket, nextStatus, ticket.getAssigneeId(), user.userId()));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketMessageResponse sendMessage(LoginUser user, long id, String content, Long suggestionId) {
        Ticket ticket = requireVisibleTicket(user, id);
        ReadScope scope = ReadScope.from(user);
        boolean assignedAgent = scope.isAssignedAgent(ticket);
        boolean creator = scope.isCreator(ticket);
        if (!assignedAgent && !creator) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅工单创建者或负责客服可发送消息");
        }

        // 同时是创建者和负责客服时，按当前状态允许的动作确定发送身份。
        boolean reply = assignedAgent && (!creator
                || TicketStateMachine.nextStatus(ticket.getStatus(), Action.REPLY).isPresent());
        if (suggestionId != null && !reply) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "客户补充不能关联 AI 建议");
        }
        Action action = reply ? Action.REPLY : Action.SUPPLEMENT;
        TicketStatus nextStatus = requireTransition(ticket, action);
        Ticket updated = applyTransition(ticket, nextStatus, ticket.getAssigneeId(), user.userId());

        // 状态的乐观更新先锁住工单行；反馈绑定与消息写入共享这个事务。
        if (suggestionId != null) {
            suggestionFeedback.bindToReply(user, id, suggestionId, content);
        }
        TicketMessage message = appendMessage(updated, user.userId(),
                reply ? TicketSenderType.AGENT : TicketSenderType.CUSTOMER, content, suggestionId);

        // 客服回复审计 - 在同一事务中记录
        if (reply) {
            Map<String, Object> detail = new HashMap<>();
            detail.put("ticketNo", ticket.getTicketNo());
            detail.put("messageId", message.getId());
            if (suggestionId != null) {
                detail.put("suggestionId", suggestionId);
            }
            auditService.logSuccessInTransaction(
                    user.userId(),
                    AuditAction.REPLY_TICKET,
                    AuditTargetType.TICKET,
                    id,
                    detail
            );
        } else {
            auditCustomerMessage(message, CustomerMessageTrigger.SUPPLEMENT);
        }
        return toMessageResponse(message, reply);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketDetailResponse confirm(LoginUser user, long id) {
        return toDetail(applyCreatorAction(user, id, Action.CONFIRM));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketDetailResponse reopen(LoginUser user, long id, String content) {
        Ticket updated = applyCreatorAction(user, id, Action.REOPEN);
        TicketMessage message = appendMessage(updated, user.userId(), TicketSenderType.CUSTOMER, content, null);
        auditCustomerMessage(message, CustomerMessageTrigger.REOPEN);
        return toDetail(updated);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean autoClose(AutoCloseCandidate candidate) {
        Ticket ticket = ticketMapper.selectById(candidate.id());
        if (ticket == null || ticket.getVersion() != candidate.version()) {
            return false;
        }
        return TicketStateMachine.nextStatus(ticket.getStatus(), Action.AUTO_CLOSE)
                .map(next -> persistTransition(ticket, next, ticket.getAssigneeId(), null,
                        candidate.autoCloseAt(), AUTO_CLOSE_REASON) != null)
                .orElse(false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TicketDetailResponse close(LoginUser user, long id) {
        Ticket ticket = requireVisibleTicket(user, id);
        ReadScope scope = ReadScope.from(user);
        if (!scope.admin() && !scope.isAssignedAgent(ticket)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅负责客服或管理员可关闭工单");
        }
        TicketStatus nextStatus = requireTransition(ticket, Action.CLOSE);
        return toDetail(applyTransition(ticket, nextStatus, ticket.getAssigneeId(), user.userId()));
    }

    private Ticket applyCreatorAction(LoginUser user, long id, Action action) {
        Ticket ticket = requireVisibleTicket(user, id);
        if (!ReadScope.from(user).isCreator(ticket)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "仅工单创建者可确认解决或重新打开工单");
        }
        TicketStatus nextStatus = requireTransition(ticket, action);
        return applyTransition(ticket, nextStatus, ticket.getAssigneeId(), user.userId());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<TicketMessageResponse> messages(LoginUser user, long id) {
        Ticket ticket = requireVisibleTicket(user, id);
        boolean showSuggestion = ReadScope.from(user).isAssignedAgent(ticket);
        return messageMapper.findByTicketId(id).stream().map(message -> toMessageResponse(message, showSuggestion)).toList();
    }

    private static TicketMessageResponse toMessageResponse(TicketMessage message, boolean showSuggestion) {
        return new TicketMessageResponse(message.getId(), message.getSenderId(), message.getSenderType(),
                message.getContent(), message.getCreatedAt(), showSuggestion ? message.getSuggestionId() : null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<TicketHistoryResponse> history(LoginUser user, long id) {
        requireVisibleTicket(user, id);
        return historyMapper.findByTicketId(id).stream()
                .map(entry -> new TicketHistoryResponse(entry.getId(), entry.getOperatorId(), entry.getOperatorSource(), entry.getChangeType(),
                        entry.getBeforeValue(), entry.getAfterValue(), entry.getRemark(), entry.getCreatedAt()))
                .toList();
    }

    private Ticket requireVisibleTicket(LoginUser user, long id) {
        Ticket ticket = ticketMapper.selectById(id);
        if (ticket == null || !ReadScope.from(user).canRead(ticket)) {
            // 对无权访问和不存在使用相同响应，避免暴露工单是否存在。
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "工单不存在");
        }
        return ticket;
    }

    private static TicketStatus requireTransition(Ticket ticket, Action action) {
        return TicketStateMachine.nextStatus(ticket.getStatus(), action)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT, "当前工单状态不允许执行此操作"));
    }

    private Ticket applyTransition(Ticket ticket, TicketStatus nextStatus, Long assigneeId, long operatorId) {
        Ticket updated = persistTransition(ticket, nextStatus, assigneeId, operatorId, null, null);
        if (updated == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "工单已被其他请求更新，请刷新后重试");
        }
        return updated;
    }

    private Ticket persistTransition(Ticket ticket, TicketStatus nextStatus, Long assigneeId, Long operatorId,
                                     OffsetDateTime expectedDeadline, String remark) {
        if (ticketMapper.updateWorkflow(ticket.getId(), ticket.getVersion(), ticket.getStatus(),
                nextStatus, assigneeId, expectedDeadline) == 0) {
            return null;
        }
        Ticket updated = ticketMapper.selectById(ticket.getId());
        OffsetDateTime changedAt = updated.getUpdatedAt();
        if (!Objects.equals(ticket.getAssigneeId(), assigneeId)) {
            appendHistory(ticket.getId(), operatorId, TicketChangeType.ASSIGNEE,
                    Objects.toString(ticket.getAssigneeId(), null), Objects.toString(assigneeId, null), changedAt, null);
        }
        if (!ticket.getStatus().equals(nextStatus)) {
            appendHistory(ticket.getId(), operatorId, TicketChangeType.STATUS,
                    ticket.getStatus().name(), nextStatus.name(), changedAt, remark);

            // 工单状态变更审计 - 在同一事务中记录
            Map<String, Object> detail = new HashMap<>();
            detail.put("ticketNo", ticket.getTicketNo());
            detail.put("fromStatus", ticket.getStatus().name());
            detail.put("toStatus", nextStatus.name());
            if (operatorId == null) {
                detail.put("trigger", "AUTO_CLOSE");
            }
            auditService.logSuccessInTransaction(
                    operatorId,
                    AuditAction.CHANGE_TICKET_STATUS,
                    AuditTargetType.TICKET,
                    ticket.getId(),
                    detail
            );
        }
        return updated;
    }

    private void appendHistory(long ticketId, Long operatorId, TicketChangeType type,
                               String beforeValue, String afterValue, OffsetDateTime changedAt, String remark) {
        TicketHistory entry = new TicketHistory();
        entry.setTicketId(ticketId);
        entry.setOperatorId(operatorId);
        entry.setOperatorSource(operatorId == null ? TicketOperatorSource.SYSTEM : TicketOperatorSource.USER);
        entry.setChangeType(type);
        entry.setBeforeValue(beforeValue);
        entry.setAfterValue(afterValue);
        entry.setCreatedAt(changedAt);
        entry.setRemark(remark);
        historyMapper.insert(entry);
    }

    private enum CustomerMessageTrigger { SUPPLEMENT, REOPEN }

    private void auditCustomerMessage(TicketMessage message, CustomerMessageTrigger trigger) {
        auditService.logSuccessInTransaction(message.getSenderId(), AuditAction.ADD_CUSTOMER_MESSAGE,
                AuditTargetType.TICKET, message.getTicketId(), Map.of("messageId", message.getId(), "trigger", trigger.name()));
    }

    private TicketMessage appendMessage(Ticket updated, long senderId, TicketSenderType senderType, String content,
                                        Long suggestionId) {
        TicketMessage message = new TicketMessage();
        message.setTicketId(updated.getId());
        message.setSenderId(senderId);
        message.setSenderType(senderType);
        message.setContent(content);
        message.setSuggestionId(suggestionId);
        message.setCreatedAt(updated.getUpdatedAt());
        messageMapper.insert(message);
        return message;
    }

    private static TicketListItem toListItem(Ticket ticket) {
        return new TicketListItem(ticket.getId(), ticket.getTicketNo(), ticket.getProduct(), ticket.getCategory(),
                ticket.getCategoryCustomName(), ticket.getTitle(), ticket.getPriority(), ticket.getStatus(), ticket.getCustomerId(),
                ticket.getAssigneeId(), ticket.getCreatedAt(), ticket.getUpdatedAt());
    }

    private static TicketDetailResponse toDetail(Ticket ticket) {
        return new TicketDetailResponse(ticket.getId(), ticket.getTicketNo(), ticket.getProduct(), ticket.getCategory(),
                ticket.getCategoryCustomName(), ticket.getTitle(), ticket.getDescription(), ticket.getPriority(), ticket.getStatus(),
                ticket.getCustomerId(), ticket.getAssigneeId(), ticket.getCreatedAt(), ticket.getUpdatedAt());
    }

    private record ReadScope(Long userId, boolean admin, boolean customer, boolean agent) {
        static ReadScope from(LoginUser user) {
            return new ReadScope(user.userId(), user.roles().contains("ADMIN"),
                    user.roles().contains("CUSTOMER"), user.roles().contains("AGENT"));
        }

        boolean canRead(Ticket ticket) {
            return admin || isCreator(ticket) || isAssignedAgent(ticket);
        }

        boolean isCreator(Ticket ticket) {
            return customer && Objects.equals(userId, ticket.getCustomerId());
        }

        boolean isAssignedAgent(Ticket ticket) {
            return agent && Objects.equals(userId, ticket.getAssigneeId());
        }
    }
}
