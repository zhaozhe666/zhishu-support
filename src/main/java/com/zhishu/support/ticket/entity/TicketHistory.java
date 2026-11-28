package com.zhishu.support.ticket.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.zhishu.support.ticket.enums.TicketChangeType;
import com.zhishu.support.ticket.enums.TicketOperatorSource;

import java.time.OffsetDateTime;

@TableName("ticket_history")
public class TicketHistory {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long ticketId;

    private Long operatorId;

    private TicketOperatorSource operatorSource;

    private TicketChangeType changeType;

    private String beforeValue;

    private String afterValue;

    private String remark;

    private OffsetDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getTicketId() {
        return ticketId;
    }

    public void setTicketId(Long ticketId) {
        this.ticketId = ticketId;
    }

    public Long getOperatorId() {
        return operatorId;
    }

    public void setOperatorId(Long operatorId) {
        this.operatorId = operatorId;
    }

    public TicketOperatorSource getOperatorSource() {
        return operatorSource;
    }

    public void setOperatorSource(TicketOperatorSource operatorSource) {
        this.operatorSource = operatorSource;
    }

    public TicketChangeType getChangeType() {
        return changeType;
    }

    public void setChangeType(TicketChangeType changeType) {
        this.changeType = changeType;
    }

    public String getBeforeValue() {
        return beforeValue;
    }

    public void setBeforeValue(String beforeValue) {
        this.beforeValue = beforeValue;
    }

    public String getAfterValue() {
        return afterValue;
    }

    public void setAfterValue(String afterValue) {
        this.afterValue = afterValue;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
