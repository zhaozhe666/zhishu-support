package com.zhishu.support.auth.dto;

/** Clearing browser credentials is not evidence that any server session was revoked. */
public record LocalCredentialsClearedResponse(boolean localCredentialsCleared, boolean serverRevocationConfirmed) {
}
