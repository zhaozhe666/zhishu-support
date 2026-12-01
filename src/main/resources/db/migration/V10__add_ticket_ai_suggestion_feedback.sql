ALTER TABLE ai_suggestion
    ADD COLUMN feedback VARCHAR(16),
    ADD COLUMN feedback_at TIMESTAMPTZ,
    ADD COLUMN feedback_by BIGINT REFERENCES app_user (id),
    ADD CONSTRAINT ck_ai_suggestion_feedback CHECK (
        (feedback IS NULL AND feedback_at IS NULL AND feedback_by IS NULL)
        OR (result = 'GENERATED' AND feedback IS NOT NULL
            AND feedback IN ('ADOPTED', 'MODIFIED', 'DISCARDED')
            AND feedback_at IS NOT NULL AND feedback_by IS NOT NULL)
    ),
    ADD CONSTRAINT uk_ai_suggestion_ticket_id UNIQUE (ticket_id, id);

-- V3 already created suggestion_id. Enforce provenance, not a new message column.
ALTER TABLE ticket_message
    ADD CONSTRAINT fk_ticket_message_suggestion FOREIGN KEY (ticket_id, suggestion_id)
        REFERENCES ai_suggestion (ticket_id, id),
    ADD CONSTRAINT ck_ticket_message_suggestion_sender CHECK (suggestion_id IS NULL OR sender_type = 'AGENT');

CREATE UNIQUE INDEX uk_ticket_message_suggestion ON ticket_message (suggestion_id) WHERE suggestion_id IS NOT NULL;
