package com.zhishu.support.ticket.service;

import com.zhishu.support.ticket.enums.TicketStatus;

import java.util.Optional;

import static com.zhishu.support.ticket.enums.TicketStatus.*;

public final class TicketStateMachine {

    private TicketStateMachine() {
    }

    public enum Action {
        ASSIGN,
        START,
        REPLY,
        SUPPLEMENT,
        CONFIRM,
        CLOSE,
        AUTO_CLOSE,
        REOPEN
    }

    public static Optional<TicketStatus> nextStatus(TicketStatus current, Action action) {
        // 仅定义设计文档中的流转规则。操作权限和对外接口由各业务动作负责。
        return Optional.ofNullable(switch (action) {
            case ASSIGN -> current == PENDING_ASSIGNMENT ? PENDING : null;
            case START -> current == PENDING ? IN_PROGRESS : null;
            case REPLY -> current == IN_PROGRESS ? WAITING_CUSTOMER : null;
            case SUPPLEMENT -> current == WAITING_CUSTOMER ? IN_PROGRESS : null;
            case CONFIRM -> current == WAITING_CUSTOMER ? RESOLVED : null;
            case CLOSE -> current == RESOLVED ? CLOSED : null;
            case AUTO_CLOSE -> current == WAITING_CUSTOMER ? CLOSED : null;
            case REOPEN -> current == RESOLVED ? IN_PROGRESS : null;
        });
    }
}
