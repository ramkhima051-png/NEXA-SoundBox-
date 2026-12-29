from __future__ import annotations

from contextlib import asynccontextmanager
import logging
import time
from typing import Any, Optional
import uuid

import asyncpg
from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request, Response
from fastapi.middleware.cors import CORSMiddleware
from pydantic import BaseModel, Field

from common import (
    FCM_TOKEN_PATTERN,
    MAX_AMOUNT_PAISE,
    MAX_DEVICE_LABEL_LENGTH,
    MAX_SENDER_LENGTH,
    configure_logging,
    decrypt_secret,
    encrypt_secret,
    free_plan_status,
    get_env,
    init_firebase,
    load_multi_fernet,
    normalize_method,
    parse_rupees_to_paise,
    parse_strict_json,
    sanitize_text,
    verify_cashfree_signature,
    verify_payu_reverse_hash,
    verify_razorpay_signature,
)
from db_router import create_router_from_env
from enterprise import (
    create_staff_invite,
    ensure_referral_code,
    get_merchant_member_role,
    normalize_referral_code,
    redeem_staff_invite,
    require_merchant_role,
    resolve_account_delete_request,
    save_reconciliation_config,
    submit_account_delete_request,
    validate_device_id,
    validate_merchant_id,
)
from observability import create_request_timing_middleware, metrics, send_ops_alert
from security_v2 import (
    VerifiedIdentity,
    _client_ip,
    enforce_rate_limit,
    rate_limiter,
    verify_admin_api_key,
    verify_app_check_if_required,
    verify_firebase_user,
    verify_metrics_api_key,
)

logger = configure_logging("nexa-api")

MAX_WEBHOOK_BYTES = 1_048_576  # 1 MB
MAX_WEBHOOK_SKEW_SEC = 300


class MerchantRegisterRequest(BaseModel):
    merchant_id: str = Field(..., min_length=3, max_length=64)
    gateway_type: str = Field(..., pattern="^(razorpay|cashfree|payu)$")
    webhook_secret: str = Field(..., min_length=8, max_length=256)
    owner_email: Optional[str] = Field(default=None, max_length=254)


class DeviceRegisterRequest(BaseModel):
    device_id: str = Field(..., min_length=1, max_length=64)
    device_label: str = Field(default="SoundBox Device", min_length=1, max_length=64)
    fcm_token: str = Field(..., min_length=20, max_length=4096)


class InviteCreateRequest(BaseModel):
    max_uses: int = Field(default=1, ge=1, le=20)
    ttl_hours: int = Field(default=24, ge=1, le=168)


class InviteRedeemRequest(BaseModel):
    invite_code: str = Field(..., min_length=8, max_length=64)


class ReconciliationConfigRequest(BaseModel):
    gateway_type: str = Field(..., pattern="^(razorpay|cashfree|payu)$")
    api_key: str = Field(..., min_length=4, max_length=256)
    api_secret: str = Field(..., min_length=4, max_length=256)


class ReferralAttachRequest(BaseModel):
    referral_code: str = Field(..., min_length=6, max_length=32)


class AccountDeleteRequestBody(BaseModel):
    phone_or_email: str = Field(..., min_length=5, max_length=120)
    merchant_id: Optional[str] = Field(default=None, min_length=3, max_length=64)
    reason: Optional[str] = Field(default=None, max_length=240)


class AccountDeleteResolveBody(BaseModel):
    status: str = Field(..., pattern="^(completed|rejected)$")
    handled_by: str = Field(..., min_length=1, max_length=40)


class MerchantStatusBody(BaseModel):
    plan_status: str = Field(..., pattern="^(active|suspended)$")


@asynccontextmanager
async def lifespan(app: FastAPI):
    router = create_router_from_env(require_direct=False)
    await router.startup()
    app.state.router = router
    init_firebase(logger)
    logger.info("NEXA SoundBox API started")
    try:
        yield
    finally:
        await rate_limiter.close()
        await router.shutdown()
        logger.info("NEXA SoundBox API stopped cleanly")


app = FastAPI(title="NEXA SoundBox API", version="2.0.0", lifespan=lifespan)

raw_origins = get_env("CORS_ALLOWED_ORIGINS", "")
allowed_origins = [o.strip() for o in raw_origins.split(",") if o.strip()] if raw_origins else []
if allowed_origins:
    app.add_middleware(
        CORSMiddleware,
        allow_origins=allowed_origins,
        allow_credentials=False,
        allow_methods=["GET", "POST", "PUT", "DELETE", "OPTIONS"],
        allow_headers=[
            "Authorization",
            "Content-Type",
            "X-Admin-Key",
            "X-Metrics-Key",
            "X-Firebase-AppCheck",
        ],
    )

app.middleware("http")(create_request_timing_middleware())


def _get_router(request: Request):
    router = getattr(request.app.state, "router", None)
    if router is None or not router.is_ready:
        raise HTTPException(status_code=503, detail="Database router unavailable")
    return router


async def _log_audit(
    conn: asyncpg.Connection,
    *,
    merchant_id: str,
    gateway_type: str,
    payment_id: Optional[str],
    event_type: str,
    signature_ok: bool,
    status: str,
    detail: Optional[str] = None,
) -> None:
    try:
        await conn.execute(
            """
            INSERT INTO webhook_audit_logs (
                merchant_id, gateway_type, payment_id, event_type,
                signature_ok, status, detail
            )
            VALUES ($1, $2, $3, $4, $5, $6, $7)
            """,
            sanitize_text(merchant_id, 64) or "unknown",
            gateway_type,
            sanitize_text(payment_id, 128) if payment_id else None,
            sanitize_text(event_type, 64) or "unknown",
            bool(signature_ok),
            sanitize_text(status, 48) or "error",
            sanitize_text(detail, 240) if detail else None,
        )
    except Exception as exc:
        logger.warning("Failed to write webhook audit log: %s", exc)


async def _enqueue_merchant_jobs(
    conn: asyncpg.Connection,
    *,
    merchant_id: str,
    job_type: str,
    dedupe_key: str,
    payment_id: Optional[str],
    amount_override_paise: Optional[int] = None,
) -> int:
    rows = await conn.fetch(
        "SELECT device_id FROM device_tokens WHERE merchant_id = $1",
        merchant_id,
    )
    enqueued = 0
    for r in rows:
        inserted = await conn.fetchval(
            """
            INSERT INTO alert_jobs (
                merchant_id, job_type, dedupe_key, payment_id, device_id, amount_override_paise
            )
            VALUES ($1, $2, $3, $4, $5, $6)
            ON CONFLICT (merchant_id, job_type, dedupe_key, device_id) DO NOTHING
            RETURNING job_id
            """,
            merchant_id,
            job_type,
            dedupe_key,
            payment_id,
            r["device_id"],
            amount_override_paise,
        )
        if inserted is not None:
            enqueued += 1
    return enqueued


async def _record_secret_failure(router, merchant_id: str, gateway_type: str) -> None:
    try:
        async with router.primary_tx() as conn:
            row = await conn.fetchrow(
                """
                UPDATE merchants
                SET secret_fail_count = secret_fail_count + 1,
                    last_secret_fail_at = NOW(),
                    secret_mismatch_alert = CASE
                        WHEN secret_fail_count + 1 >= 5 THEN TRUE
                        ELSE secret_mismatch_alert
                    END
                WHERE merchant_id = $1
                RETURNING secret_fail_count, secret_mismatch_alert
                """,
                merchant_id,
            )
        if row and row["secret_mismatch_alert"]:
            await send_ops_alert(
                "NEXA webhook signature mismatch alert",
                f"merchant={merchant_id} gateway={gateway_type} fails={row['secret_fail_count']}",
                severity="critical",
                meta={"merchant_id": merchant_id, "gateway": gateway_type},
            )
    except Exception as exc:
        logger.warning("Failed to record secret mismatch: %s", exc)


@app.get("/health")
async def health(request: Request) -> dict[str, Any]:
    router = _get_router(request)
    info = await router.healthcheck()
    if not info.get("ok"):
        raise HTTPException(status_code=503, detail=info)
    return info


@app.get("/metrics")
async def prometheus_metrics(
    request: Request,
    _: None = Depends(verify_metrics_api_key),
) -> Response:
    router = getattr(request.app.state, "router", None)
    if router is not None and router.is_ready:
        try:
            info = await router.healthcheck()
            metrics.set_gauge("nexa_db_primary_up", 1.0 if info.get("ok") else 0.0)
            metrics.set_gauge("nexa_db_pool_size", float(info.get("pool_size") or 0))
            metrics.set_gauge("nexa_db_pool_free", float(info.get("pool_free") or 0))
        except Exception:
            pass
    body = metrics.render_prometheus()
    return Response(content=body, media_type="text/plain; version=0.0.4; charset=utf-8")


@app.post("/merchants/register")
async def register_merchant(
    body: MerchantRegisterRequest,
    request: Request,
    user: VerifiedIdentity = Depends(verify_firebase_user),
    _: None = Depends(verify_app_check_if_required),
) -> dict[str, Any]:
    router = _get_router(request)
    async with router.primary_conn() as conn:
        await enforce_rate_limit(request, conn, "register", user.uid, limit=20, window_sec=60)

    mid = validate_merchant_id(body.merchant_id)
    fernet = load_multi_fernet()
    if fernet is None:
        raise HTTPException(status_code=503, detail="Encryption keys not configured")

    secret_enc = encrypt_secret(body.webhook_secret.strip(), fernet)
    owner_email = sanitize_text(body.owner_email, 254).lower() if body.owner_email else None

    async with router.primary_tx() as conn:
        existing = await conn.fetchrow(
            "SELECT firebase_uid FROM merchants WHERE merchant_id = $1",
            mid,
        )
        if existing and existing["firebase_uid"] != user.uid:
            role = await get_merchant_member_role(conn, mid, user.uid)
            if role != "owner":
                raise HTTPException(status_code=403, detail="Merchant owned by another account")

        await conn.execute(
            """
            INSERT INTO merchants (
                merchant_id, firebase_uid, gateway_type, webhook_secret_enc,
                plan_status, ad_free, owner_email, secret_fail_count, secret_mismatch_alert
            )
            VALUES ($1, $2, $3, $4, 'active', TRUE, $5, 0, FALSE)
            ON CONFLICT (merchant_id) DO UPDATE
            SET gateway_type = EXCLUDED.gateway_type,
                webhook_secret_enc = EXCLUDED.webhook_secret_enc,
                owner_email = COALESCE(EXCLUDED.owner_email, merchants.owner_email),
                secret_fail_count = 0,
                secret_mismatch_alert = FALSE
            """,
            mid,
            user.uid,
            body.gateway_type,
            secret_enc,
            owner_email,
        )
        await conn.execute(
            """
            INSERT INTO merchant_members (merchant_id, firebase_uid, role)
            VALUES ($1, $2, 'owner')
            ON CONFLICT (merchant_id, firebase_uid) DO UPDATE SET role = 'owner'
            """,
            mid,
            user.uid,
        )
        referral_code = await ensure_referral_code(conn, mid)

    return {
        "ok": True,
        "merchant_id": mid,
        "gateway_type": body.gateway_type,
        "referral_code": referral_code,
        "plan": free_plan_status("active"),
    }


@app.post("/merchants/{merchant_id}/devices")
async def register_device(
    merchant_id: str,
    body: DeviceRegisterRequest,
    request: Request,
    user: VerifiedIdentity = Depends(verify_firebase_user),
) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    did = validate_device_id(body.device_id)
    token = body.fcm_token.strip()
    if not FCM_TOKEN_PATTERN.fullmatch(token):
        raise HTTPException(status_code=400, detail="Invalid FCM token format")

    label = sanitize_text(body.device_label, MAX_DEVICE_LABEL_LENGTH) or "SoundBox Device"

    async with router.primary_tx() as conn:
        await enforce_rate_limit(
            request, conn, "device_reg", f"{mid}:{user.uid}", limit=30, window_sec=60
        )
        try:
            await require_merchant_role(conn, mid, user.uid, allowed_roles={"owner", "cashier"})
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

        await conn.execute(
            """
            INSERT INTO device_tokens (
                merchant_id, device_id, device_label, fcm_token, registered_by_uid
            )
            VALUES ($1, $2, $3, $4, $5)
            ON CONFLICT (merchant_id, device_id) DO UPDATE
            SET device_label = EXCLUDED.device_label,
                fcm_token = EXCLUDED.fcm_token,
                registered_by_uid = EXCLUDED.registered_by_uid,
                updated_at = NOW()
            """,
            mid,
            did,
            label,
            token,
            user.uid,
        )

    return {"ok": True, "merchant_id": mid, "device_id": did, "device_label": label}


@app.post("/merchants/{merchant_id}/devices/{device_id}/test-alert")
async def test_alert(
    merchant_id: str,
    device_id: str,
    request: Request,
    user: VerifiedIdentity = Depends(verify_firebase_user),
) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    did = validate_device_id(device_id)

    async with router.primary_tx() as conn:
        await enforce_rate_limit(
            request, conn, "test_alert", f"{mid}:{user.uid}", limit=10, window_sec=60
        )
        try:
            await require_merchant_role(conn, mid, user.uid, allowed_roles={"owner", "cashier"})
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

        merchant = await conn.fetchrow(
            "SELECT plan_status FROM merchants WHERE merchant_id = $1",
            mid,
        )
        if not merchant:
            raise HTTPException(status_code=404, detail="Merchant not found")
        if not free_plan_status(str(merchant["plan_status"]))["alerts_allowed"]:
            raise HTTPException(status_code=403, detail="Merchant suspended")

        exists = await conn.fetchval(
            "SELECT 1 FROM device_tokens WHERE merchant_id = $1 AND device_id = $2",
            mid,
            did,
        )
        if not exists:
            raise HTTPException(status_code=404, detail="Device not registered")

        dedupe_key = f"test_{uuid.uuid4().hex[:16]}"
        job_id = await conn.fetchval(
            """
            INSERT INTO alert_jobs (
                merchant_id, job_type, dedupe_key, payment_id, device_id, amount_override_paise
            )
            VALUES ($1, 'test', $2, NULL, $3, NULL)
            RETURNING job_id
            """,
            mid,
            dedupe_key,
            did,
        )

    return {"ok": True, "job_id": int(job_id), "merchant_id": mid, "device_id": did}


@app.post("/merchants/{merchant_id}/invites")
async def create_invite(
    merchant_id: str,
    body: InviteCreateRequest,
    request: Request,
    user: VerifiedIdentity = Depends(verify_firebase_user),
) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    async with router.primary_tx() as conn:
        await enforce_rate_limit(
            request, conn, "invite_create", f"{mid}:{user.uid}", limit=20, window_sec=60
        )
        try:
            await require_merchant_role(conn, mid, user.uid, allowed_roles={"owner"})
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        data = await create_staff_invite(
            conn,
            merchant_id=mid,
            created_by_uid=user.uid,
            max_uses=body.max_uses,
            ttl_hours=body.ttl_hours,
        )
    return {"ok": True, **data}


@app.post("/invites/redeem")
async def redeem_invite(
    body: InviteRedeemRequest,
    request: Request,
    user: VerifiedIdentity = Depends(verify_firebase_user),
) -> dict[str, Any]:
    router = _get_router(request)
    async with router.primary_conn() as conn:
        await enforce_rate_limit(
            request, conn, "invite_redeem", user.uid, limit=20, window_sec=60
        )
        try:
            result = await redeem_staff_invite(
                conn, invite_code=body.invite_code, firebase_uid=user.uid
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
    return {"ok": True, **result}


@app.put("/merchants/{merchant_id}/reconciliation-config")
async def set_reconciliation_config(
    merchant_id: str,
    body: ReconciliationConfigRequest,
    request: Request,
    user: VerifiedIdentity = Depends(verify_firebase_user),
) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    async with router.primary_tx() as conn:
        await enforce_rate_limit(
            request, conn, "reconcile_cfg", f"{mid}:{user.uid}", limit=15, window_sec=60
        )
        try:
            await require_merchant_role(conn, mid, user.uid, allowed_roles={"owner"})
        except PermissionError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc
        try:
            await save_reconciliation_config(
                conn,
                merchant_id=mid,
                gateway_type=body.gateway_type,
                api_key=body.api_key,
                api_secret=body.api_secret,
            )
        except (ValueError, RuntimeError) as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
    return {"ok": True, "merchant_id": mid, "gateway_type": body.gateway_type}


@app.post("/referrals/attach")
async def attach_referral(
    body: ReferralAttachRequest,
    request: Request,
    merchant_id: str = Query(..., min_length=3, max_length=64),
    user: VerifiedIdentity = Depends(verify_firebase_user),
) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    code = normalize_referral_code(body.referral_code)
    async with router.primary_tx() as conn:
        await require_merchant_role(conn, mid, user.uid, allowed_roles={"owner"})
        referrer_id = await conn.fetchval(
            "SELECT merchant_id FROM referral_codes WHERE code = $1",
            code,
        )
        if not referrer_id:
            raise HTTPException(status_code=404, detail="Referral code not found")
        if referrer_id == mid:
            raise HTTPException(status_code=400, detail="Self-referral not allowed")
        try:
            await conn.execute(
                """
                INSERT INTO referrals (referred_merchant_id, referrer_merchant_id)
                VALUES ($1, $2)
                """,
                mid,
                referrer_id,
            )
        except asyncpg.UniqueViolationError:
            raise HTTPException(status_code=409, detail="Referral already attached")
        except asyncpg.RaiseException as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
    return {"ok": True, "merchant_id": mid, "referrer_merchant_id": referrer_id}


async def _persist_payment_and_enqueue(
    router,
    *,
    merchant_id: str,
    gateway_type: str,
    payment_id: str,
    amount_paise: int,
    method: str,
    sender: str,
    payment_created_at: int,
    is_delayed: bool,
) -> dict[str, Any]:
    if amount_paise <= 0 or amount_paise > MAX_AMOUNT_PAISE:
        raise HTTPException(status_code=400, detail="Invalid payment amount")
    async with router.primary_tx() as conn:
        inserted = await conn.fetchval(
            """
            INSERT INTO payment_events (
                merchant_id, payment_id, gateway_type, amount_paise,
                currency, method, sender, payment_created_at, is_delayed
            )
            VALUES ($1, $2, $3, $4, 'INR', $5, $6, $7, $8)
            ON CONFLICT (merchant_id, payment_id) DO NOTHING
            RETURNING payment_id
            """,
            merchant_id,
            payment_id,
            gateway_type,
            amount_paise,
            method,
            sender,
            payment_created_at,
            is_delayed,
        )
        enqueued = 0
        if inserted is not None:
            enqueued = await _enqueue_merchant_jobs(
                conn,
                merchant_id=merchant_id,
                job_type="payment",
                dedupe_key=payment_id,
                payment_id=payment_id,
            )
        await _log_audit(
            conn,
            merchant_id=merchant_id,
            gateway_type=gateway_type,
            payment_id=payment_id,
            event_type="payment.captured",
            signature_ok=True,
            status="duplicate" if inserted is None else "queued",
            detail=f"jobs={enqueued}",
        )
    metrics.inc_counter("nexa_webhooks_payments_total", 1.0, {"gateway": gateway_type})
    return {"ok": True, "duplicate": inserted is None, "jobs_enqueued": enqueued}


async def _persist_refund_and_enqueue(
    router,
    *,
    merchant_id: str,
    gateway_type: str,
    refund_id: str,
    payment_id: str,
    refund_amount_paise: int,
) -> dict[str, Any]:
    if refund_amount_paise <= 0 or refund_amount_paise > MAX_AMOUNT_PAISE:
        raise HTTPException(status_code=400, detail="Invalid refund amount")

    async with router.primary_tx() as conn:
        payment = await conn.fetchrow(
            """
            SELECT amount_paise, refunded_paise
            FROM payment_events
            WHERE merchant_id = $1 AND payment_id = $2
            FOR UPDATE
            """,
            merchant_id,
            payment_id,
        )
        if not payment:
            await _log_audit(
                conn,
                merchant_id=merchant_id,
                gateway_type=gateway_type,
                payment_id=payment_id,
                event_type="refund.processed",
                signature_ok=True,
                status="ignored_missing_payment",
                detail=f"refund_id={refund_id}",
            )
            return {"ok": True, "ignored": "payment_not_found"}

        existing_refund = await conn.fetchval(
            "SELECT refund_amount_paise FROM refund_events WHERE merchant_id = $1 AND refund_id = $2",
            merchant_id,
            refund_id,
        )
        if existing_refund is not None:
            return {"ok": True, "duplicate": True, "jobs_enqueued": 0}

        new_refunded = int(payment["refunded_paise"]) + refund_amount_paise
        payment_amount = int(payment["amount_paise"])
        if new_refunded > payment_amount:
            raise HTTPException(status_code=409, detail="Refund exceeds original payment amount")

        new_status = "full" if new_refunded == payment_amount else "partial"

        await conn.execute(
            """
            INSERT INTO refund_events (
                merchant_id, refund_id, payment_id, gateway_type, refund_amount_paise
            )
            VALUES ($1, $2, $3, $4, $5)
            """,
            merchant_id,
            refund_id,
            payment_id,
            gateway_type,
            refund_amount_paise,
        )
        await conn.execute(
            """
            UPDATE payment_events
            SET refunded_paise = $3, refund_status = $4
            WHERE merchant_id = $1 AND payment_id = $2
            """,
            merchant_id,
            payment_id,
            new_refunded,
            new_status,
        )
        enqueued = await _enqueue_merchant_jobs(
            conn,
            merchant_id=merchant_id,
            job_type="refund",
            dedupe_key=refund_id,
            payment_id=payment_id,
            amount_override_paise=refund_amount_paise,
        )
        await _log_audit(
            conn,
            merchant_id=merchant_id,
            gateway_type=gateway_type,
            payment_id=payment_id,
            event_type="refund.processed",
            signature_ok=True,
            status="queued",
            detail=f"refund_id={refund_id} jobs={enqueued}",
        )
    return {"ok": True, "duplicate": False, "jobs_enqueued": enqueued}


async def _load_active_merchant_secret(router, merchant_id: str, expected_gateway: str) -> str:
    fernet = load_multi_fernet()
    if fernet is None:
        raise HTTPException(status_code=503, detail="Encryption keys not configured")

    async with router.primary_conn() as conn:
        row = await conn.fetchrow(
            """
            SELECT gateway_type, webhook_secret_enc, plan_status
            FROM merchants
            WHERE merchant_id = $1
            """,
            merchant_id,
        )
    if not row:
        raise HTTPException(status_code=404, detail="Merchant not found")
    if row["gateway_type"] != expected_gateway:
        raise HTTPException(status_code=400, detail="Gateway mismatch for merchant")
    if not free_plan_status(str(row["plan_status"]))["alerts_allowed"]:
        raise HTTPException(status_code=403, detail="Merchant suspended")
    try:
        return decrypt_secret(str(row["webhook_secret_enc"]), fernet)
    except ValueError as exc:
        raise HTTPException(status_code=500, detail="Failed to decrypt webhook secret") from exc


@app.post("/webhook/razorpay/{merchant_id}")
async def webhook_razorpay(
    merchant_id: str,
    request: Request,
    x_razorpay_signature: Optional[str] = Header(default=None, alias="X-Razorpay-Signature"),
) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    raw_body = await request.body()
    if len(raw_body) > MAX_WEBHOOK_BYTES:
        raise HTTPException(status_code=413, detail="Payload too large")

    secret = await _load_active_merchant_secret(router, mid, "razorpay")
    if not x_razorpay_signature or not verify_razorpay_signature(
        raw_body, x_razorpay_signature, secret
    ):
        await _record_secret_failure(router, mid, "razorpay")
        async with router.primary_conn() as conn:
            await _log_audit(
                conn,
                merchant_id=mid,
                gateway_type="razorpay",
                payment_id=None,
                event_type="webhook",
                signature_ok=False,
                status="invalid_signature",
            )
        raise HTTPException(status_code=401, detail="Invalid signature")

    try:
        payload = parse_strict_json(raw_body, reject_duplicates=False)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail="Invalid JSON") from exc

    event_name = str(payload.get("event") or "")
    entity = ((payload.get("payload") or {}).get("payment") or {}).get("entity") or {}
    refund_entity = ((payload.get("payload") or {}).get("refund") or {}).get("entity") or {}

    if event_name == "payment.captured" and entity:
        payment_id = str(entity.get("id") or "").strip()
        amount_paise = int(entity.get("amount") or 0)
        currency = str(entity.get("currency") or "INR").upper()
        if not payment_id or currency != "INR" or amount_paise <= 0:
            raise HTTPException(status_code=400, detail="Invalid payment payload")
        created_at = int(entity.get("created_at") or int(time.time()))
        method = normalize_method(entity.get("method"), has_vpa=bool(entity.get("vpa")))
        sender = sanitize_text(
            entity.get("vpa") or entity.get("email") or entity.get("contact") or "",
            MAX_SENDER_LENGTH,
        )
        is_delayed = (int(time.time()) - created_at) > MAX_WEBHOOK_SKEW_SEC
        return await _persist_payment_and_enqueue(
            router,
            merchant_id=mid,
            gateway_type="razorpay",
            payment_id=payment_id,
            amount_paise=amount_paise,
            method=method,
            sender=sender,
            payment_created_at=created_at,
            is_delayed=is_delayed,
        )

    if event_name.startswith("refund.") and refund_entity:
        refund_id = str(refund_entity.get("id") or "").strip()
        payment_id = str(refund_entity.get("payment_id") or "").strip()
        refund_amount = int(refund_entity.get("amount") or 0)
        if not refund_id or not payment_id or refund_amount <= 0:
            raise HTTPException(status_code=400, detail="Invalid refund payload")
        return await _persist_refund_and_enqueue(
            router,
            merchant_id=mid,
            gateway_type="razorpay",
            refund_id=refund_id,
            payment_id=payment_id,
            refund_amount_paise=refund_amount,
        )

    return {"ok": True, "ignored": event_name or "unhandled"}


@app.post("/webhook/cashfree/{merchant_id}")
async def webhook_cashfree(
    merchant_id: str,
    request: Request,
    x_webhook_timestamp: Optional[str] = Header(default=None, alias="x-webhook-timestamp"),
    x_webhook_signature: Optional[str] = Header(default=None, alias="x-webhook-signature"),
) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    raw_body = await request.body()
    if len(raw_body) > MAX_WEBHOOK_BYTES:
        raise HTTPException(status_code=413, detail="Payload too large")

    secret = await _load_active_merchant_secret(router, mid, "cashfree")
    if not verify_cashfree_signature(
        raw_body, x_webhook_timestamp or "", x_webhook_signature or "", secret
    ):
        await _record_secret_failure(router, mid, "cashfree")
        async with router.primary_conn() as conn:
            await _log_audit(
                conn,
                merchant_id=mid,
                gateway_type="cashfree",
                payment_id=None,
                event_type="webhook",
                signature_ok=False,
                status="invalid_signature",
            )
        raise HTTPException(status_code=401, detail="Invalid signature")

    try:
        payload = parse_strict_json(raw_body, reject_duplicates=False)
    except ValueError as exc:
        raise HTTPException(status_code=400, detail="Invalid JSON") from exc

    event_type = str(payload.get("type") or "")
    data = payload.get("data") or {}
    payment = data.get("payment") or {}
    customer = data.get("customer_details") or {}

    if event_type == "PAYMENT_SUCCESS_WEBHOOK" and payment:
        payment_id = str(
            payment.get("cf_payment_id") or data.get("order", {}).get("order_id") or ""
        ).strip()
        amount_paise = parse_rupees_to_paise(payment.get("payment_amount"))
        currency = str(payment.get("payment_currency") or "INR").upper()
        if not payment_id or currency != "INR" or not amount_paise:
            raise HTTPException(status_code=400, detail="Invalid Cashfree payment payload")
        method = normalize_method(payment.get("payment_group"))
        sender = sanitize_text(
            customer.get("customer_phone") or customer.get("customer_email") or "",
            MAX_SENDER_LENGTH,
        )
        created_at = int(time.time())
        return await _persist_payment_and_enqueue(
            router,
            merchant_id=mid,
            gateway_type="cashfree",
            payment_id=payment_id,
            amount_paise=amount_paise,
            method=method,
            sender=sender,
            payment_created_at=created_at,
            is_delayed=False,
        )

    return {"ok": True, "ignored": event_type or "unhandled"}


@app.post("/webhook/payu/{merchant_id}")
async def webhook_payu(merchant_id: str, request: Request) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    content_len = request.headers.get("content-length")
    if content_len:
        try:
            if int(content_len) > MAX_WEBHOOK_BYTES:
                raise HTTPException(status_code=413, detail="Payload too large")
        except ValueError:
            pass

    form_raw = await request.form()
    form_data = {k: str(v) for k, v in form_raw.items()}
    salt = await _load_active_merchant_secret(router, mid, "payu")

    if not verify_payu_reverse_hash(form_data, salt):
        await _record_secret_failure(router, mid, "payu")
        async with router.primary_conn() as conn:
            await _log_audit(
                conn,
                merchant_id=mid,
                gateway_type="payu",
                payment_id=None,
                event_type="webhook",
                signature_ok=False,
                status="invalid_signature",
            )
        raise HTTPException(status_code=401, detail="Invalid PayU hash")

    status = str(form_data.get("status") or "").lower()
    if status != "success":
        return {"ok": True, "ignored": status or "non_success"}

    payment_id = str(form_data.get("mihpayid") or form_data.get("txnid") or "").strip()
    amount_paise = parse_rupees_to_paise(form_data.get("amount"))
    if not payment_id or not amount_paise:
        raise HTTPException(status_code=400, detail="Invalid PayU payment payload")

    method = normalize_method(form_data.get("mode"))
    sender = sanitize_text(
        form_data.get("phone") or form_data.get("email") or "", MAX_SENDER_LENGTH
    )
    return await _persist_payment_and_enqueue(
        router,
        merchant_id=mid,
        gateway_type="payu",
        payment_id=payment_id,
        amount_paise=amount_paise,
        method=method,
        sender=sender,
        payment_created_at=int(time.time()),
        is_delayed=False,
    )


@app.post("/account-delete-requests")
async def create_delete_request(
    body: AccountDeleteRequestBody, request: Request
) -> dict[str, Any]:
    router = _get_router(request)
    async with router.primary_tx() as conn:
        await enforce_rate_limit(
            request, conn, "del_req", body.phone_or_email.strip().lower(), limit=5, window_sec=3600
        )
        try:
            req_id = await submit_account_delete_request(
                conn,
                phone_or_email=body.phone_or_email,
                merchant_id=body.merchant_id,
                reason=body.reason,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
    return {"ok": True, "request_id": req_id, "status": "pending"}


@app.post("/admin/merchants/{merchant_id}/status")
async def set_merchant_status(
    merchant_id: str,
    body: MerchantStatusBody,
    request: Request,
    _: None = Depends(verify_admin_api_key),
) -> dict[str, Any]:
    router = _get_router(request)
    mid = validate_merchant_id(merchant_id)
    client_ip = _client_ip(request)
    async with router.primary_tx() as conn:
        updated = await conn.fetchval(
            "UPDATE merchants SET plan_status = $2 WHERE merchant_id = $1 RETURNING merchant_id",
            mid,
            body.plan_status,
        )
        if not updated:
            raise HTTPException(status_code=404, detail="Merchant not found")
        await conn.execute(
            """
            INSERT INTO admin_audit_logs (
                admin_username, admin_role, action, target_merchant_id, detail, ip_address
            )
            VALUES ('api_key_admin', 'superadmin', 'set_plan_status', $1, $2, $3)
            """,
            mid,
            f"plan_status={body.plan_status}",
            client_ip,
        )
    return {"ok": True, "merchant_id": mid, "plan_status": body.plan_status}


@app.post("/admin/account-delete-requests/{request_id}/resolve")
async def resolve_delete_request(
    request_id: int,
    body: AccountDeleteResolveBody,
    request: Request,
    _: None = Depends(verify_admin_api_key),
) -> dict[str, Any]:
    router = _get_router(request)
    async with router.primary_tx() as conn:
        try:
            ok = await resolve_account_delete_request(
                conn,
                request_id=request_id,
                status=body.status,
                handled_by=body.handled_by,
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        if not ok:
            raise HTTPException(status_code=404, detail="Pending request not found")
    return {"ok": True, "request_id": request_id, "status": body.status}
