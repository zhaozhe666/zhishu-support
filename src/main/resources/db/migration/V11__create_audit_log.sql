-- 知枢智能服务：关键操作审计表
-- 记录登录、文档上传、工单操作、AI 建议和反馈
-- 审计记录只追加，不修改或删除

CREATE TABLE audit_log (
    id BIGSERIAL PRIMARY KEY,
    actor_id BIGINT,  -- 操作者用户 ID，未知账号或系统操作可为 NULL
    action VARCHAR(50) NOT NULL,  -- 动作代码
    target_type VARCHAR(50) NOT NULL,  -- 目标类型
    target_id BIGINT,  -- 目标 ID
    outcome VARCHAR(20) NOT NULL,  -- 操作结果：SUCCESS、FAILURE
    detail TEXT NOT NULL DEFAULT '{}',  -- 补充信息（JSON 格式），不含敏感内容
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT fk_audit_actor FOREIGN KEY (actor_id) REFERENCES app_user(id),
    CONSTRAINT ck_audit_outcome CHECK (outcome IN ('SUCCESS', 'FAILURE')),
    CONSTRAINT ck_audit_detail_object CHECK (jsonb_typeof(detail::jsonb) = 'object')
);

-- 按操作者查询
CREATE INDEX idx_audit_log_actor ON audit_log(actor_id, created_at DESC);

-- 按动作查询
CREATE INDEX idx_audit_log_action ON audit_log(action, created_at DESC);

-- 按目标查询
CREATE INDEX idx_audit_log_target ON audit_log(target_type, target_id, created_at DESC);

-- 按时间范围查询
CREATE INDEX idx_audit_log_created_at ON audit_log(created_at DESC, id DESC);

COMMENT ON TABLE audit_log IS '关键操作审计日志';
COMMENT ON COLUMN audit_log.actor_id IS '操作者用户 ID，未知账号或系统操作可为空';
COMMENT ON COLUMN audit_log.action IS '动作：LOGIN、UPLOAD_DOCUMENT、ASSIGN_TICKET、REPLY_TICKET、CHANGE_TICKET_STATUS、GENERATE_AI_SUGGESTION、FEEDBACK_AI_SUGGESTION';
COMMENT ON COLUMN audit_log.target_type IS '目标类型：USER、DOCUMENT、TICKET、SUGGESTION';
COMMENT ON COLUMN audit_log.outcome IS '结果：SUCCESS、FAILURE';
COMMENT ON COLUMN audit_log.detail IS '补充细节（JSON），禁止记录密码、令牌、密钥、正文、提示词';
