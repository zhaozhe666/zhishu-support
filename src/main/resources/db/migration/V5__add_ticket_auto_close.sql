ALTER TABLE ticket ADD COLUMN auto_close_at TIMESTAMPTZ;

-- 给上线前的待确认工单完整的宽限期，保留原有版本及更新时间。
UPDATE ticket
SET auto_close_at = statement_timestamp() + INTERVAL '72 hours'
WHERE status = 'WAITING_CUSTOMER';

ALTER TABLE ticket ADD CONSTRAINT ck_ticket_auto_close_at
    CHECK ((status = 'WAITING_CUSTOMER') = (auto_close_at IS NOT NULL));

CREATE INDEX idx_ticket_auto_close_at ON ticket (auto_close_at, id)
    WHERE status = 'WAITING_CUSTOMER';

ALTER TABLE ticket_history
    ADD COLUMN operator_source VARCHAR(10) NOT NULL DEFAULT 'USER',
    ALTER COLUMN operator_id DROP NOT NULL,
    ADD CONSTRAINT ck_ticket_history_operator_source CHECK (
        (operator_source = 'USER' AND operator_id IS NOT NULL)
        OR (operator_source = 'SYSTEM' AND operator_id IS NULL)
    );
