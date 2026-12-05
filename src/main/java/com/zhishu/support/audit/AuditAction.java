package com.zhishu.support.audit;

/**
 * 审计动作枚举
 */
public enum AuditAction {
    LOGIN("LOGIN"),                                      // 登录
    UPLOAD_DOCUMENT("UPLOAD_DOCUMENT"),                  // 上传文档
    ASSIGN_TICKET("ASSIGN_TICKET"),                      // 分配工单
    REPLY_TICKET("REPLY_TICKET"),                        // 回复工单（客服正式回复）
    CHANGE_TICKET_STATUS("CHANGE_TICKET_STATUS"),        // 工单状态变更
    GENERATE_AI_SUGGESTION("GENERATE_AI_SUGGESTION"),    // 生成 AI 建议
    FEEDBACK_AI_SUGGESTION("FEEDBACK_AI_SUGGESTION"),    // AI 建议反馈
    CREATE_TICKET("CREATE_TICKET"),                      // 客户创建工单
    ADD_CUSTOMER_MESSAGE("ADD_CUSTOMER_MESSAGE"),        // 客户补充或重开消息
    CREATE_USER("CREATE_USER"),                          // 管理员创建账号
    CHANGE_USER_ROLES("CHANGE_USER_ROLES"),              // 修改用户角色集合
    CHANGE_USER_STATUS("CHANGE_USER_STATUS"),            // 启停账号
    CHANGE_DOCUMENT_STATUS("CHANGE_DOCUMENT_STATUS"),   // 启停知识文档
    CHANGE_DOCUMENT_VISIBILITY("CHANGE_DOCUMENT_VISIBILITY"), // 发布或撤回客户可见知识
    REFRESH_SESSION("REFRESH_SESSION"),                  // 刷新当前登录会话
    LOGOUT_SESSION("LOGOUT_SESSION");                    // 退出当前登录会话

    private final String code;

    AuditAction(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }
}
