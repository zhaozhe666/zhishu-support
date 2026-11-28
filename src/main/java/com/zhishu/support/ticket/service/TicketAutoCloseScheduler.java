package com.zhishu.support.ticket.service;

import com.zhishu.support.ticket.mapper.TicketMapper;
import com.zhishu.support.ticket.mapper.TicketMapper.AutoCloseCandidate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "app.ticket.auto-close.enabled", havingValue = "true", matchIfMissing = true)
public class TicketAutoCloseScheduler {

    private static final Logger log = LoggerFactory.getLogger(TicketAutoCloseScheduler.class);

    private final TicketMapper ticketMapper;
    private final TicketService ticketService;
    private final int batchSize;

    public TicketAutoCloseScheduler(TicketMapper ticketMapper, TicketService ticketService,
                                    @Value("${app.ticket.auto-close.batch-size:100}") int batchSize) {
        if (batchSize < 1) {
            throw new IllegalArgumentException("app.ticket.auto-close.batch-size 必须大于 0");
        }
        this.ticketMapper = ticketMapper;
        this.ticketService = ticketService;
        this.batchSize = batchSize;
    }

    @Scheduled(fixedDelayString = "${app.ticket.auto-close.scan-interval:PT1M}")
    public void closeDueTickets() {
        OffsetDateTime cutoff = ticketMapper.databaseTime();
        AutoCloseCandidate after = null;
        List<AutoCloseCandidate> batch;
        do {
            batch = ticketMapper.findDueForAutoClose(cutoff, after, batchSize);
            for (AutoCloseCandidate candidate : batch) {
                try {
                    // 每张工单在独立事务提交；失败的工单留待下一轮扫描重试。
                    ticketService.autoClose(candidate);
                } catch (RuntimeException ex) {
                    log.warn("系统自动关闭工单 {} 失败，将在下一轮扫描重试", candidate.id(), ex);
                }
                after = candidate;
            }
        } while (batch.size() == batchSize);
    }
}
