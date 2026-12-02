package com.zhishu.support.audit;

/**
 * 审计结果
 */
public enum AuditOutcome {
    SUCCESS("SUCCESS"),
    FAILURE("FAILURE");

    private final String code;

    AuditOutcome(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
