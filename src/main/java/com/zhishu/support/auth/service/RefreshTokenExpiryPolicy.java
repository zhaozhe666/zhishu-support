package com.zhishu.support.auth.service;

import com.zhishu.support.auth.persistence.AuthSession;

import java.time.OffsetDateTime;

/** Applies a rolling refresh lifetime, always capped by the owning session's absolute deadline. */
public interface RefreshTokenExpiryPolicy {
    OffsetDateTime expiryFrom(AuthSession session, OffsetDateTime issuedAt);
}
