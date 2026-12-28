-- ============================================================================
-- NEXA SoundBox — Final Production PostgreSQL Schema (100% Free & Ad-Free)
-- Target: PostgreSQL 12+
-- ============================================================================

SET lock_timeout = '5s';
SET statement_timeout = '60s';

CREATE OR REPLACE FUNCTION nexa_set_updated_at()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    NEW.updated_at := NOW();
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION nexa_merchants_updated_at()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.firebase_uid IS DISTINCT FROM OLD.firebase_uid
       OR NEW.gateway_type IS DISTINCT FROM OLD.gateway_type
       OR NEW.webhook_secret_enc IS DISTINCT FROM OLD.webhook_secret_enc
       OR NEW.plan_status IS DISTINCT FROM OLD.plan_status
       OR NEW.ad_free IS DISTINCT FROM OLD.ad_free
       OR NEW.owner_email IS DISTINCT FROM OLD.owner_email THEN
        NEW.updated_at := NOW();
    ELSE
        NEW.updated_at := OLD.updated_at;
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION nexa_delreq_updated_at()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.phone_or_email = '[redacted]'
       AND NEW.reason IS NULL
       AND NEW.status = OLD.status
       AND NEW.handled_by IS NOT DISTINCT FROM OLD.handled_by THEN
        NEW.updated_at := OLD.updated_at;
    ELSE
        NEW.updated_at := NOW();
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION nexa_drop_constraint_if_exists(p_table REGCLASS, p_name TEXT)
RETURNS VOID LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_constraint WHERE conrelid = p_table AND conname = p_name) THEN
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', p_table, p_name);
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION nexa_ensure_check(p_table REGCLASS, p_name TEXT, p_expr TEXT)
RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE v_validated BOOLEAN;
BEGIN
    SELECT convalidated INTO v_validated FROM pg_constraint
    WHERE conrelid = p_table AND conname = p_name AND contype = 'c';
    IF NOT FOUND THEN
        EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I CHECK (%s) NOT VALID', p_table, p_name, p_expr);
        v_validated := FALSE;
    END IF;
    IF NOT v_validated THEN
        EXECUTE format('ALTER TABLE %s VALIDATE CONSTRAINT %I', p_table, p_name);
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION nexa_ensure_fk(p_table REGCLASS, p_name TEXT, p_fk_sql TEXT)
RETURNS VOID LANGUAGE plpgsql AS $$
DECLARE v_validated BOOLEAN;
BEGIN
    SELECT convalidated INTO v_validated FROM pg_constraint
    WHERE conrelid = p_table AND conname = p_name AND contype = 'f';
    IF NOT FOUND THEN
        EXECUTE format('ALTER TABLE %s ADD CONSTRAINT %I %s NOT VALID', p_table, p_name, p_fk_sql);
        v_validated := FALSE;
    END IF;
    IF NOT v_validated THEN
        EXECUTE format('ALTER TABLE %s VALIDATE CONSTRAINT %I', p_table, p_name);
    END IF;
END;
$$;

CREATE TABLE IF NOT EXISTS merchants (
    merchant_id TEXT PRIMARY KEY,
    firebase_uid TEXT NOT NULL,
    gateway_type TEXT NOT NULL,
    webhook_secret_enc TEXT NOT NULL,
    plan_status TEXT NOT NULL DEFAULT 'active',
    ad_free BOOLEAN NOT NULL DEFAULT TRUE,
    owner_email TEXT,
    owner_alert_sent_at TIMESTAMPTZ,
    secret_fail_count INT NOT NULL DEFAULT 0,
    last_secret_fail_at TIMESTAMPTZ,
    secret_mismatch_alert BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE merchants ADD COLUMN IF NOT EXISTS ad_free BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS owner_email TEXT;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS owner_alert_sent_at TIMESTAMPTZ;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS secret_fail_count INT NOT NULL DEFAULT 0;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS last_secret_fail_at TIMESTAMPTZ;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS secret_mismatch_alert BOOLEAN NOT NULL DEFAULT FALSE;

UPDATE merchants SET plan_status = 'active' WHERE plan_status IS DISTINCT FROM 'suspended' AND plan_status IS DISTINCT FROM 'active';
UPDATE merchants SET ad_free = TRUE WHERE ad_free IS DISTINCT FROM TRUE;
UPDATE merchants SET secret_fail_count = 0 WHERE secret_fail_count < 0;

DROP TRIGGER IF EXISTS trg_merchants_updated_at ON merchants;
CREATE TRIGGER trg_merchants_updated_at BEFORE UPDATE ON merchants FOR EACH ROW EXECUTE FUNCTION nexa_merchants_updated_at();

CREATE TABLE IF NOT EXISTS merchant_members (
    merchant_id TEXT NOT NULL REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    firebase_uid TEXT NOT NULL,
    role TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (merchant_id, firebase_uid)
);

CREATE TABLE IF NOT EXISTS staff_invites (
    invite_code_hash TEXT PRIMARY KEY,
    merchant_id TEXT NOT NULL REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    role TEXT NOT NULL DEFAULT 'cashier',
    created_by_uid TEXT NOT NULL,
    max_uses INT NOT NULL DEFAULT 1,
    uses_count INT NOT NULL DEFAULT 0,
    revoked BOOLEAN NOT NULL DEFAULT FALSE,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS device_tokens (
    merchant_id TEXT NOT NULL REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    device_id TEXT NOT NULL,
    device_label TEXT NOT NULL DEFAULT 'SoundBox Device',
    fcm_token TEXT NOT NULL,
    registered_by_uid TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (merchant_id, device_id),
    UNIQUE (merchant_id, fcm_token)
);

DROP TRIGGER IF EXISTS trg_device_tokens_updated_at ON device_tokens;
CREATE TRIGGER trg_device_tokens_updated_at BEFORE UPDATE ON device_tokens FOR EACH ROW EXECUTE FUNCTION nexa_set_updated_at();

CREATE TABLE IF NOT EXISTS payment_events (
    merchant_id TEXT NOT NULL REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    payment_id TEXT NOT NULL,
    gateway_type TEXT NOT NULL,
    amount_paise BIGINT NOT NULL,
    refunded_paise BIGINT NOT NULL DEFAULT 0,
    refund_status TEXT NOT NULL DEFAULT 'none',
    currency TEXT NOT NULL DEFAULT 'INR',
    method TEXT NOT NULL,
    sender TEXT NOT NULL,
    payment_created_at BIGINT NOT NULL,
    settlement_status TEXT NOT NULL DEFAULT 'pending',
    settled_at TIMESTAMPTZ,
    settlement_id TEXT,
    received_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    is_delayed BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (merchant_id, payment_id)
);

CREATE TABLE IF NOT EXISTS refund_events (
    merchant_id TEXT NOT NULL,
    refund_id TEXT NOT NULL,
    payment_id TEXT NOT NULL,
    gateway_type TEXT NOT NULL,
    refund_amount_paise BIGINT NOT NULL,
    refund_status TEXT NOT NULL DEFAULT 'processed',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (merchant_id, refund_id),
    CONSTRAINT fk_refund_events_payment FOREIGN KEY (merchant_id, payment_id) REFERENCES payment_events(merchant_id, payment_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS alert_jobs (
    job_id BIGSERIAL PRIMARY KEY,
    merchant_id TEXT NOT NULL REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    job_type TEXT NOT NULL DEFAULT 'payment',
    dedupe_key TEXT NOT NULL,
    payment_id TEXT,
    device_id TEXT NOT NULL,
    amount_override_paise BIGINT,
    status TEXT NOT NULL DEFAULT 'pending',
    attempts INT NOT NULL DEFAULT 0,
    max_attempts INT NOT NULL DEFAULT 8,
    last_error TEXT,
    next_retry_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    locked_until TIMESTAMPTZ,
    claim_id TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT fk_alert_jobs_payment FOREIGN KEY (merchant_id, payment_id) REFERENCES payment_events(merchant_id, payment_id) ON DELETE CASCADE
);

CREATE TABLE IF NOT EXISTS webhook_audit_logs (
    audit_id BIGSERIAL PRIMARY KEY,
    merchant_id TEXT NOT NULL,
    gateway_type TEXT NOT NULL,
    payment_id TEXT,
    event_type TEXT NOT NULL,
    signature_ok BOOLEAN NOT NULL,
    status TEXT NOT NULL,
    detail TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS reconciliation_configs (
    merchant_id TEXT PRIMARY KEY REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    gateway_type TEXT NOT NULL,
    api_key_enc TEXT NOT NULL,
    api_secret_enc TEXT NOT NULL,
    last_reconciled_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS app_config (
    platform TEXT PRIMARY KEY,
    min_supported_version_code INT NOT NULL DEFAULT 1,
    latest_version_code INT NOT NULL DEFAULT 1,
    latest_version_name TEXT NOT NULL DEFAULT '1.0.0',
    update_url TEXT NOT NULL DEFAULT '',
    force_message TEXT NOT NULL DEFAULT 'कृपया आगे उपयोग करने के लिए ऐप अपडेट करें।',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS rate_limits (
    bucket_key TEXT PRIMARY KEY,
    window_start_ts BIGINT NOT NULL,
    request_count INT NOT NULL
) WITH (fillfactor = 70);

CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);

CREATE TABLE IF NOT EXISTS admin_users (
    admin_id BIGSERIAL PRIMARY KEY,
    username TEXT UNIQUE NOT NULL,
    password_hash TEXT NOT NULL,
    role TEXT NOT NULL,
    totp_secret_enc TEXT,
    totp_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    last_totp_step BIGINT,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    failed_attempts INT NOT NULL DEFAULT 0,
    locked_until TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS admin_sessions (
    token_hash TEXT PRIMARY KEY,
    admin_id BIGINT NOT NULL REFERENCES admin_users(admin_id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS admin_audit_logs (
    log_id BIGSERIAL PRIMARY KEY,
    admin_username TEXT NOT NULL,
    admin_role TEXT NOT NULL,
    action TEXT NOT NULL,
    target_merchant_id TEXT,
    detail TEXT,
    ip_address TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE OR REPLACE FUNCTION nexa_protect_admin_audit_logs()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'UPDATE' THEN
        RAISE EXCEPTION 'admin_audit_logs is append-only; UPDATE is forbidden';
    END IF;
    IF TG_OP = 'DELETE' AND current_setting('nexa.allow_audit_purge', true) IS DISTINCT FROM 'on' THEN
        RAISE EXCEPTION 'admin_audit_logs is append-only; DELETE is forbidden outside retention purge';
    END IF;
    RETURN OLD;
END;
$$;

DROP TRIGGER IF EXISTS trg_admin_audit_immutable ON admin_audit_logs;
CREATE TRIGGER trg_admin_audit_immutable BEFORE UPDATE OR DELETE ON admin_audit_logs FOR EACH ROW EXECUTE FUNCTION nexa_protect_admin_audit_logs();

CREATE TABLE IF NOT EXISTS referral_codes (
    merchant_id TEXT PRIMARY KEY REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    code TEXT UNIQUE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE IF NOT EXISTS referrals (
    referred_merchant_id TEXT PRIMARY KEY REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    referrer_merchant_id TEXT NOT NULL REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    verified BOOLEAN NOT NULL DEFAULT FALSE,
    verified_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE OR REPLACE FUNCTION nexa_prevent_circular_referral()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('nexa_referral_graph', 0));
    IF EXISTS (
        WITH RECURSIVE upstream(merchant_id, path) AS (
            SELECT NEW.referrer_merchant_id, ARRAY[NEW.referred_merchant_id, NEW.referrer_merchant_id]
            UNION ALL
            SELECT r.referrer_merchant_id, u.path || r.referrer_merchant_id
            FROM upstream u
            JOIN referrals r ON r.referred_merchant_id = u.merchant_id
            WHERE NOT (r.referrer_merchant_id = ANY(u.path))
        )
        SELECT 1 FROM referrals r JOIN upstream u ON u.merchant_id = r.referred_merchant_id
        WHERE r.referrer_merchant_id = NEW.referred_merchant_id
    ) THEN
        RAISE EXCEPTION 'Circular referral involving % and % is not allowed', NEW.referrer_merchant_id, NEW.referred_merchant_id;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_prevent_circular_referral ON referrals;
CREATE TRIGGER trg_prevent_circular_referral BEFORE INSERT OR UPDATE OF referrer_merchant_id, referred_merchant_id ON referrals FOR EACH ROW EXECUTE FUNCTION nexa_prevent_circular_referral();

CREATE TABLE IF NOT EXISTS account_delete_requests (
    request_id BIGSERIAL PRIMARY KEY,
    phone_or_email TEXT NOT NULL,
    merchant_id TEXT,
    reason TEXT,
    status TEXT NOT NULL DEFAULT 'pending',
    handled_by TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

SELECT nexa_drop_constraint_if_exists('account_delete_requests', 'chk_delreq_handled_v2');
SELECT nexa_ensure_check(
    'account_delete_requests',
    'chk_delreq_handled_v3',
    $e$(status = 'pending' AND handled_by IS NULL) OR (status IN ('completed', 'rejected') AND handled_by IS NOT NULL AND char_length(btrim(handled_by)) BETWEEN 1 AND 40 AND handled_by !~ '[[:cntrl:]]')$e$
);

DROP TRIGGER IF EXISTS trg_account_delete_requests_updated_at ON account_delete_requests;
CREATE TRIGGER trg_account_delete_requests_updated_at BEFORE UPDATE ON account_delete_requests FOR EACH ROW EXECUTE FUNCTION nexa_delreq_updated_at();

CREATE OR REPLACE FUNCTION nexa_cleanup_old_data(
    p_batch_size INT DEFAULT 10000,
    p_job_days INT DEFAULT 14,
    p_audit_days INT DEFAULT 90,
    p_admin_audit_days INT DEFAULT 365,
    p_event_days INT DEFAULT 365,
    p_pii_scrub_days INT DEFAULT 30,
    p_delreq_days INT DEFAULT 180
) RETURNS TABLE(table_name TEXT, affected_rows INT)
LANGUAGE plpgsql AS $$
DECLARE
    v_n INT;
    v_batch INT := GREATEST(100, LEAST(p_batch_size, 50000));
BEGIN
    IF NOT pg_try_advisory_xact_lock(hashtextextended('nexa_cleanup_job', 0)) THEN
        table_name := 'skipped_locked'; affected_rows := 0; RETURN NEXT;
        RETURN;
    END IF;

    DELETE FROM alert_jobs WHERE job_id IN (SELECT job_id FROM alert_jobs WHERE status IN ('sent', 'dead') AND updated_at < NOW() - make_interval(days => p_job_days) ORDER BY updated_at ASC, job_id ASC LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT; table_name := 'alert_jobs'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM rate_limits WHERE bucket_key IN (SELECT bucket_key FROM rate_limits WHERE window_start_ts < EXTRACT(EPOCH FROM (NOW() - INTERVAL '1 hour'))::bigint LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT; table_name := 'rate_limits'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM admin_sessions WHERE token_hash IN (SELECT token_hash FROM admin_sessions WHERE expires_at < NOW() LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT; table_name := 'admin_sessions'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM staff_invites WHERE invite_code_hash IN (SELECT invite_code_hash FROM staff_invites WHERE expires_at < NOW() - INTERVAL '7 days' OR revoked = TRUE LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT; table_name := 'staff_invites'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM webhook_audit_logs WHERE audit_id IN (SELECT audit_id FROM webhook_audit_logs WHERE created_at < NOW() - make_interval(days => p_audit_days) ORDER BY created_at ASC, audit_id ASC LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT; table_name := 'webhook_audit_logs'; affected_rows := v_n; RETURN NEXT;

    UPDATE account_delete_requests SET phone_or_email = '[redacted]', reason = NULL
    WHERE request_id IN (SELECT request_id FROM account_delete_requests WHERE status IN ('completed', 'rejected') AND updated_at < NOW() - make_interval(days => p_pii_scrub_days) AND (phone_or_email != '[redacted]' OR reason IS NOT NULL) LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT; table_name := 'account_delete_requests_scrubbed'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM account_delete_requests WHERE request_id IN (SELECT request_id FROM account_delete_requests WHERE status IN ('completed', 'rejected') AND updated_at < NOW() - make_interval(days => p_delreq_days) LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT; table_name := 'account_delete_requests'; affected_rows := v_n; RETURN NEXT;

    PERFORM set_config('nexa.allow_audit_purge', 'on', true);
    DELETE FROM admin_audit_logs WHERE log_id IN (SELECT log_id FROM admin_audit_logs WHERE created_at < NOW() - make_interval(days => p_admin_audit_days) ORDER BY created_at ASC, log_id ASC LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT;
    PERFORM set_config('nexa.allow_audit_purge', 'off', true);
    table_name := 'admin_audit_logs'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM payment_events WHERE (merchant_id, payment_id) IN (SELECT merchant_id, payment_id FROM payment_events WHERE received_at < NOW() - make_interval(days => p_event_days) ORDER BY received_at ASC LIMIT v_batch);
    GET DIAGNOSTICS v_n = ROW_COUNT; table_name := 'payment_events'; affected_rows := v_n; RETURN NEXT;
END;
$$;

RESET lock_timeout;
RESET statement_timeout;
