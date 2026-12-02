package com.zhishu.support.audit;

/**
 * 审计目标类型
 */
public enum AuditTargetType {
    USER("USER"),
    DOCUMENT("DOCUMENT"),
    TICKET("TICKET"),
    SUGGESTION("SUGGESTION");

    private final String code;

    AuditTargetType(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
