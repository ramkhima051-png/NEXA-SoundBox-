-- ============================================================================
-- NEXA SoundBox — Final Production PostgreSQL Schema (100% Free & Ad-Free)
-- Target: PostgreSQL 12+
-- Execution:
--   psql --single-transaction -v ON_ERROR_STOP=1 "$DATABASE_URL" -f backend/schema.sql
--   (If run from Alembic, use op.get_bind().exec_driver_sql(sql_text) — do NOT
--    pass raw '$$' / '[:cntrl:]' blocks through SQLAlchemy text() parameter parsing.)
-- Scale note:
--   payment_events keeps PK (merchant_id, payment_id) for strict FK integrity
--   with refund_events and alert_jobs. Time-range partitioning requires adding
--   received_at to composite PK/FKs (or archiving old partitions via nexa_cleanup_old_data).
-- ============================================================================

SET lock_timeout = '5s';
SET statement_timeout = '60s';

-- ----------------------------------------------------------------------------
-- 0. Utility & Migration Helper Functions
-- ----------------------------------------------------------------------------

CREATE OR REPLACE FUNCTION nexa_set_updated_at()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    NEW.updated_at := NOW();
    RETURN NEW;
END;
$$;

-- Only bump merchants.updated_at when real merchant config changes (not fail/alert counters)
CREATE OR REPLACE FUNCTION nexa_merchants_updated_at()
RETURNS trigger
LANGUAGE plpgsql
AS $$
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

-- Drop a constraint only if it exists (avoids taking ACCESS EXCLUSIVE locks on re-runs)
CREATE OR REPLACE FUNCTION nexa_drop_constraint_if_exists(
    p_table REGCLASS,
    p_name TEXT
) RETURNS VOID
LANGUAGE plpgsql
AS $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM pg_constraint
        WHERE conrelid = p_table
          AND conname = p_name
    ) THEN
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', p_table, p_name);
    END IF;
END;
$$;

-- Add/validate CHECK safely without full-table write lock (bump name suffix when changing expr)
CREATE OR REPLACE FUNCTION nexa_ensure_check(
    p_table REGCLASS,
    p_name TEXT,
    p_expr TEXT
) RETURNS VOID
LANGUAGE plpgsql
AS $$
DECLARE
    v_validated BOOLEAN;
BEGIN
    SELECT convalidated INTO v_validated
    FROM pg_constraint
    WHERE conrelid = p_table
      AND conname = p_name
      AND contype = 'c';

    IF NOT FOUND THEN
        EXECUTE format(
            'ALTER TABLE %s ADD CONSTRAINT %I CHECK (%s) NOT VALID',
            p_table, p_name, p_expr
        );
        v_validated := FALSE;
    END IF;

    IF NOT v_validated THEN
        EXECUTE format(
            'ALTER TABLE %s VALIDATE CONSTRAINT %I',
            p_table, p_name
        );
    END IF;
END;
$$;

-- Add/validate FOREIGN KEY safely without full-table write lock
CREATE OR REPLACE FUNCTION nexa_ensure_fk(
    p_table REGCLASS,
    p_name TEXT,
    p_fk_sql TEXT
) RETURNS VOID
LANGUAGE plpgsql
AS $$
DECLARE
    v_validated BOOLEAN;
BEGIN
    SELECT convalidated INTO v_validated
    FROM pg_constraint
    WHERE conrelid = p_table
      AND conname = p_name
      AND contype = 'f';

    IF NOT FOUND THEN
        EXECUTE format(
            'ALTER TABLE %s ADD CONSTRAINT %I %s NOT VALID',
            p_table, p_name, p_fk_sql
        );
        v_validated := FALSE;
    END IF;

    IF NOT v_validated THEN
        EXECUTE format(
            'ALTER TABLE %s VALIDATE CONSTRAINT %I',
            p_table, p_name
        );
    END IF;
END;
$$;

-- ----------------------------------------------------------------------------
-- 1. Merchants (100% Free Forever & Ad-Free; suspended only for abuse)
-- ----------------------------------------------------------------------------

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

-- Safe additive columns for legacy v1/v2/v3 databases
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS ad_free BOOLEAN NOT NULL DEFAULT TRUE;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS owner_email TEXT;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS owner_alert_sent_at TIMESTAMPTZ;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS secret_fail_count INT NOT NULL DEFAULT 0;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS last_secret_fail_at TIMESTAMPTZ;
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS secret_mismatch_alert BOOLEAN NOT NULL DEFAULT FALSE;

-- Safe non-financial normalization before validating constraints
UPDATE merchants
SET plan_status = 'active'
WHERE plan_status IS DISTINCT FROM 'suspended'
  AND plan_status IS DISTINCT FROM 'active';

UPDATE merchants
SET ad_free = TRUE
WHERE ad_free IS DISTINCT FROM TRUE;

UPDATE merchants
SET secret_fail_count = 0
WHERE secret_fail_count < 0;

UPDATE merchants
SET owner_email = NULL
WHERE owner_email IS NOT NULL
  AND (
      char_length(btrim(owner_email)) = 0
      OR char_length(btrim(owner_email)) > 254
      OR btrim(owner_email) !~ '\A[A-Za-z0-9._%+-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+\Z'
      OR btrim(owner_email) ~ '\.\.'
      OR split_part(btrim(owner_email), '@', 1) ~ '\A\.|\.\Z'
      OR split_part(btrim(owner_email), '@', 2) !~ '\.[A-Za-z]{2,63}\Z'
  );

UPDATE merchants
SET owner_email = lower(btrim(owner_email))
WHERE owner_email IS NOT NULL
  AND owner_email IS DISTINCT FROM lower(btrim(owner_email));

ALTER TABLE merchants ALTER COLUMN plan_status SET DEFAULT 'active';
ALTER TABLE merchants ALTER COLUMN ad_free SET DEFAULT TRUE;

-- Fail fast on unfixable legacy IDs instead of silently corrupting ownership
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM merchants WHERE merchant_id !~ '\A[A-Za-z0-9_-]{3,64}\Z') THEN
        RAISE EXCEPTION 'Migration blocked: merchants contains merchant_id outside [A-Za-z0-9_-]{3,64}';
    END IF;
    IF EXISTS (SELECT 1 FROM merchants WHERE char_length(firebase_uid) NOT BETWEEN 1 AND 128) THEN
        RAISE EXCEPTION 'Migration blocked: merchants contains invalid firebase_uid length';
    END IF;
    IF EXISTS (SELECT 1 FROM merchants WHERE gateway_type NOT IN ('razorpay', 'cashfree', 'payu')) THEN
        RAISE EXCEPTION 'Migration blocked: merchants contains unsupported gateway_type';
    END IF;
    IF EXISTS (SELECT 1 FROM merchants WHERE char_length(webhook_secret_enc) < 16) THEN
        RAISE EXCEPTION 'Migration blocked: merchants contains truncated webhook_secret_enc';
    END IF;
END $$;

-- Drop legacy/auto-named constraints only if present
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_merchant_id_check');
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_firebase_uid_check');
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_gateway_type_check');
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_webhook_secret_enc_check');
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_plan_status_check');
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_ad_free_check');
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_owner_email_check');
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_secret_fail_count_check');
SELECT nexa_drop_constraint_if_exists('merchants', 'merchants_grace_days_check');

-- Safe idempotent constraints (NOT VALID + VALIDATE)
SELECT nexa_ensure_check('merchants', 'chk_merchants_id_v2', $e$merchant_id ~ '\A[A-Za-z0-9_-]{3,64}\Z'$e$);
SELECT nexa_ensure_check('merchants', 'chk_merchants_uid_v2', $e$char_length(firebase_uid) BETWEEN 1 AND 128 AND firebase_uid !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('merchants', 'chk_merchants_gateway_v2', $e$gateway_type IN ('razorpay', 'cashfree', 'payu')$e$);
SELECT nexa_ensure_check('merchants', 'chk_merchants_secret_v2', $e$char_length(webhook_secret_enc) >= 16 AND webhook_secret_enc !~ '[[:space:][:cntrl:]]'$e$);
SELECT nexa_ensure_check('merchants', 'chk_merchants_plan_v2', $e$plan_status IN ('active', 'suspended')$e$);
SELECT nexa_ensure_check('merchants', 'chk_merchants_ad_free_v2', $e$ad_free = TRUE$e$);
SELECT nexa_ensure_check('merchants', 'chk_merchants_email_v2', $e$owner_email IS NULL OR (char_length(owner_email) <= 254 AND owner_email ~ '\A[A-Za-z0-9._%+-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+\Z' AND owner_email !~ '\.\.' AND split_part(owner_email, '@', 1) !~ '\A\.|\.\Z' AND split_part(owner_email, '@', 2) ~ '\.[A-Za-z]{2,63}\Z')$e$);
SELECT nexa_ensure_check('merchants', 'chk_merchants_fail_cnt_v2', $e$secret_fail_count >= 0$e$);

-- Composite unique key so reconciliation_configs cannot attach wrong-gateway API keys
-- (On very large live tables, pre-create a UNIQUE INDEX CONCURRENTLY outside a tx first.)
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint
        WHERE conrelid = 'merchants'::regclass
          AND conname = 'uq_merchants_id_gateway'
    ) THEN
        ALTER TABLE merchants
            ADD CONSTRAINT uq_merchants_id_gateway UNIQUE (merchant_id, gateway_type);
    END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_merchants_uid
    ON merchants (firebase_uid);
CREATE INDEX IF NOT EXISTS idx_merchants_secret_mismatch
    ON merchants (merchant_id)
    WHERE secret_mismatch_alert = TRUE;
DROP INDEX IF EXISTS idx_merchants_active_alert;
CREATE INDEX IF NOT EXISTS idx_merchants_active_alert_v2
    ON merchants (owner_alert_sent_at)
    WHERE plan_status = 'active';

DROP TRIGGER IF EXISTS trg_merchants_updated_at ON merchants;
CREATE TRIGGER trg_merchants_updated_at
BEFORE UPDATE ON merchants
FOR EACH ROW
EXECUTE FUNCTION nexa_merchants_updated_at();

-- ----------------------------------------------------------------------------
-- 2. Merchant Members (Owner / Cashier RBAC)
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS merchant_members (
    merchant_id TEXT NOT NULL REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    firebase_uid TEXT NOT NULL,
    role TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (merchant_id, firebase_uid)
);

SELECT nexa_drop_constraint_if_exists('merchant_members', 'merchant_members_uid_check');
SELECT nexa_drop_constraint_if_exists('merchant_members', 'merchant_members_role_check');

SELECT nexa_ensure_check('merchant_members', 'chk_members_uid_v2', $e$char_length(firebase_uid) BETWEEN 1 AND 128 AND firebase_uid !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('merchant_members', 'chk_members_role_v2', $e$role IN ('owner', 'cashier')$e$);

CREATE INDEX IF NOT EXISTS idx_merchant_members_uid
    ON merchant_members (firebase_uid);

-- ----------------------------------------------------------------------------
-- 3. Staff Invite Codes (SHA-256 hashed)
-- ----------------------------------------------------------------------------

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

SELECT nexa_drop_constraint_if_exists('staff_invites', 'staff_invites_hash_check');
SELECT nexa_drop_constraint_if_exists('staff_invites', 'staff_invites_role_check');
SELECT nexa_drop_constraint_if_exists('staff_invites', 'staff_invites_uses_check');
SELECT nexa_drop_constraint_if_exists('staff_invites', 'staff_invites_expiry_check');
SELECT nexa_drop_constraint_if_exists('staff_invites', 'staff_invites_max_uses_check');

SELECT nexa_ensure_check('staff_invites', 'chk_invites_hash_v2', $e$invite_code_hash ~ '\A[0-9a-f]{64}\Z'$e$);
SELECT nexa_ensure_check('staff_invites', 'chk_invites_role_v2', $e$role IN ('cashier')$e$);
SELECT nexa_ensure_check('staff_invites', 'chk_invites_uses_v2', $e$max_uses BETWEEN 1 AND 20 AND uses_count >= 0 AND uses_count <= max_uses$e$);
SELECT nexa_ensure_check('staff_invites', 'chk_invites_expiry_v2', $e$expires_at >= created_at$e$);
SELECT nexa_ensure_check('staff_invites', 'chk_invites_creator_v2', $e$char_length(created_by_uid) BETWEEN 1 AND 128 AND created_by_uid !~ '[[:cntrl:]]'$e$);

CREATE INDEX IF NOT EXISTS idx_staff_invites_merchant_active
    ON staff_invites (merchant_id, expires_at)
    WHERE revoked = FALSE;
CREATE INDEX IF NOT EXISTS idx_staff_invites_cleanup
    ON staff_invites (expires_at);

-- ----------------------------------------------------------------------------
-- 4. Registered Devices & FCM Tokens (same phone allowed across multiple shops)
-- ----------------------------------------------------------------------------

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

ALTER TABLE device_tokens ADD COLUMN IF NOT EXISTS device_label TEXT NOT NULL DEFAULT 'SoundBox Device';
ALTER TABLE device_tokens ADD COLUMN IF NOT EXISTS registered_by_uid TEXT;
ALTER TABLE device_tokens ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

UPDATE device_tokens
SET device_label = COALESCE(NULLIF(left(btrim(regexp_replace(device_label, '[[:cntrl:]]+', ' ', 'g')), 64), ''), 'SoundBox Device')
WHERE char_length(btrim(device_label)) = 0
   OR char_length(device_label) > 64
   OR device_label ~ '[[:cntrl:]]';

SELECT nexa_drop_constraint_if_exists('device_tokens', 'device_tokens_device_id_check');
SELECT nexa_drop_constraint_if_exists('device_tokens', 'device_tokens_device_label_check');
SELECT nexa_drop_constraint_if_exists('device_tokens', 'device_tokens_fcm_token_check');

-- Matches common.py FCM_TOKEN_PATTERN: [\x21-\x7e]{20,4096}
SELECT nexa_ensure_check('device_tokens', 'chk_devices_id_v2', $e$device_id ~ '\A[A-Za-z0-9_-]{1,64}\Z'$e$);
SELECT nexa_ensure_check('device_tokens', 'chk_devices_label_v2', $e$char_length(btrim(device_label)) BETWEEN 1 AND 64 AND char_length(device_label) <= 64 AND device_label !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('device_tokens', 'chk_devices_token_v2', $e$fcm_token ~ '\A[\x21-\x7e]{20,4096}\Z'$e$);
SELECT nexa_ensure_check('device_tokens', 'chk_devices_reg_uid_v2', $e$registered_by_uid IS NULL OR (char_length(registered_by_uid) BETWEEN 1 AND 128 AND registered_by_uid !~ '[[:cntrl:]]')$e$);

CREATE INDEX IF NOT EXISTS idx_device_tokens_merchant_time
    ON device_tokens (merchant_id, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_device_tokens_registered_by
    ON device_tokens (registered_by_uid)
    WHERE registered_by_uid IS NOT NULL;

DROP TRIGGER IF EXISTS trg_device_tokens_updated_at ON device_tokens;
CREATE TRIGGER trg_device_tokens_updated_at
BEFORE UPDATE ON device_tokens
FOR EACH ROW
EXECUTE FUNCTION nexa_set_updated_at();

-- ----------------------------------------------------------------------------
-- 5. Server-Verified Payment Events (Immutable truth; no editable balance)
-- ----------------------------------------------------------------------------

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

ALTER TABLE payment_events ADD COLUMN IF NOT EXISTS refunded_paise BIGINT NOT NULL DEFAULT 0;
ALTER TABLE payment_events ADD COLUMN IF NOT EXISTS refund_status TEXT NOT NULL DEFAULT 'none';
ALTER TABLE payment_events ADD COLUMN IF NOT EXISTS settlement_status TEXT NOT NULL DEFAULT 'pending';
ALTER TABLE payment_events ADD COLUMN IF NOT EXISTS settled_at TIMESTAMPTZ;
ALTER TABLE payment_events ADD COLUMN IF NOT EXISTS settlement_id TEXT;

-- Normalize safe formatting metadata; fail fast on corrupted financial fields
UPDATE payment_events
SET currency = upper(btrim(currency))
WHERE currency IS DISTINCT FROM upper(btrim(currency));

UPDATE payment_events
SET settlement_status = 'pending',
    settlement_id = NULL,
    settled_at = NULL
WHERE settlement_status = 'settled'
  AND (settlement_id IS NULL OR char_length(btrim(settlement_id)) = 0);

UPDATE payment_events
SET settled_at = COALESCE(received_at, NOW())
WHERE settlement_status = 'settled'
  AND settlement_id IS NOT NULL
  AND char_length(btrim(settlement_id)) > 0
  AND settled_at IS NULL;

UPDATE payment_events
SET settlement_id = NULL,
    settled_at = NULL
WHERE settlement_status = 'pending'
  AND (settlement_id IS NOT NULL OR settled_at IS NOT NULL);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM payment_events WHERE amount_paise <= 0 OR amount_paise > 10000000000) THEN
        RAISE EXCEPTION 'Migration blocked: payment_events contains invalid amount_paise';
    END IF;
    IF EXISTS (SELECT 1 FROM payment_events WHERE currency != 'INR') THEN
        RAISE EXCEPTION 'Migration blocked: payment_events contains non-INR currency rows';
    END IF;
    IF EXISTS (SELECT 1 FROM payment_events WHERE refunded_paise < 0 OR refunded_paise > amount_paise) THEN
        RAISE EXCEPTION 'Migration blocked: payment_events contains invalid refunded_paise';
    END IF;
    IF EXISTS (SELECT 1 FROM payment_events WHERE payment_created_at < 946684800 OR payment_created_at > 4102444800) THEN
        RAISE EXCEPTION 'Migration blocked: payment_events contains payment_created_at outside valid Unix seconds (2000-2100)';
    END IF;
END $$;

UPDATE payment_events
SET refund_status = CASE
    WHEN refunded_paise = 0 THEN 'none'
    WHEN refunded_paise < amount_paise THEN 'partial'
    ELSE 'full'
END
WHERE (refunded_paise = 0 AND refund_status IS DISTINCT FROM 'none')
   OR (refunded_paise > 0 AND refunded_paise < amount_paise AND refund_status IS DISTINCT FROM 'partial')
   OR (refunded_paise = amount_paise AND refund_status IS DISTINCT FROM 'full');

SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_payment_id_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_gateway_type_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_amount_paise_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_refunded_paise_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_refund_status_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_refund_consistency_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_currency_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_method_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_sender_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_created_at_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_settlement_status_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_settlement_consistency_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_check');
SELECT nexa_drop_constraint_if_exists('payment_events', 'payment_events_check1');

SELECT nexa_ensure_check('payment_events', 'chk_payments_id_v2', $e$char_length(btrim(payment_id)) BETWEEN 1 AND 128 AND payment_id !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_gateway_v2', $e$gateway_type IN ('razorpay', 'cashfree', 'payu')$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_amount_v2', $e$amount_paise > 0 AND amount_paise <= 10000000000$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_refunded_v2', $e$refunded_paise >= 0 AND refunded_paise <= amount_paise$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_ref_status_v2', $e$refund_status IN ('none', 'partial', 'full')$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_ref_consist_v2', $e$(refunded_paise = 0 AND refund_status = 'none') OR (refunded_paise > 0 AND refunded_paise < amount_paise AND refund_status = 'partial') OR (refunded_paise = amount_paise AND refund_status = 'full')$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_currency_v2', $e$currency = 'INR'$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_method_v2', $e$char_length(btrim(method)) BETWEEN 1 AND 32 AND method !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_sender_v2', $e$char_length(sender) <= 120 AND sender !~ '[[:cntrl:]]'$e$);
-- Valid Unix epoch seconds between 2000-01-01 and 2100-01-01 (blocks 0 and millisecond values)
SELECT nexa_ensure_check('payment_events', 'chk_payments_created_at_v2', $e$payment_created_at BETWEEN 946684800 AND 4102444800$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_settle_st_v2', $e$settlement_status IN ('pending', 'settled')$e$);
SELECT nexa_ensure_check('payment_events', 'chk_payments_settle_consist_v2', $e$(settlement_status = 'pending' AND settlement_id IS NULL AND settled_at IS NULL) OR (settlement_status = 'settled' AND settlement_id IS NOT NULL AND char_length(btrim(settlement_id)) BETWEEN 1 AND 128 AND settlement_id !~ '[[:cntrl:]]' AND settled_at IS NOT NULL)$e$);

CREATE INDEX IF NOT EXISTS idx_payment_events_merchant_time
    ON payment_events (merchant_id, received_at DESC);
CREATE INDEX IF NOT EXISTS idx_payment_events_merchant_settlement
    ON payment_events (merchant_id, settlement_status, received_at DESC);
CREATE INDEX IF NOT EXISTS idx_payment_events_received_at
    ON payment_events (received_at);

-- ----------------------------------------------------------------------------
-- 6. Verified Refund Events (Deferred cross-table sum consistency!)
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS refund_events (
    merchant_id TEXT NOT NULL,
    refund_id TEXT NOT NULL,
    payment_id TEXT NOT NULL,
    gateway_type TEXT NOT NULL,
    refund_amount_paise BIGINT NOT NULL,
    refund_status TEXT NOT NULL DEFAULT 'processed',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    PRIMARY KEY (merchant_id, refund_id),
    CONSTRAINT fk_refund_events_payment
        FOREIGN KEY (merchant_id, payment_id)
        REFERENCES payment_events(merchant_id, payment_id)
        ON DELETE CASCADE
);

SELECT nexa_drop_constraint_if_exists('refund_events', 'refund_events_id_check');
SELECT nexa_drop_constraint_if_exists('refund_events', 'refund_events_gateway_check');
SELECT nexa_drop_constraint_if_exists('refund_events', 'refund_events_amount_check');
SELECT nexa_drop_constraint_if_exists('refund_events', 'refund_events_status_check');

SELECT nexa_ensure_check('refund_events', 'chk_refunds_id_v2', $e$char_length(btrim(refund_id)) BETWEEN 1 AND 128 AND refund_id !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('refund_events', 'chk_refunds_gateway_v2', $e$gateway_type IN ('razorpay', 'cashfree', 'payu')$e$);
SELECT nexa_ensure_check('refund_events', 'chk_refunds_amount_v2', $e$refund_amount_paise > 0 AND refund_amount_paise <= 10000000000$e$);
SELECT nexa_ensure_check('refund_events', 'chk_refunds_status_v2', $e$char_length(btrim(refund_status)) BETWEEN 1 AND 32 AND refund_status !~ '[[:cntrl:]]'$e$);

CREATE INDEX IF NOT EXISTS idx_refund_events_payment
    ON refund_events (merchant_id, payment_id);

-- Pre-flight check on existing refund rows before relying on consistency trigger
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM (
            SELECT merchant_id, payment_id, SUM(refund_amount_paise) AS sum_ref
            FROM refund_events
            GROUP BY merchant_id, payment_id
        ) r
        JOIN payment_events p
          ON p.merchant_id = r.merchant_id AND p.payment_id = r.payment_id
        WHERE r.sum_ref != p.refunded_paise
           OR r.sum_ref > p.amount_paise
    ) THEN
        RAISE EXCEPTION 'Migration blocked: refund_events sum disagrees with payment_events.refunded_paise';
    END IF;
END $$;

-- Deferred trigger ensures SUM(refund_events) == payment_events.refunded_paise <= amount_paise at COMMIT.
-- Note: In main.py, persist_refund_and_enqueue must NOT silently clamp with LEAST(); reject over-refunds explicitly.
CREATE OR REPLACE FUNCTION nexa_check_refund_consistency()
RETURNS trigger
LANGUAGE plpgsql
AS $$
DECLARE
    v_pairs RECORD;
    v_amount BIGINT;
    v_refunded BIGINT;
    v_sum BIGINT;
BEGIN
    FOR v_pairs IN
        SELECT DISTINCT m_id, p_id FROM (
            SELECT CASE WHEN TG_OP IN ('INSERT', 'UPDATE') THEN NEW.merchant_id ELSE NULL END AS m_id,
                   CASE WHEN TG_OP IN ('INSERT', 'UPDATE') THEN NEW.payment_id ELSE NULL END AS p_id
            UNION ALL
            SELECT CASE WHEN TG_OP IN ('UPDATE', 'DELETE') THEN OLD.merchant_id ELSE NULL END AS m_id,
                   CASE WHEN TG_OP IN ('UPDATE', 'DELETE') THEN OLD.payment_id ELSE NULL END AS p_id
        ) pairs
        WHERE m_id IS NOT NULL AND p_id IS NOT NULL
    LOOP
        SELECT amount_paise, refunded_paise
          INTO v_amount, v_refunded
        FROM payment_events
        WHERE merchant_id = v_pairs.m_id AND payment_id = v_pairs.p_id;

        -- Skip cleanly if parent payment_events row was deleted via ON DELETE CASCADE
        IF NOT FOUND THEN
            CONTINUE;
        END IF;

        SELECT COALESCE(SUM(refund_amount_paise), 0)
          INTO v_sum
        FROM refund_events
        WHERE merchant_id = v_pairs.m_id AND payment_id = v_pairs.p_id;

        IF v_sum > v_amount THEN
            RAISE EXCEPTION 'Refund sum (%) exceeds payment amount (%) for %:%',
                v_sum, v_amount, v_pairs.m_id, v_pairs.p_id;
        END IF;
        IF v_sum != v_refunded THEN
            RAISE EXCEPTION 'Refund sum (%) mismatches payment_events.refunded_paise (%) for %:%',
                v_sum, v_refunded, v_pairs.m_id, v_pairs.p_id;
        END IF;
    END LOOP;
    RETURN NULL;
END;
$$;

DROP TRIGGER IF EXISTS trg_refunds_consistency ON refund_events;
CREATE CONSTRAINT TRIGGER trg_refunds_consistency
AFTER INSERT OR UPDATE OR DELETE ON refund_events
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION nexa_check_refund_consistency();

DROP TRIGGER IF EXISTS trg_payments_refund_consistency ON payment_events;
CREATE CONSTRAINT TRIGGER trg_payments_refund_consistency
AFTER UPDATE OF refunded_paise, amount_paise ON payment_events
DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW
EXECUTE FUNCTION nexa_check_refund_consistency();

-- ----------------------------------------------------------------------------
-- 7. Outbox Alert Jobs (FCM Worker Queue)
-- ----------------------------------------------------------------------------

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
    CONSTRAINT fk_alert_jobs_payment
        FOREIGN KEY (merchant_id, payment_id)
        REFERENCES payment_events(merchant_id, payment_id)
        ON DELETE CASCADE
);

ALTER TABLE alert_jobs ADD COLUMN IF NOT EXISTS job_type TEXT NOT NULL DEFAULT 'payment';
ALTER TABLE alert_jobs ADD COLUMN IF NOT EXISTS dedupe_key TEXT NOT NULL DEFAULT '';
ALTER TABLE alert_jobs ADD COLUMN IF NOT EXISTS amount_override_paise BIGINT;
ALTER TABLE alert_jobs ALTER COLUMN payment_id DROP NOT NULL;

UPDATE alert_jobs
SET dedupe_key = payment_id
WHERE (dedupe_key IS NULL OR char_length(dedupe_key) = 0)
  AND payment_id IS NOT NULL;

UPDATE alert_jobs
SET dedupe_key = 'legacy_' || job_id::text
WHERE dedupe_key IS NULL OR char_length(dedupe_key) = 0;

-- Fix: exhausted processing jobs missing lease become 'dead', never stuck 'failed'
UPDATE alert_jobs
SET status = CASE WHEN attempts >= max_attempts THEN 'dead' ELSE 'failed' END,
    last_error = COALESCE(last_error, 'recovered_missing_lease'),
    locked_until = NULL,
    claim_id = NULL
WHERE status = 'processing'
  AND (claim_id IS NULL OR locked_until IS NULL);

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM alert_jobs
        WHERE job_type = 'refund'
          AND (payment_id IS NULL OR amount_override_paise IS NULL OR amount_override_paise <= 0)
    ) THEN
        RAISE EXCEPTION 'Migration blocked: alert_jobs contains refund rows missing payment_id or amount_override_paise';
    END IF;
    IF EXISTS (
        SELECT 1 FROM alert_jobs
        WHERE amount_override_paise IS NOT NULL
          AND (amount_override_paise <= 0 OR amount_override_paise > 10000000000)
    ) THEN
        RAISE EXCEPTION 'Migration blocked: alert_jobs contains out-of-range amount_override_paise';
    END IF;
END $$;

SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_merchant_id_payment_id_device_id_key');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_job_type_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_dedupe_key_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_device_id_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_status_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_attempts_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_payload_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_processing_lease_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_amount_override_paise_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_check');
SELECT nexa_drop_constraint_if_exists('alert_jobs', 'alert_jobs_check1');

SELECT nexa_ensure_check('alert_jobs', 'chk_jobs_type_v2', $e$job_type IN ('payment', 'refund', 'test')$e$);
SELECT nexa_ensure_check('alert_jobs', 'chk_jobs_dedupe_v2', $e$char_length(btrim(dedupe_key)) BETWEEN 1 AND 128 AND dedupe_key !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('alert_jobs', 'chk_jobs_device_v2', $e$device_id ~ '\A[A-Za-z0-9_-]{1,64}\Z'$e$);
SELECT nexa_ensure_check('alert_jobs', 'chk_jobs_status_v2', $e$status IN ('pending', 'processing', 'sent', 'failed', 'dead')$e$);
SELECT nexa_ensure_check('alert_jobs', 'chk_jobs_attempts_v2', $e$attempts >= 0 AND max_attempts BETWEEN 1 AND 20$e$);
SELECT nexa_ensure_check('alert_jobs', 'chk_jobs_payload_v2', $e$(job_type = 'test' AND payment_id IS NULL AND amount_override_paise IS NULL) OR (job_type = 'payment' AND payment_id IS NOT NULL AND dedupe_key = payment_id AND amount_override_paise IS NULL) OR (job_type = 'refund' AND payment_id IS NOT NULL AND amount_override_paise IS NOT NULL AND amount_override_paise BETWEEN 1 AND 10000000000)$e$);
SELECT nexa_ensure_check('alert_jobs', 'chk_jobs_lease_v2', $e$status != 'processing' OR (claim_id IS NOT NULL AND locked_until IS NOT NULL)$e$);

CREATE UNIQUE INDEX IF NOT EXISTS uq_alert_jobs_dedupe
    ON alert_jobs (merchant_id, job_type, dedupe_key, device_id);
CREATE INDEX IF NOT EXISTS idx_alert_jobs_claimable
    ON alert_jobs (next_retry_at, job_id)
    WHERE status IN ('pending', 'failed');
CREATE INDEX IF NOT EXISTS idx_alert_jobs_processing_lease
    ON alert_jobs (locked_until)
    WHERE status = 'processing';
CREATE INDEX IF NOT EXISTS idx_alert_jobs_cleanup
    ON alert_jobs (updated_at, job_id)
    WHERE status IN ('sent', 'dead');
CREATE INDEX IF NOT EXISTS idx_alert_jobs_device_active
    ON alert_jobs (merchant_id, device_id)
    WHERE status IN ('pending', 'failed');
CREATE INDEX IF NOT EXISTS idx_alert_jobs_payment_id
    ON alert_jobs (merchant_id, payment_id, updated_at DESC)
    WHERE payment_id IS NOT NULL;

DROP TRIGGER IF EXISTS trg_alert_jobs_updated_at ON alert_jobs;
CREATE TRIGGER trg_alert_jobs_updated_at
BEFORE UPDATE ON alert_jobs
FOR EACH ROW
EXECUTE FUNCTION nexa_set_updated_at();

-- FOR EACH ROW avoids waking workers on 0-row inserts/duplicates; PG auto-dedups
-- identical (channel, payload) notifications within the same transaction.
CREATE OR REPLACE FUNCTION nexa_notify_alert_job()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM pg_notify('nexa_alert_jobs', 'new');
    RETURN NULL;
END;
$$;

DROP TRIGGER IF EXISTS trg_alert_jobs_notify ON alert_jobs;
DROP TRIGGER IF EXISTS trg_alert_jobs_notify_insert ON alert_jobs;
CREATE TRIGGER trg_alert_jobs_notify_insert
AFTER INSERT ON alert_jobs
FOR EACH ROW
EXECUTE FUNCTION nexa_notify_alert_job();

DROP TRIGGER IF EXISTS trg_alert_jobs_notify_requeue ON alert_jobs;
CREATE TRIGGER trg_alert_jobs_notify_requeue
AFTER UPDATE OF status ON alert_jobs
FOR EACH ROW
WHEN (NEW.status = 'pending' AND OLD.status IS DISTINCT FROM 'pending')
EXECUTE FUNCTION nexa_notify_alert_job();

-- ----------------------------------------------------------------------------
-- 8. Webhook Audit Timeline (no FK so unknown/invalid probes are still logged)
-- ----------------------------------------------------------------------------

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

SELECT nexa_drop_constraint_if_exists('webhook_audit_logs', 'webhook_audit_logs_gateway_check');

SELECT nexa_ensure_check('webhook_audit_logs', 'chk_audit_mid_v2', $e$char_length(merchant_id) BETWEEN 1 AND 64 AND merchant_id !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('webhook_audit_logs', 'chk_audit_gw_v2', $e$gateway_type IN ('razorpay', 'cashfree', 'payu')$e$);
SELECT nexa_ensure_check('webhook_audit_logs', 'chk_audit_pay_id_v2', $e$payment_id IS NULL OR (char_length(payment_id) <= 128 AND payment_id !~ '[[:cntrl:]]')$e$);
SELECT nexa_ensure_check('webhook_audit_logs', 'chk_audit_event_v2', $e$char_length(btrim(event_type)) BETWEEN 1 AND 64 AND event_type !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('webhook_audit_logs', 'chk_audit_status_v2', $e$char_length(btrim(status)) BETWEEN 1 AND 48 AND status !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('webhook_audit_logs', 'chk_audit_detail_v2', $e$detail IS NULL OR (char_length(detail) <= 240 AND detail !~ '[[:cntrl:]]')$e$);

CREATE INDEX IF NOT EXISTS idx_audit_merchant_time
    ON webhook_audit_logs (merchant_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_audit_payment_id
    ON webhook_audit_logs (payment_id)
    WHERE payment_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_audit_created_at
    ON webhook_audit_logs (created_at);

-- ----------------------------------------------------------------------------
-- 9. Read-Only Gateway Reconciliation Credentials (MultiFernet encrypted)
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS reconciliation_configs (
    merchant_id TEXT PRIMARY KEY REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    gateway_type TEXT NOT NULL,
    api_key_enc TEXT NOT NULL,
    api_secret_enc TEXT NOT NULL,
    last_reconciled_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

SELECT nexa_drop_constraint_if_exists('reconciliation_configs', 'reconciliation_configs_gateway_check');
SELECT nexa_drop_constraint_if_exists('reconciliation_configs', 'reconciliation_configs_secret_len_check');

SELECT nexa_ensure_check('reconciliation_configs', 'chk_reconcile_gw_v2', $e$gateway_type IN ('razorpay', 'cashfree', 'payu')$e$);
SELECT nexa_ensure_check('reconciliation_configs', 'chk_reconcile_enc_v2', $e$char_length(api_key_enc) >= 16 AND api_key_enc !~ '[[:space:][:cntrl:]]' AND char_length(api_secret_enc) >= 16 AND api_secret_enc !~ '[[:space:][:cntrl:]]'$e$);

-- Prevents storing e.g. Cashfree API keys on a Razorpay merchant (NO ON UPDATE CASCADE
-- so changing merchants.gateway_type forces explicit deletion/replacement of old keys).
SELECT nexa_ensure_fk(
    'reconciliation_configs',
    'fk_reconcile_merchant_gateway',
    'FOREIGN KEY (merchant_id, gateway_type) REFERENCES merchants(merchant_id, gateway_type) ON DELETE CASCADE'
);

DROP TRIGGER IF EXISTS trg_reconciliation_configs_updated_at ON reconciliation_configs;
CREATE TRIGGER trg_reconciliation_configs_updated_at
BEFORE UPDATE ON reconciliation_configs
FOR EACH ROW
EXECUTE FUNCTION nexa_set_updated_at();

-- ----------------------------------------------------------------------------
-- 10. Remote App Version & Update Prompt Config
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS app_config (
    platform TEXT PRIMARY KEY,
    min_supported_version_code INT NOT NULL DEFAULT 1,
    latest_version_code INT NOT NULL DEFAULT 1,
    latest_version_name TEXT NOT NULL DEFAULT '1.0.0',
    update_url TEXT NOT NULL DEFAULT '',
    force_message TEXT NOT NULL DEFAULT 'कृपया आगे उपयोग करने के लिए ऐप अपडेट करें।',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

INSERT INTO app_config (platform)
VALUES ('android')
ON CONFLICT (platform) DO NOTHING;

UPDATE app_config
SET latest_version_code = GREATEST(latest_version_code, min_supported_version_code)
WHERE latest_version_code < min_supported_version_code;

UPDATE app_config
SET update_url = ''
WHERE update_url != ''
  AND (
      char_length(update_url) > 512
      OR update_url !~ '\Ahttps://[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[0-9]{1,5})?(?:/[^\s[:cntrl:]]*)?\Z'
      OR update_url ~ '\.\.'
  );

SELECT nexa_drop_constraint_if_exists('app_config', 'app_config_version_check');
SELECT nexa_drop_constraint_if_exists('app_config', 'app_config_url_check');

SELECT nexa_ensure_check('app_config', 'chk_app_cfg_platform_v2', $e$platform ~ '\A[a-z0-9_-]{1,16}\Z'$e$);
SELECT nexa_ensure_check('app_config', 'chk_app_cfg_version_v2', $e$min_supported_version_code >= 1 AND latest_version_code >= min_supported_version_code$e$);
SELECT nexa_ensure_check('app_config', 'chk_app_cfg_url_v2', $e$update_url = '' OR (char_length(update_url) <= 512 AND update_url ~ '\Ahttps://[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[0-9]{1,5})?(?:/[^\s[:cntrl:]]*)?\Z' AND update_url !~ '\.\.')$e$);

DROP TRIGGER IF EXISTS trg_app_config_updated_at ON app_config;
CREATE TRIGGER trg_app_config_updated_at
BEFORE UPDATE ON app_config
FOR EACH ROW
EXECUTE FUNCTION nexa_set_updated_at();

-- ----------------------------------------------------------------------------
-- 11. PostgreSQL Rate-Limit Fallback (HOT-tuned) & Key-Value Meta
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS rate_limits (
    bucket_key TEXT PRIMARY KEY,
    window_start_ts BIGINT NOT NULL,
    request_count INT NOT NULL
) WITH (fillfactor = 70);

ALTER TABLE rate_limits SET (fillfactor = 70);

SELECT nexa_drop_constraint_if_exists('rate_limits', 'rate_limits_window_check');
SELECT nexa_drop_constraint_if_exists('rate_limits', 'rate_limits_count_check');

SELECT nexa_ensure_check('rate_limits', 'chk_rate_limits_window_v2', $e$window_start_ts >= 0$e$);
SELECT nexa_ensure_check('rate_limits', 'chk_rate_limits_count_v2', $e$request_count >= 1$e$);

CREATE INDEX IF NOT EXISTS idx_rate_limits_window
    ON rate_limits (window_start_ts);

CREATE TABLE IF NOT EXISTS meta (
    key TEXT PRIMARY KEY,
    value TEXT NOT NULL
);

SELECT nexa_drop_constraint_if_exists('meta', 'meta_key_check');
SELECT nexa_ensure_check('meta', 'chk_meta_key_v2', $e$char_length(btrim(key)) BETWEEN 1 AND 128$e$);

-- ----------------------------------------------------------------------------
-- 12. Admin Auth (RBAC: superadmin / support + TOTP 2FA + Append-Only Audit)
-- ----------------------------------------------------------------------------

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

ALTER TABLE admin_users ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

UPDATE admin_users
SET username = lower(btrim(username))
WHERE username IS DISTINCT FROM lower(btrim(username));

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM admin_users
        WHERE password_hash !~ '\Ascrypt\$[0-9]+\$[0-9]+\$[0-9]+\$[0-9a-f]{32}\$[0-9a-f]{64}\Z'
    ) THEN
        RAISE EXCEPTION 'Migration blocked: admin_users contains password_hash not in scrypt format';
    END IF;
END $$;

SELECT nexa_drop_constraint_if_exists('admin_users', 'admin_users_username_check');
SELECT nexa_drop_constraint_if_exists('admin_users', 'admin_users_password_hash_check');
SELECT nexa_drop_constraint_if_exists('admin_users', 'admin_users_role_check');
SELECT nexa_drop_constraint_if_exists('admin_users', 'admin_users_totp_check');
SELECT nexa_drop_constraint_if_exists('admin_users', 'admin_users_failed_attempts_check');

SELECT nexa_ensure_check('admin_users', 'chk_admin_username_v2', $e$username ~ '\A[a-z0-9._-]{3,40}\Z'$e$);
SELECT nexa_ensure_check('admin_users', 'chk_admin_password_v2', $e$password_hash ~ '\Ascrypt\$[0-9]+\$[0-9]+\$[0-9]+\$[0-9a-f]{32}\$[0-9a-f]{64}\Z'$e$);
SELECT nexa_ensure_check('admin_users', 'chk_admin_role_v2', $e$role IN ('superadmin', 'support')$e$);
SELECT nexa_ensure_check('admin_users', 'chk_admin_totp_v2', $e$(totp_enabled = FALSE OR totp_secret_enc IS NOT NULL) AND (last_totp_step IS NULL OR last_totp_step >= 0)$e$);
SELECT nexa_ensure_check('admin_users', 'chk_admin_fails_v2', $e$failed_attempts >= 0$e$);

DROP TRIGGER IF EXISTS trg_admin_users_updated_at ON admin_users;
CREATE TRIGGER trg_admin_users_updated_at
BEFORE UPDATE ON admin_users
FOR EACH ROW
EXECUTE FUNCTION nexa_set_updated_at();

CREATE TABLE IF NOT EXISTS admin_sessions (
    token_hash TEXT PRIMARY KEY,
    admin_id BIGINT NOT NULL REFERENCES admin_users(admin_id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

SELECT nexa_drop_constraint_if_exists('admin_sessions', 'admin_sessions_token_hash_check');
SELECT nexa_drop_constraint_if_exists('admin_sessions', 'admin_sessions_expiry_check');

SELECT nexa_ensure_check('admin_sessions', 'chk_admin_sess_hash_v2', $e$token_hash ~ '\A[0-9a-f]{64}\Z'$e$);
SELECT nexa_ensure_check('admin_sessions', 'chk_admin_sess_exp_v2', $e$expires_at > created_at$e$);

CREATE INDEX IF NOT EXISTS idx_admin_sessions_exp
    ON admin_sessions (expires_at);
CREATE INDEX IF NOT EXISTS idx_admin_sessions_admin_id
    ON admin_sessions (admin_id);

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

SELECT nexa_drop_constraint_if_exists('admin_audit_logs', 'admin_audit_logs_role_check');

SELECT nexa_ensure_check('admin_audit_logs', 'chk_admin_audit_role_v2', $e$admin_role IN ('superadmin', 'support')$e$);
SELECT nexa_ensure_check('admin_audit_logs', 'chk_admin_audit_action_v2', $e$char_length(btrim(action)) BETWEEN 1 AND 64 AND action !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('admin_audit_logs', 'chk_admin_audit_detail_v2', $e$detail IS NULL OR (char_length(detail) <= 240 AND detail !~ '[[:cntrl:]]')$e$);

CREATE INDEX IF NOT EXISTS idx_admin_audit_time
    ON admin_audit_logs (created_at DESC);

-- Make admin_audit_logs append-only (UPDATE always blocked; DELETE allowed only inside nexa_cleanup_old_data).
-- Also REVOKE UPDATE, DELETE, TRUNCATE ON admin_audit_logs FROM your API DB role in production.
CREATE OR REPLACE FUNCTION nexa_protect_admin_audit_logs()
RETURNS trigger
LANGUAGE plpgsql
AS $$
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
CREATE TRIGGER trg_admin_audit_immutable
BEFORE UPDATE OR DELETE ON admin_audit_logs
FOR EACH ROW
EXECUTE FUNCTION nexa_protect_admin_audit_logs();

-- ----------------------------------------------------------------------------
-- 13. Free Community Referral Badges (no hot-path payment trigger, no cycles)
-- ----------------------------------------------------------------------------

CREATE TABLE IF NOT EXISTS referral_codes (
    merchant_id TEXT PRIMARY KEY REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    code TEXT UNIQUE NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

SELECT nexa_drop_constraint_if_exists('referral_codes', 'referral_codes_code_check');
SELECT nexa_ensure_check('referral_codes', 'chk_ref_codes_v2', $e$code ~ '\A[A-Z0-9]{6,32}\Z'$e$);

CREATE TABLE IF NOT EXISTS referrals (
    referred_merchant_id TEXT PRIMARY KEY REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    referrer_merchant_id TEXT NOT NULL REFERENCES merchants(merchant_id) ON DELETE CASCADE,
    verified BOOLEAN NOT NULL DEFAULT FALSE,
    verified_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

UPDATE referrals
SET verified_at = NOW()
WHERE verified = TRUE AND verified_at IS NULL;

SELECT nexa_drop_constraint_if_exists('referrals', 'referrals_no_self_check');
SELECT nexa_drop_constraint_if_exists('referrals', 'referrals_verified_ts_check');

SELECT nexa_ensure_check('referrals', 'chk_referrals_no_self_v2', $e$referred_merchant_id != referrer_merchant_id$e$);
SELECT nexa_ensure_check('referrals', 'chk_referrals_verified_v2', $e$verified = FALSE OR verified_at IS NOT NULL$e$);

CREATE INDEX IF NOT EXISTS idx_referrals_referrer
    ON referrals (referrer_merchant_id, verified);
CREATE INDEX IF NOT EXISTS idx_referrals_unverified
    ON referrals (referred_merchant_id)
    WHERE verified = FALSE;

-- Blocks self, 2-hop (A<->B), and multi-hop (A->B->C->A) referral cycles using 64-bit advisory lock
CREATE OR REPLACE FUNCTION nexa_prevent_circular_referral()
RETURNS trigger
LANGUAGE plpgsql
AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(hashtextextended('nexa_referral_graph', 0));

    IF EXISTS (
        WITH RECURSIVE upstream AS (
            SELECT NEW.referrer_merchant_id AS merchant_id, 0 AS depth
            UNION ALL
            SELECT r.referrer_merchant_id, u.depth + 1
            FROM upstream u
            JOIN referrals r ON r.referred_merchant_id = u.merchant_id
            WHERE u.depth < 50
              AND r.referred_merchant_id <> NEW.referred_merchant_id
        )
        SELECT 1
        FROM upstream
        WHERE merchant_id = NEW.referred_merchant_id
    ) THEN
        RAISE EXCEPTION 'Circular referral involving % and % is not allowed',
            NEW.referrer_merchant_id, NEW.referred_merchant_id;
    END IF;
    RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_prevent_circular_referral ON referrals;
CREATE TRIGGER trg_prevent_circular_referral
BEFORE INSERT OR UPDATE OF referrer_merchant_id, referred_merchant_id ON referrals
FOR EACH ROW
EXECUTE FUNCTION nexa_prevent_circular_referral();

-- Removed hot-path payment_events trigger; call nexa_verify_pending_referrals() periodically from worker.py
DROP TRIGGER IF EXISTS trg_verify_referral ON payment_events;
DROP FUNCTION IF EXISTS nexa_verify_referral_on_first_payment();

CREATE OR REPLACE FUNCTION nexa_verify_pending_referrals(p_min_amount_paise BIGINT DEFAULT 1000)
RETURNS INT
LANGUAGE plpgsql
AS $$
DECLARE
    v_updated INT;
BEGIN
    UPDATE referrals r
    SET verified = TRUE,
        verified_at = NOW()
    WHERE r.verified = FALSE
      AND EXISTS (
          SELECT 1
          FROM payment_events p
          WHERE p.merchant_id = r.referred_merchant_id
            AND (p.amount_paise - p.refunded_paise) >= p_min_amount_paise
      );
    GET DIAGNOSTICS v_updated = ROW_COUNT;
    RETURN v_updated;
END;
$$;

-- ----------------------------------------------------------------------------
-- 14. Web Account Deletion Requests (Play Store compliance + PII scrubbing)
-- ----------------------------------------------------------------------------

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

ALTER TABLE account_delete_requests ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

UPDATE account_delete_requests
SET handled_by = 'legacy_admin'
WHERE status IN ('completed', 'rejected')
  AND (handled_by IS NULL OR char_length(btrim(handled_by)) = 0);

UPDATE account_delete_requests
SET handled_by = NULL
WHERE status = 'pending'
  AND handled_by IS NOT NULL;

UPDATE account_delete_requests
SET phone_or_email = '[redacted]'
WHERE char_length(btrim(phone_or_email)) < 5;

SELECT nexa_drop_constraint_if_exists('account_delete_requests', 'account_delete_requests_contact_check');
SELECT nexa_drop_constraint_if_exists('account_delete_requests', 'account_delete_requests_status_check');

SELECT nexa_ensure_check('account_delete_requests', 'chk_delreq_contact_v2', $e$char_length(btrim(phone_or_email)) BETWEEN 5 AND 120 AND char_length(phone_or_email) <= 120 AND phone_or_email !~ '[[:cntrl:]]'$e$);
SELECT nexa_ensure_check('account_delete_requests', 'chk_delreq_mid_v2', $e$merchant_id IS NULL OR merchant_id ~ '\A[A-Za-z0-9_-]{3,64}\Z'$e$);
SELECT nexa_ensure_check('account_delete_requests', 'chk_delreq_status_v2', $e$status IN ('pending', 'completed', 'rejected')$e$);
SELECT nexa_ensure_check('account_delete_requests', 'chk_delreq_handled_v2', $e$(status = 'pending' AND handled_by IS NULL) OR (status IN ('completed', 'rejected') AND handled_by IS NOT NULL AND char_length(btrim(handled_by)) BETWEEN 1 AND 40)$e$);

CREATE INDEX IF NOT EXISTS idx_delete_requests_status_time
    ON account_delete_requests (status, created_at DESC);

DROP TRIGGER IF EXISTS trg_account_delete_requests_updated_at ON account_delete_requests;
CREATE TRIGGER trg_account_delete_requests_updated_at
BEFORE UPDATE ON account_delete_requests
FOR EACH ROW
EXECUTE FUNCTION nexa_set_updated_at();

-- ----------------------------------------------------------------------------
-- 15. Batched Retention & PII Scrub Helper (call periodically from worker.py)
-- ----------------------------------------------------------------------------

CREATE OR REPLACE FUNCTION nexa_cleanup_old_data(
    p_batch_size INT DEFAULT 10000,
    p_job_days INT DEFAULT 14,
    p_audit_days INT DEFAULT 90,
    p_admin_audit_days INT DEFAULT 365,
    p_event_days INT DEFAULT 365,
    p_pii_scrub_days INT DEFAULT 30,
    p_delreq_days INT DEFAULT 180
) RETURNS TABLE(table_name TEXT, affected_rows INT)
LANGUAGE plpgsql
AS $$
DECLARE
    v_n INT;
    v_batch INT := GREATEST(100, LEAST(p_batch_size, 50000));
BEGIN
    DELETE FROM alert_jobs
    WHERE job_id IN (
        SELECT job_id FROM alert_jobs
        WHERE status IN ('sent', 'dead')
          AND updated_at < NOW() - make_interval(days => p_job_days)
        ORDER BY updated_at ASC, job_id ASC
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    table_name := 'alert_jobs'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM rate_limits
    WHERE bucket_key IN (
        SELECT bucket_key FROM rate_limits
        WHERE window_start_ts < EXTRACT(EPOCH FROM (NOW() - INTERVAL '1 hour'))::bigint
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    table_name := 'rate_limits'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM admin_sessions
    WHERE token_hash IN (
        SELECT token_hash FROM admin_sessions
        WHERE expires_at < NOW()
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    table_name := 'admin_sessions'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM staff_invites
    WHERE invite_code_hash IN (
        SELECT invite_code_hash FROM staff_invites
        WHERE expires_at < NOW() - INTERVAL '7 days' OR revoked = TRUE
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    table_name := 'staff_invites'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM webhook_audit_logs
    WHERE audit_id IN (
        SELECT audit_id FROM webhook_audit_logs
        WHERE created_at < NOW() - make_interval(days => p_audit_days)
        ORDER BY created_at ASC, audit_id ASC
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    table_name := 'webhook_audit_logs'; affected_rows := v_n; RETURN NEXT;

    -- Scrub PII from closed deletion requests after p_pii_scrub_days
    UPDATE account_delete_requests
    SET phone_or_email = '[redacted]',
        reason = NULL
    WHERE request_id IN (
        SELECT request_id FROM account_delete_requests
        WHERE status IN ('completed', 'rejected')
          AND updated_at < NOW() - make_interval(days => p_pii_scrub_days)
          AND (phone_or_email != '[redacted]' OR reason IS NOT NULL)
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    table_name := 'account_delete_requests_scrubbed'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM account_delete_requests
    WHERE request_id IN (
        SELECT request_id FROM account_delete_requests
        WHERE status IN ('completed', 'rejected')
          AND updated_at < NOW() - make_interval(days => p_delreq_days)
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    table_name := 'account_delete_requests'; affected_rows := v_n; RETURN NEXT;

    -- Delete expired admin_audit_logs safely inside explicit local purge flag
    PERFORM set_config('nexa.allow_audit_purge', 'on', true);
    DELETE FROM admin_audit_logs
    WHERE log_id IN (
        SELECT log_id FROM admin_audit_logs
        WHERE created_at < NOW() - make_interval(days => p_admin_audit_days)
        ORDER BY created_at ASC, log_id ASC
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    PERFORM set_config('nexa.allow_audit_purge', 'off', true);
    table_name := 'admin_audit_logs'; affected_rows := v_n; RETURN NEXT;

    DELETE FROM payment_events
    WHERE (merchant_id, payment_id) IN (
        SELECT merchant_id, payment_id FROM payment_events
        WHERE received_at < NOW() - make_interval(days => p_event_days)
        ORDER BY received_at ASC
        LIMIT v_batch
    );
    GET DIAGNOSTICS v_n = ROW_COUNT;
    table_name := 'payment_events'; affected_rows := v_n; RETURN NEXT;
END;
$$;

RESET lock_timeout;
RESET statement_timeout;

-- ----------------------------------------------------------------------------
-- Optional Post-Cutover Cleanup (run ONLY after verifying old paid API is gone):
--   ALTER TABLE merchants DROP COLUMN IF EXISTS trial_ends_at;
--   ALTER TABLE merchants DROP COLUMN IF EXISTS plan_expires_at;
--   ALTER TABLE merchants DROP COLUMN IF EXISTS grace_days;
--   -- Legacy 'subscription_orders' table is untouched to avoid accidental data loss.
-- ----------------------------------------------------------------------------
