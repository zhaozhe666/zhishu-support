package com.zhishu.support.ticket;

import com.zhishu.support.ticket.enums.TicketStatus;
import com.zhishu.support.ticket.service.TicketStateMachine;
import com.zhishu.support.ticket.service.TicketStateMachine.Action;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Map;

import static com.zhishu.support.ticket.enums.TicketStatus.*;
import static org.assertj.core.api.Assertions.assertThat;

class TicketStateMachineTests {

    private static final Map<Action, Transition> RULES = Map.of(
            Action.ASSIGN, new Transition(PENDING_ASSIGNMENT, PENDING),
            Action.START, new Transition(PENDING, IN_PROGRESS),
            Action.REPLY, new Transition(IN_PROGRESS, WAITING_CUSTOMER),
            Action.SUPPLEMENT, new Transition(WAITING_CUSTOMER, IN_PROGRESS),
            Action.CONFIRM, new Transition(WAITING_CUSTOMER, RESOLVED),
            Action.CLOSE, new Transition(RESOLVED, CLOSED),
            Action.AUTO_CLOSE, new Transition(WAITING_CUSTOMER, CLOSED),
            Action.REOPEN, new Transition(RESOLVED, IN_PROGRESS));

    @ParameterizedTest
    @EnumSource(Action.class)
    void acceptsOnlyTheDocumentedSourceStateForEachAction(Action action) {
        Transition rule = RULES.get(action);
        assertThat(TicketStateMachine.nextStatus(rule.from(), action)).contains(rule.to());
        for (TicketStatus status : TicketStatus.values()) {
            if (status != rule.from()) {
                assertThat(TicketStateMachine.nextStatus(status, action)).as("%s in %s", action, status).isEmpty();
            }
        }
    }

    private record Transition(TicketStatus from, TicketStatus to) {
    }
}
