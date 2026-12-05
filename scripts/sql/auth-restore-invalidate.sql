-- Run only on the explicitly selected restored database, before any application or other writer starts.
-- A restored snapshot may predate logout/reuse revocation. Rotate the JWT signing key separately;
-- key rotation alone cannot invalidate opaque refresh credentials stored in this database.
-- This is an operator recovery action, not a Flyway migration. Re-running it is safe.
BEGIN;
LOCK TABLE app_user IN ACCESS EXCLUSIVE MODE;
LOCK TABLE auth_session IN ACCESS EXCLUSIVE MODE;
LOCK TABLE auth_refresh_token IN ACCESS EXCLUSIVE MODE;

UPDATE auth_session
SET revoked_at = GREATEST(statement_timestamp(), created_at),
    revoke_reason = 'RESTORE_INVALIDATION'
WHERE revoked_at IS NULL;

UPDATE auth_refresh_token
SET state = 'REVOKED',
    revoked_at = GREATEST(statement_timestamp(), created_at)
WHERE state = 'ACTIVE';

-- USED history and existing immutable revocations are intentionally retained.
COMMIT;
