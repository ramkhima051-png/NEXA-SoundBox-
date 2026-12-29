from __future__ import annotations

import asyncio
import json
import logging
import os
import random
import signal
import time
from typing import Any, Optional
import uuid

import asyncpg
import httpx

from common import (
    configure_logging,
    free_plan_status,
    get_bool_env,
    get_int_env,
    load_service_account_dict,
    mask_sensitive_text,
    sanitize_text,
)
from db_router import create_router_from_env
from observability import metrics, send_ops_alert

logger = configure_logging("nexa-worker")

NOTIFY_CHANNEL = "nexa_alert_jobs"
_FCM_SCOPE = "https://www.googleapis.com/auth/firebase.messaging"


class FcmV1Client:
    """Async-safe FCM v1 sender using Google service account JWT."""

    def __init__(self) -> None:
        self._lock = asyncio.Lock()
        self._access_token: Optional[str] = None
        self._token_expires_at: float = 0.0
        self._project_id: Optional[str] = None
        self._sa_dict: Optional[dict[str, Any]] = None

    def _load_credentials(self) -> dict[str, Any]:
        if self._sa_dict is not None:
            return self._sa_dict
        sa = load_service_account_dict()
        if not sa:
            raise RuntimeError("Firebase service account credentials are not configured")
        project_id = str(sa.get("project_id") or "").strip()
        if not project_id:
            raise RuntimeError("Firebase service account missing project_id")
        self._sa_dict = sa
        self._project_id = project_id
        return sa

    def _mint_access_token_sync(self) -> tuple[str, float]:
        from google.auth.transport.requests import Request as GoogleAuthRequest  # type: ignore[import-not-found]
        from google.oauth2 import service_account as ga_service_account  # type: ignore[import-not-found]

        sa = self._load_credentials()
        creds = ga_service_account.Credentials.from_service_account_info(sa, scopes=[_FCM_SCOPE])
        creds.refresh(GoogleAuthRequest())
        token = creds.token
        if not token:
            raise RuntimeError("Failed to mint FCM OAuth2 access token")
        expiry = creds.expiry.timestamp() if creds.expiry else (time.time() + 3300.0)
        return str(token), float(expiry)

    async def get_access_token(self) -> tuple[str, str]:
        now = time.time()
        if self._access_token and self._project_id and now < (self._token_expires_at - 120.0):
            return self._project_id, self._access_token
        async with self._lock:
            now = time.time()
            if self._access_token and self._project_id and now < (self._token_expires_at - 120.0):
                return self._project_id, self._access_token
            token, expiry = await asyncio.to_thread(self._mint_access_token_sync)
            assert self._project_id is not None
            self._access_token = token
            self._token_expires_at = expiry
            return self._project_id, token

    async def send_alert(
        self,
        http_client: httpx.AsyncClient,
        *,
        fcm_token: str,
        data_payload: dict[str, str],
    ) -> tuple[bool, bool, str]:
        """Returns (ok, permanent_invalid_token, error_message)."""
        if get_bool_env("DRY_RUN_FCM", False):
            return True, False, ""

        try:
            project_id, access_token = await self.get_access_token()
        except Exception as exc:
            return False, False, f"auth_error:{mask_sensitive_text(str(exc))[:180]}"

        url = f"https://fcm.googleapis.com/v1/projects/{project_id}/messages:send"
        body = {
            "message": {
                "token": fcm_token,
                "data": data_payload,
                "android": {
                    "priority": "high",
                    "ttl": "120s",
                },
            }
        }
        headers = {
            "Authorization": f"Bearer {access_token}",
            "Content-Type": "application/json; charset=utf-8",
        }

        try:
            resp = await http_client.post(url, headers=headers, json=body)
        except Exception as exc:
            return False, False, f"http_error:{mask_sensitive_text(str(exc))[:180]}"

        if 200 <= resp.status_code < 300:
            return True, False, ""

        detail = ""
        error_code = ""
        try:
            parsed = resp.json()
            err = parsed.get("error") or {}
            error_code = str(err.get("status") or "")
            for d in err.get("details") or []:
                if isinstance(d, dict) and d.get("errorCode"):
                    error_code = str(d["errorCode"])
            detail = str(err.get("message") or "")[:160]
        except Exception:
            detail = resp.text[:160]

        permanent = resp.status_code == 404 or error_code in {
            "UNREGISTERED",
            "INVALID_ARGUMENT",
        }
        err_msg = f"fcm_{resp.status_code}_{error_code or 'err'}:{sanitize_text(detail, 140)}"
        return False, permanent, err_msg


def _format_rupees_from_paise(paise: int) -> str:
    safe_paise = max(0, int(paise))
    rupees = safe_paise / 100.0
    if abs(rupees - round(rupees)) < 1e-9:
        return str(int(round(rupees)))
    return f"{rupees:.2f}".rstrip("0").rstrip(".")


def _build_fcm_data(job: dict[str, Any]) -> dict[str, str]:
    job_type = str(job["job_type"])
    merchant_id = str(job["merchant_id"])
    device_id = str(job["device_id"])
    payment_id = str(job["payment_id"] or "")
    raw_amount = (
        job["amount_override_paise"]
        if job["amount_override_paise"] is not None
        else (job["amount_paise"] or 0)
    )
    amount_paise = max(0, int(raw_amount))
    sender = sanitize_text(job["sender"] or "", 120)
    method = sanitize_text(job["method"] or "upi", 32)
    created_at = int(job["payment_created_at"] or int(time.time()))

    return {
        "type": job_type,
        "job_id": str(job["job_id"]),
        "merchant_id": merchant_id,
        "device_id": device_id,
        "payment_id": payment_id,
        "amount_paise": str(amount_paise),
        "amount_rupees": _format_rupees_from_paise(amount_paise),
        "currency": "INR",
        "method": method,
        "sender": sender,
        "payment_created_at": str(created_at),
        "ad_free": "true",
    }


def _touch_heartbeat(path: Optional[str]) -> None:
    if not path:
        return
    try:
        tmp = f"{path}.tmp.{os.getpid()}"
        with open(tmp, "w", encoding="utf-8") as f:
            f.write(json.dumps({"ts": int(time.time())}))
        os.replace(tmp, path)
    except Exception:
        pass


async def claim_jobs(
    conn: asyncpg.Connection, claim_id: str, batch_size: int, lease_sec: int
) -> list[asyncpg.Record]:
    return await conn.fetch(
        """
        WITH candidate AS (
            SELECT job_id
            FROM alert_jobs
            WHERE status IN ('pending', 'failed')
              AND next_retry_at <= NOW()
              AND (locked_until IS NULL OR locked_until <= NOW())
            ORDER BY next_retry_at ASC, job_id ASC
            FOR UPDATE SKIP LOCKED
            LIMIT $2
        )
        UPDATE alert_jobs j
        SET status = 'processing',
            claim_id = $1,
            locked_until = NOW() + make_interval(secs => $3),
            attempts = j.attempts + 1
        FROM candidate c
        WHERE j.job_id = c.job_id
        RETURNING j.job_id, j.merchant_id, j.job_type, j.payment_id, j.device_id,
                  j.amount_override_paise, j.attempts, j.max_attempts
        """,
        claim_id,
        batch_size,
        lease_sec,
    )


async def recover_expired_leases(conn: asyncpg.Connection) -> int:
    rows = await conn.fetch(
        """
        UPDATE alert_jobs
        SET status = CASE WHEN attempts >= max_attempts THEN 'dead' ELSE 'failed' END,
            last_error = 'lease_expired',
            claim_id = NULL,
            locked_until = NULL
        WHERE status = 'processing'
          AND locked_until IS NOT NULL
          AND locked_until <= NOW()
        RETURNING status
        """
    )
    dead_count = sum(1 for r in rows if r["status"] == "dead")
    if dead_count:
        metrics.inc_counter(
            "nexa_worker_jobs_dead_total", float(dead_count), {"reason": "lease_expired"}
        )
    return len(rows)


async def process_job(
    router,
    fcm_client: FcmV1Client,
    http_client: httpx.AsyncClient,
    claim_id: str,
    job: asyncpg.Record,
) -> None:
    job_id = int(job["job_id"])
    merchant_id = str(job["merchant_id"])
    device_id = str(job["device_id"])
    attempts = int(job["attempts"])
    max_attempts = int(job["max_attempts"])
    start = time.monotonic()

    async with router.primary_conn() as conn:
        ctx = await conn.fetchrow(
            """
            SELECT m.plan_status, m.ad_free,
                   d.fcm_token,
                   p.amount_paise, p.method, p.sender, p.payment_created_at
            FROM merchants m
            LEFT JOIN device_tokens d
              ON d.merchant_id = m.merchant_id AND d.device_id = $2
            LEFT JOIN payment_events p
              ON p.merchant_id = m.merchant_id AND p.payment_id = $3
            WHERE m.merchant_id = $1
            """,
            merchant_id,
            device_id,
            job["payment_id"],
        )

    if not ctx:
        async with router.primary_conn() as conn:
            await conn.execute(
                """
                UPDATE alert_jobs
                SET status = 'dead', last_error = 'merchant_missing', claim_id = NULL, locked_until = NULL
                WHERE job_id = $1 AND claim_id = $2
                """,
                job_id,
                claim_id,
            )
        return

    plan_info = free_plan_status(str(ctx["plan_status"]))
    if not plan_info["alerts_allowed"]:
        async with router.primary_conn() as conn:
            await conn.execute(
                """
                UPDATE alert_jobs
                SET status = 'dead', last_error = 'merchant_suspended', claim_id = NULL, locked_until = NULL
                WHERE job_id = $1 AND claim_id = $2
                """,
                job_id,
                claim_id,
            )
        return

    fcm_token = ctx["fcm_token"]
    if not fcm_token:
        async with router.primary_conn() as conn:
            await conn.execute(
                """
                UPDATE alert_jobs
                SET status = 'dead', last_error = 'device_token_missing', claim_id = NULL, locked_until = NULL
                WHERE job_id = $1 AND claim_id = $2
                """,
                job_id,
                claim_id,
            )
        return

    merged = {
        "job_id": job_id,
        "merchant_id": merchant_id,
        "job_type": job["job_type"],
        "payment_id": job["payment_id"],
        "device_id": device_id,
        "amount_override_paise": job["amount_override_paise"],
        "amount_paise": ctx["amount_paise"],
        "method": ctx["method"],
        "sender": ctx["sender"],
        "payment_created_at": ctx["payment_created_at"],
    }
    payload = _build_fcm_data(merged)

    ok, permanent_invalid, err_msg = await fcm_client.send_alert(
        http_client,
        fcm_token=str(fcm_token),
        data_payload=payload,
    )
    elapsed = time.monotonic() - start
    metrics.observe_histogram(
        "nexa_worker_send_seconds", elapsed, {"job_type": str(job["job_type"])}
    )

    if ok:
        async with router.primary_conn() as conn:
            await conn.execute(
                """
                UPDATE alert_jobs
                SET status = 'sent', last_error = NULL, claim_id = NULL, locked_until = NULL
                WHERE job_id = $1 AND claim_id = $2
                """,
                job_id,
                claim_id,
            )
        metrics.inc_counter(
            "nexa_worker_jobs_sent_total", 1.0, {"job_type": str(job["job_type"])}
        )
        return

    if permanent_invalid:
        async with router.primary_conn() as conn:
            async with conn.transaction():
                await conn.execute(
                    "DELETE FROM device_tokens WHERE merchant_id = $1 AND device_id = $2",
                    merchant_id,
                    device_id,
                )
                await conn.execute(
                    """
                    UPDATE alert_jobs
                    SET status = 'dead', last_error = $3, claim_id = NULL, locked_until = NULL
                    WHERE job_id = $1 AND claim_id = $2
                    """,
                    job_id,
                    claim_id,
                    err_msg[:240],
                )
        metrics.inc_counter(
            "nexa_worker_jobs_dead_total", 1.0, {"reason": "invalid_fcm_token"}
        )
        return

    is_dead = attempts >= max_attempts
    base_backoff = min(300, 2 ** min(attempts, 8))
    jitter = random.uniform(0.0, min(5.0, base_backoff * 0.25))
    backoff_sec = base_backoff + jitter
    next_status = "dead" if is_dead else "failed"
    async with router.primary_conn() as conn:
        await conn.execute(
            """
            UPDATE alert_jobs
            SET status = $3,
                last_error = $4,
                next_retry_at = NOW() + make_interval(secs => $5),
                claim_id = NULL,
                locked_until = NULL
            WHERE job_id = $1 AND claim_id = $2
            """,
            job_id,
            claim_id,
            next_status,
            err_msg[:240],
            backoff_sec,
        )
    if is_dead:
        metrics.inc_counter(
            "nexa_worker_jobs_dead_total", 1.0, {"reason": "max_attempts"}
        )
        await send_ops_alert(
            "NEXA alert job dead-lettered",
            f"merchant={merchant_id} device={device_id} job_id={job_id} err={err_msg[:160]}",
            severity="warning",
            meta={"merchant_id": merchant_id, "job_id": job_id},
        )
    else:
        metrics.inc_counter(
            "nexa_worker_jobs_retry_total", 1.0, {"job_type": str(job["job_type"])}
        )


async def listen_loop(router, wake_event: asyncio.Event, stop_event: asyncio.Event) -> None:
    backoff = 1.0
    while not stop_event.is_set():
        conn: Optional[asyncpg.Connection] = None

        def _on_notify(_conn, _pid, _channel, _payload) -> None:
            wake_event.set()

        try:
            conn = await router.connect_direct()
            await conn.add_listener(NOTIFY_CHANNEL, _on_notify)
            backoff = 1.0
            logger.info("LISTEN active on channel %s", NOTIFY_CHANNEL)

            while not stop_event.is_set():
                try:
                    await asyncio.wait_for(stop_event.wait(), timeout=30.0)
                except asyncio.TimeoutError:
                    await conn.fetchval("SELECT 1")
        except asyncio.CancelledError:
            break
        except Exception as exc:
            if stop_event.is_set():
                break
            logger.warning("LISTEN connection dropped (retrying in %.1fs): %s", backoff, exc)
            await asyncio.sleep(backoff)
            backoff = min(30.0, backoff * 2.0)
        finally:
            if conn is not None:
                try:
                    await conn.remove_listener(NOTIFY_CHANNEL, _on_notify)
                except Exception:
                    pass
                try:
                    await asyncio.wait_for(conn.close(), timeout=3.0)
                except Exception:
                    pass


async def maintenance_loop(router, stop_event: asyncio.Event) -> None:
    interval_sec = get_int_env("WORKER_MAINTENANCE_INTERVAL_SEC", 900, min_val=60, max_val=86400)
    while not stop_event.is_set():
        try:
            await asyncio.wait_for(stop_event.wait(), timeout=float(interval_sec))
            break
        except asyncio.TimeoutError:
            pass

        try:
            async with router.primary_conn() as conn:
                verified = await conn.fetchval("SELECT nexa_verify_pending_referrals(1000)")
                cleanup_rows = await conn.fetch(
                    "SELECT table_name, affected_rows FROM nexa_cleanup_old_data()"
                )
                dead_cnt = await conn.fetchval(
                    "SELECT COUNT(*) FROM alert_jobs WHERE status = 'dead'"
                )
                pending_cnt = await conn.fetchval(
                    "SELECT COUNT(*) FROM alert_jobs WHERE status IN ('pending', 'failed')"
                )
            metrics.set_gauge("nexa_alert_jobs_dead", float(dead_cnt or 0))
            metrics.set_gauge("nexa_alert_jobs_backlog", float(pending_cnt or 0))
            summary = {r["table_name"]: r["affected_rows"] for r in cleanup_rows}
            logger.info(
                "Maintenance complete: referrals_verified=%s cleanup=%s", verified, summary
            )
        except Exception as exc:
            logger.warning("Maintenance cycle failed: %s", exc)


async def run_worker() -> None:
    router = create_router_from_env(require_direct=True)
    await router.startup()

    stop_event = asyncio.Event()
    wake_event = asyncio.Event()
    loop = asyncio.get_running_loop()

    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop_event.set)
        except NotImplementedError:
            pass

    batch_size = get_int_env("WORKER_BATCH_SIZE", 25, min_val=1, max_val=200)
    concurrency = get_int_env("WORKER_CONCURRENCY", 8, min_val=1, max_val=64)
    lease_sec = get_int_env("WORKER_LEASE_SEC", 90, min_val=15, max_val=600)
    poll_sec = get_int_env("WORKER_POLL_INTERVAL_SEC", 5, min_val=1, max_val=60)
    heartbeat_path = os.getenv("WORKER_HEARTBEAT_FILE", "").strip() or None
    worker_id = f"worker-{os.getpid()}-{uuid.uuid4().hex[:8]}"

    fcm_client = FcmV1Client()
    semaphore = asyncio.Semaphore(concurrency)
    listener_task = asyncio.create_task(listen_loop(router, wake_event, stop_event))
    maint_task = asyncio.create_task(maintenance_loop(router, stop_event))
    last_recovery = 0.0

    logger.info(
        "NEXA worker started id=%s concurrency=%d batch=%d",
        worker_id,
        concurrency,
        batch_size,
    )

    async with httpx.AsyncClient(timeout=httpx.Timeout(10.0, connect=4.0)) as http_client:
        try:
            while not stop_event.is_set():
                _touch_heartbeat(heartbeat_path)
                now = time.monotonic()
                if now - last_recovery >= 30.0:
                    last_recovery = now
                    try:
                        async with router.primary_conn() as conn:
                            recovered = await recover_expired_leases(conn)
                            if recovered:
                                logger.warning("Recovered %d expired job leases", recovered)
                    except Exception as exc:
                        logger.warning("Lease recovery failed: %s", exc)

                claim_id = f"{worker_id}:{uuid.uuid4().hex[:8]}"
                try:
                    async with router.primary_tx() as conn:
                        jobs = await claim_jobs(
                            conn, claim_id, batch_size=batch_size, lease_sec=lease_sec
                        )
                except Exception as exc:
                    logger.error("Failed to claim alert jobs: %s", exc)
                    await asyncio.sleep(poll_sec)
                    continue

                if not jobs:
                    wake_event.clear()
                    try:
                        await asyncio.wait_for(wake_event.wait(), timeout=float(poll_sec))
                    except asyncio.TimeoutError:
                        pass
                    continue

                async def _guarded(job_row: asyncpg.Record) -> None:
                    async with semaphore:
                        await process_job(router, fcm_client, http_client, claim_id, job_row)

                await asyncio.gather(*(_guarded(j) for j in jobs), return_exceptions=True)
        finally:
            stop_event.set()
            wake_event.set()
            for task in (listener_task, maint_task):
                task.cancel()
            await asyncio.gather(listener_task, maint_task, return_exceptions=True)
            await router.shutdown()
            logger.info("NEXA worker stopped cleanly id=%s", worker_id)


def main() -> None:
    try:
        asyncio.run(run_worker())
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
