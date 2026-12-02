-- Run against the old database (after V9 and before V10), using a read-only account/transaction.
-- A message may appear in more than one check. No data is changed.
WITH linked AS (
    SELECT m.id, m.ticket_id, m.sender_type, m.suggestion_id,
           s.id AS existing_suggestion_id, s.ticket_id AS suggestion_ticket_id
    FROM ticket_message m
    LEFT JOIN ai_suggestion s ON s.id = m.suggestion_id
    WHERE m.suggestion_id IS NOT NULL
)
SELECT 'non_agent' AS check_name, count(*) AS violation_count
FROM linked WHERE sender_type <> 'AGENT'
UNION ALL
SELECT 'cross_ticket', count(*) FROM linked
WHERE existing_suggestion_id IS NOT NULL AND ticket_id <> suggestion_ticket_id
UNION ALL
SELECT 'duplicate', count(*) FROM (
    SELECT suggestion_id FROM linked GROUP BY suggestion_id HAVING count(*) > 1
) duplicates
UNION ALL
SELECT 'orphan', count(*) FROM linked WHERE existing_suggestion_id IS NULL;
