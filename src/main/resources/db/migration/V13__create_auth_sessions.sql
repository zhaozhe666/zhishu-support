CREATE TABLE auth_session (
    id UUID PRIMARY KEY,
    user_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    last_activity_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    absolute_expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    revoke_reason VARCHAR(100),
    rotation_counter BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT fk_auth_session_user FOREIGN KEY (user_id)
        REFERENCES app_user (id) ON DELETE CASCADE,
    CONSTRAINT ck_auth_session_time_order CHECK (
        last_activity_at >= created_at
        AND absolute_expires_at > created_at
        AND absolute_expires_at >= last_activity_at
        AND (revoked_at IS NULL OR revoked_at >= created_at)
    ),
    CONSTRAINT ck_auth_session_revocation CHECK (
        (revoked_at IS NULL AND revoke_reason IS NULL)
        OR (revoked_at IS NOT NULL AND revoke_reason IS NOT NULL AND length(btrim(revoke_reason)) > 0)
    ),
    CONSTRAINT ck_auth_session_rotation_counter CHECK (rotation_counter >= 0)
);

CREATE INDEX idx_auth_session_user_active
    ON auth_session (user_id, created_at DESC, id)
    WHERE revoked_at IS NULL;

CREATE INDEX idx_auth_session_absolute_expiry
    ON auth_session (absolute_expires_at, id);

CREATE INDEX idx_auth_session_revoked_at
    ON auth_session (revoked_at, id)
    WHERE revoked_at IS NOT NULL;

CREATE FUNCTION auth_session_before_update() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.user_id IS DISTINCT FROM OLD.user_id
       OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.absolute_expires_at IS DISTINCT FROM OLD.absolute_expires_at THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'session identity and absolute expiry are immutable';
    END IF;
    IF NEW.last_activity_at < OLD.last_activity_at THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'session activity cannot move backwards';
    END IF;
    IF OLD.revoked_at IS NOT NULL
       AND (NEW.revoked_at IS DISTINCT FROM OLD.revoked_at
            OR NEW.revoke_reason IS DISTINCT FROM OLD.revoke_reason) THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'session revocation is immutable';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_auth_session_before_update
    BEFORE UPDATE ON auth_session
    FOR EACH ROW EXECUTE FUNCTION auth_session_before_update();

CREATE TABLE auth_refresh_token (
    id UUID PRIMARY KEY,
    session_id UUID NOT NULL,
    token_hash VARCHAR(64) NOT NULL,
    hash_version SMALLINT NOT NULL,
    generation BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL,
    state VARCHAR(16) NOT NULL DEFAULT 'ACTIVE',
    used_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    replaced_by_id UUID,
    CONSTRAINT fk_auth_refresh_token_session FOREIGN KEY (session_id)
        REFERENCES auth_session (id) ON DELETE CASCADE,
    CONSTRAINT uq_auth_refresh_token_hash UNIQUE (token_hash),
    CONSTRAINT uq_auth_refresh_token_session_generation UNIQUE (session_id, generation),
    CONSTRAINT uq_auth_refresh_token_id_session UNIQUE (id, session_id),
    CONSTRAINT fk_auth_refresh_token_replacement FOREIGN KEY (replaced_by_id, session_id)
        REFERENCES auth_refresh_token (id, session_id)
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT ck_auth_refresh_token_hash CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_auth_refresh_token_hash_version CHECK (hash_version > 0),
    CONSTRAINT ck_auth_refresh_token_generation CHECK (generation > 0),
    CONSTRAINT ck_auth_refresh_token_time_order CHECK (
        expires_at > created_at
        AND (used_at IS NULL OR used_at >= created_at)
        AND (revoked_at IS NULL OR revoked_at >= created_at)
    ),
    CONSTRAINT ck_auth_refresh_token_state CHECK (
        (state = 'ACTIVE' AND used_at IS NULL AND revoked_at IS NULL AND replaced_by_id IS NULL)
        OR (state = 'USED' AND used_at IS NOT NULL AND revoked_at IS NULL AND replaced_by_id IS NOT NULL)
        OR (state = 'REVOKED' AND used_at IS NULL AND revoked_at IS NOT NULL AND replaced_by_id IS NULL)
    ),
    CONSTRAINT ck_auth_refresh_token_state_name CHECK (state IN ('ACTIVE', 'USED', 'REVOKED'))
);

CREATE UNIQUE INDEX uq_auth_refresh_token_one_active_per_session
    ON auth_refresh_token (session_id)
    WHERE state = 'ACTIVE';

CREATE UNIQUE INDEX uq_auth_refresh_token_single_predecessor
    ON auth_refresh_token (replaced_by_id)
    WHERE replaced_by_id IS NOT NULL;

CREATE INDEX idx_auth_refresh_token_session_history
    ON auth_refresh_token (session_id, generation DESC);

CREATE INDEX idx_auth_refresh_token_expiry
    ON auth_refresh_token (expires_at, id);

CREATE FUNCTION auth_refresh_token_before_insert() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    session_row auth_session%ROWTYPE;
BEGIN
    SELECT * INTO session_row
    FROM auth_session
    WHERE id = NEW.session_id
    FOR NO KEY UPDATE;

    IF NOT FOUND THEN
        RAISE EXCEPTION USING ERRCODE = '23503', MESSAGE = 'refresh token session does not exist';
    END IF;
    IF session_row.revoked_at IS NOT NULL OR session_row.absolute_expires_at <= statement_timestamp() THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'cannot add a refresh token to a revoked or expired session';
    END IF;
    IF NEW.created_at < session_row.created_at
       OR NEW.created_at > statement_timestamp()
       OR NEW.expires_at > session_row.absolute_expires_at
       OR NEW.expires_at <= statement_timestamp() THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'refresh token expiry must be in the future and within its session';
    END IF;
    IF NEW.generation <> session_row.rotation_counter + 1 THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'refresh token generation must follow the session rotation counter';
    END IF;

    UPDATE auth_session
    SET rotation_counter = NEW.generation
    WHERE id = NEW.session_id;

    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_auth_refresh_token_before_insert
    BEFORE INSERT ON auth_refresh_token
    FOR EACH ROW EXECUTE FUNCTION auth_refresh_token_before_insert();

CREATE FUNCTION auth_refresh_token_before_update() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
       OR NEW.session_id IS DISTINCT FROM OLD.session_id
       OR NEW.token_hash IS DISTINCT FROM OLD.token_hash
       OR NEW.hash_version IS DISTINCT FROM OLD.hash_version
       OR NEW.generation IS DISTINCT FROM OLD.generation
       OR NEW.created_at IS DISTINCT FROM OLD.created_at
       OR NEW.expires_at IS DISTINCT FROM OLD.expires_at THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'refresh token identity and expiry are immutable';
    END IF;
    IF OLD.state <> 'ACTIVE' OR NEW.state NOT IN ('USED', 'REVOKED') THEN
        RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'refresh token state transition is not allowed';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_auth_refresh_token_before_update
    BEFORE UPDATE ON auth_refresh_token
    FOR EACH ROW EXECUTE FUNCTION auth_refresh_token_before_update();

CREATE FUNCTION auth_refresh_token_validate_replacement() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    successor_generation BIGINT;
    successor_state VARCHAR(16);
BEGIN
    IF NEW.state = 'USED' THEN
        SELECT generation, state INTO successor_generation, successor_state
        FROM auth_refresh_token
        WHERE id = NEW.replaced_by_id AND session_id = NEW.session_id;

        IF NOT FOUND OR successor_generation <> NEW.generation + 1 OR successor_state <> 'ACTIVE' THEN
            RAISE EXCEPTION USING ERRCODE = '23514', MESSAGE = 'used refresh token must reference the active next generation in the same session';
        END IF;
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER trg_auth_refresh_token_validate_replacement
    AFTER UPDATE OF state, replaced_by_id ON auth_refresh_token
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION auth_refresh_token_validate_replacement();
