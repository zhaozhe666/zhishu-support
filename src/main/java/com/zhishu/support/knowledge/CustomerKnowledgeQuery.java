package com.zhishu.support.knowledge;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.SQLException;
import java.time.Duration;
import java.util.function.Supplier;

/** Short, customer-only PostgreSQL read. Never wraps a model call. */
@Component
public class CustomerKnowledgeQuery {
    private final TransactionTemplate read;
    private final JdbcTemplate jdbc;

    CustomerKnowledgeQuery(PlatformTransactionManager manager, JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        read = new TransactionTemplate(manager);
        read.setReadOnly(true);
        read.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public <T> T execute(Supplier<Duration> remaining, Supplier<T> select) {
        remainingMillis(remaining); // 已耗尽时不借连接。
        return read.execute(status -> {
            // 连接获取不受该设置控制；借到连接后再取值，不能给 SELECT 已花掉的时间。
            long millis = remainingMillis(remaining);
            jdbc.queryForObject("SELECT set_config('statement_timeout', ?, true)", String.class, millis + "ms");
            remainingMillis(remaining); // 设置过程中耗尽预算，也不再发送查询。
            try {
                return select.get();
            } catch (RuntimeException failure) {
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    // PostgreSQL 对 statement_timeout 和显式取消使用同一 SQLSTATE；
                    // 仅在本次带预算的 SELECT 里把 query_canceled 当作 504。
                    if (cause instanceof SQLException sql && "57014".equals(sql.getSQLState())) {
                        throw timedOut();
                    }
                }
                throw failure;
            }
        });
    }

    private static long remainingMillis(Supplier<Duration> remaining) {
        long millis = remaining.get().toMillis();
        if (millis < 1) {
            // PostgreSQL 的 0 是关闭超时，不得把不足 1ms 的预算传为 0。
            throw timedOut();
        }
        return millis;
    }

    private static ResponseStatusException timedOut() {
        return new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT, "客户问答调用超时，请稍后重试");
    }
}
