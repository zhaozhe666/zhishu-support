package com.zhishu.support.assistant;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Ticker;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

@Component
@EnableScheduling
@EnableConfigurationProperties(CustomerConversationProperties.class)
class CaffeineCustomerConversationStore implements CustomerConversationStore {
    private final CustomerConversationProperties config;
    // 以账号为键，因此归属检查、替换和容量检查只需要一把短时锁，无需辅助索引。
    private final Cache<Long, Session> sessions;

    @Autowired
    CaffeineCustomerConversationStore(CustomerConversationProperties config) {
        this(config, Ticker.systemTicker());
    }

    CaffeineCustomerConversationStore(CustomerConversationProperties config, Ticker ticker) {
        this.config = config;
        sessions = Caffeine.newBuilder().ticker(ticker).executor(Runnable::run)
                .expireAfterWrite(config.idleTimeout()).build();
    }

    @Override
    public synchronized Turn begin(long accountId, UUID conversationId,
                                   Supplier<CustomerAssistantAdmission.Permit> acquire) {
        var current = sessions.getIfPresent(accountId);
        boolean opening = conversationId == null;
        if (!opening) {
            requireActive(current, conversationId);
            if (current.pending != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "会话正在处理上一条消息");
            }
        } else if (current == null && sessions.estimatedSize() >= config.maxActive()) {
            sessions.cleanUp();
            if (sessions.estimatedSize() >= config.maxActive()) {
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "客户会话容量已满，请稍后重试");
            }
        }
        var permit = acquire.get();
        var turn = new Turn(accountId, opening ? UUID.randomUUID() : conversationId,
                opening ? List.of() : current.history, opening, permit);
        // 仅在共享准入通过后重新写入并刷新到期时间。模型调用在锁外进行。
        // 先删旧节点，避免 Caffeine 合并短间隔写入而沿用原写入时间。
        if (current != null) {
            sessions.invalidate(accountId);
        }
        sessions.put(accountId, new Session(turn));
        return turn;
    }

    @Override
    public synchronized void complete(Turn turn, String question) {
        var current = requirePending(turn);
        current.history = recentMessages(turn.history(), question);
        current.pending = null;
    }

    @Override
    public synchronized void fail(Turn turn) {
        var current = requirePending(turn);
        if (turn.opening()) {
            sessions.invalidate(turn.accountId());
        } else {
            current.pending = null;
        }
    }

    @Override
    public synchronized void end(long accountId, UUID conversationId) {
        requireActive(sessions.getIfPresent(accountId), conversationId);
        sessions.invalidate(accountId);
    }

    @Scheduled(fixedDelayString = "${app.customer-assistant.conversation.cleanup-interval}")
    synchronized void cleanUp() {
        sessions.cleanUp();
    }

    private Session requirePending(Turn turn) {
        var current = sessions.getIfPresent(turn.accountId());
        requireActive(current, turn.id());
        if (current.pending != turn) {
            throw missing();
        }
        return current;
    }

    private static void requireActive(Session current, UUID id) {
        if (current == null || !current.id.equals(id)) {
            throw missing();
        }
    }

    private static ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "会话不存在或已失效");
    }

    private List<String> recentMessages(List<String> history, String question) {
        var messages = new ArrayList<>(history);
        messages.add(question);
        int remaining = config.maxHistoryLength();
        int start = messages.size();
        while (start > 0 && messages.size() - start < config.maxMessages()) {
            int length = messages.get(start - 1).length();
            if (length > remaining) {
                break;
            }
            remaining -= length;
            start--;
        }
        return List.copyOf(messages.subList(start, messages.size()));
    }

    private static final class Session {
        final UUID id;
        List<String> history;
        Turn pending;

        Session(Turn turn) {
            id = turn.id();
            history = turn.history();
            pending = turn;
        }
    }
}
