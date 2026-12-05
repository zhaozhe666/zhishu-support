package com.zhishu.support.auth.persistence;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import java.time.OffsetDateTime;
import java.util.UUID;

@TableName("auth_session")
public class AuthSession {

    @TableId(type = IdType.INPUT)
    private UUID id;

    private Long userId;

    private OffsetDateTime createdAt;

    private OffsetDateTime lastActivityAt;

    private OffsetDateTime absoluteExpiresAt;

    private OffsetDateTime revokedAt;

    private String revokeReason;

    private Long rotationCounter;

    public UUID getId() {
        return id;
    }

    public void setId(UUID id) {
        this.id = id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public OffsetDateTime getLastActivityAt() {
        return lastActivityAt;
    }

    public void setLastActivityAt(OffsetDateTime lastActivityAt) {
        this.lastActivityAt = lastActivityAt;
    }

    public OffsetDateTime getAbsoluteExpiresAt() {
        return absoluteExpiresAt;
    }

    public void setAbsoluteExpiresAt(OffsetDateTime absoluteExpiresAt) {
        this.absoluteExpiresAt = absoluteExpiresAt;
    }

    public OffsetDateTime getRevokedAt() {
        return revokedAt;
    }

    public void setRevokedAt(OffsetDateTime revokedAt) {
        this.revokedAt = revokedAt;
    }

    public String getRevokeReason() {
        return revokeReason;
    }

    public void setRevokeReason(String revokeReason) {
        this.revokeReason = revokeReason;
    }

    public Long getRotationCounter() {
        return rotationCounter;
    }

    public void setRotationCounter(Long rotationCounter) {
        this.rotationCounter = rotationCounter;
    }
}
