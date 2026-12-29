from __future__ import annotations

import asyncio
from dataclasses import dataclass
import hashlib
import ipaddress
import time
from typing import Optional

from fastapi import Header, HTTPException, Request

from common import (
    CONTROL_CHARS_PATTERN,
    configure_logging,
    constant_time_equals,
    get_bool_env,
    get_env,
    get_int_env,
    init_firebase,
)

logger = configure_logging("nexa-security-v2")

_REDIS_IMPORT_ERROR_LOGGED = False


@dataclass
class VerifiedIdentity:
    uid: str
    phone_number: Optional[str] = None
    auth_mode: str = "firebase"


def _parse_ip(raw: str) -> Optional[str]:
    candidate = raw.strip().strip('"')
    if not candidate:
        return None
    if candidate.startswith("[") and "]" in candidate:
        candidate = candidate[1 : candidate.index("]")]
    try:
        return str(ipaddress.ip_address(candidate))
    except ValueError:
        return None


def _client_ip(request: Request) -> str:
    remote_raw = request.client.host if request.client and request.client.host else ""
    remote = _parse_ip(remote_raw) or "unknown"
    if not get_bool_env("TRUST_PROXY_HEADERS", False):
        return remote

    hops = get_int_env("TRUSTED_PROXY_HOPS", 1, min_val=1, max_val=5)
    xff = request.headers.get("x-forwarded-for", "")
    if xff:
        parts = [p.strip() for p in xff.split(",") if p.strip()]
        if parts:
            idx = max(0, len(parts) - hops)
            parsed = _parse_ip(parts[idx])
            if parsed:
                return parsed

    xri = _parse_ip(request.headers.get("x-real-ip", ""))
    if xri:
        return xri
    return remote


class RateLimiter:
    """
    Distributed rate limiter using Redis when REDIS_URL is configured,
    with safe PostgreSQL fallback so single-instance/failover stays protected.
    """

    def __init__(self) -> None:
        self._redis_url = get_env("REDIS_URL")
        self._redis = None
        self._redis_lock = asyncio.Lock()
        self._redis_disabled_until = 0.0

    async def _close_client_locked(self) -> None:
        client, self._redis = self._redis, None
        if client is not None:
            try:
                aclose = getattr(client, "aclose", None)
                if callable(aclose):
                    await aclose()
                else:
                    await client.close()
            except Exception:
                pass

    async def _get_redis(self):
        global _REDIS_IMPORT_ERROR_LOGGED
        if not self._redis_url:
            return None
        if time.monotonic() < self._redis_disabled_until:
            return None
        if self._redis is not None:
            return self._redis

        async with self._redis_lock:
            if time.monotonic() < self._redis_disabled_until:
                return None
            if self._redis is not None:
                return self._redis

            try:
                import redis.asyncio as redis_async  # type: ignore[import-not-found]
            except ImportError:
                if not _REDIS_IMPORT_ERROR_LOGGED:
                    logger.warning("redis package not installed; using PostgreSQL rate limiter")
                    _REDIS_IMPORT_ERROR_LOGGED = True
                self._redis_disabled_until = time.monotonic() + 300.0
                return None

            client = None
            try:
                client = redis_async.from_url(
                    self._redis_url,
                    encoding="utf-8",
                    decode_responses=True,
                    socket_timeout=1.5,
                    socket_connect_timeout=1.5,
                )
                await asyncio.wait_for(client.ping(), timeout=1.5)
                self._redis = client
                return self._redis
            except Exception as exc:
                if client is not None:
                    try:
                        aclose = getattr(client, "aclose", None)
                        if callable(aclose):
                            await aclose()
                        else:
                            await client.close()
                    except Exception:
                        pass
                logger.warning("Redis unavailable for rate limiting; fallback to PG: %s", exc)
                self._redis_disabled_until = time.monotonic() + 15.0
                return None

    async def allow(self, pool, bucket: str, limit: int, window_sec: int) -> bool:
        if limit <= 0 or window_sec <= 0:
            return False
        key_hash = hashlib.sha256(bucket.encode("utf-8")).hexdigest()[:32]
        now = int(time.time())
        window_start = now - (now % window_sec)

        redis_client = await self._get_redis()
        if redis_client is not None:
            r_key = f"nexa:rl:{key_hash}:{window_sec}:{window_start}"
            try:
                count = await asyncio.wait_for(redis_client.incr(r_key), timeout=1.0)
                if count == 1:
                    await asyncio.wait_for(redis_client.expire(r_key, window_sec + 5), timeout=1.0)
                return int(count) <= limit
            except Exception as exc:
                logger.warning("Redis rate-limit incr failed; closing & fallback to PG: %s", exc)
                async with self._redis_lock:
                    await self._close_client_locked()
                    self._redis_disabled_until = time.monotonic() + 5.0

        if pool is None:
            return False
        try:
            async with pool.acquire() as conn:
                count = await conn.fetchval(
                    """
                    INSERT INTO rate_limits (bucket_key, window_start_ts, request_count)
                    VALUES ($1, $2, 1)
                    ON CONFLICT (bucket_key) DO UPDATE
                    SET window_start_ts = CASE
                            WHEN rate_limits.window_start_ts < EXCLUDED.window_start_ts
                            THEN EXCLUDED.window_start_ts
                            ELSE rate_limits.window_start_ts
                        END,
                        request_count = CASE
                            WHEN rate_limits.window_start_ts < EXCLUDED.window_start_ts
                            THEN 1
                            ELSE rate_limits.request_count + 1
                        END
                    RETURNING request_count
                    """,
                    f"{key_hash}:{window_sec}",
                    window_start,
                )
                return int(count or 0) <= limit
        except Exception as exc:
            logger.error("PostgreSQL rate-limit check failed: %s", exc)
            return False

    async def close(self) -> None:
        async with self._redis_lock:
            await self._close_client_locked()


rate_limiter = RateLimiter()


async def enforce_rate_limit(
    request: Request,
    pool,
    scope: str,
    identifier: str,
    limit: int,
    window_sec: int = 60,
) -> None:
    ip = _client_ip(request)
    bucket = f"{scope}:{ip}:{identifier}"
    allowed = await rate_limiter.allow(pool, bucket, limit=limit, window_sec=window_sec)
    if not allowed:
        raise HTTPException(status_code=429, detail="Too many requests")


async def verify_app_check_if_required(
    x_firebase_appcheck: Optional[str] = Header(default=None, alias="X-Firebase-AppCheck"),
) -> None:
    if not get_bool_env("REQUIRE_APP_CHECK", False):
        return
    if not x_firebase_appcheck or not x_firebase_appcheck.strip():
        raise HTTPException(status_code=401, detail="Missing Firebase App Check token")

    if not init_firebase(logger):
        raise HTTPException(status_code=503, detail="App Check verifier unavailable")

    try:
        from firebase_admin import app_check  # type: ignore[import-not-found]
    except ImportError as exc:
        raise HTTPException(status_code=503, detail="App Check SDK unavailable") from exc

    token = x_firebase_appcheck.strip()
    try:
        await asyncio.to_thread(app_check.verify_token, token)
    except Exception as exc:
        logger.warning("App Check verification failed: %s", exc)
        raise HTTPException(status_code=401, detail="Invalid Firebase App Check token")


async def verify_firebase_user(
    authorization: Optional[str] = Header(default=None, alias="Authorization"),
    x_dev_uid: Optional[str] = Header(default=None, alias="X-Dev-Uid"),
) -> VerifiedIdentity:
    allow_dev_auth = get_bool_env("ALLOW_DEV_AUTH", False)
    env_name = (get_env("ENV", "production") or "production").lower()

    if authorization and authorization.startswith("Bearer "):
        token = authorization[7:].strip()
        if not token:
            raise HTTPException(status_code=401, detail="Empty Bearer token")

        if not init_firebase(logger):
            raise HTTPException(status_code=503, detail="Auth verifier unavailable")

        try:
            from firebase_admin import auth as fb_auth  # type: ignore[import-not-found]
        except ImportError as exc:
            raise HTTPException(status_code=503, detail="Auth SDK unavailable") from exc

        try:
            decoded = await asyncio.to_thread(
                fb_auth.verify_id_token, token, check_revoked=True
            )
        except Exception as exc:
            logger.warning("Firebase ID token verification failed: %s", exc)
            raise HTTPException(status_code=401, detail="Invalid or expired Firebase ID token")

        uid = str(decoded.get("uid") or "").strip()
        if not uid or CONTROL_CHARS_PATTERN.search(uid):
            raise HTTPException(status_code=401, detail="Token missing valid uid")
        phone = decoded.get("phone_number")
        return VerifiedIdentity(
            uid=uid,
            phone_number=str(phone) if phone else None,
            auth_mode="firebase",
        )

    if allow_dev_auth and env_name in ("dev", "development", "local", "test"):
        dev_uid = (x_dev_uid or "").strip()
        if dev_uid and len(dev_uid) <= 128 and not CONTROL_CHARS_PATTERN.search(dev_uid):
            return VerifiedIdentity(uid=dev_uid, auth_mode="dev")

    raise HTTPException(status_code=401, detail="Missing or invalid Authorization Bearer token")


def verify_admin_api_key(
    x_admin_key: Optional[str] = Header(default=None, alias="X-Admin-Key"),
) -> None:
    expected = get_env("ADMIN_API_KEY")
    if not expected:
        raise HTTPException(status_code=503, detail="Admin API key not configured")
    if not x_admin_key or not constant_time_equals(x_admin_key.strip(), expected):
        raise HTTPException(status_code=401, detail="Unauthorized admin access")


def verify_metrics_api_key(
    x_metrics_key: Optional[str] = Header(default=None, alias="X-Metrics-Key"),
    x_admin_key: Optional[str] = Header(default=None, alias="X-Admin-Key"),
) -> None:
    expected_metrics = get_env("METRICS_API_KEY")
    expected_admin = get_env("ADMIN_API_KEY")
    provided = (x_metrics_key or x_admin_key or "").strip()

    if expected_metrics and constant_time_equals(provided, expected_metrics):
        return
    if expected_admin and constant_time_equals(provided, expected_admin):
        return
    if not expected_metrics and not expected_admin:
        if get_int_env("ALLOW_OPEN_METRICS", 0, min_val=0, max_val=1) == 1:
            logger.warning("ALLOW_OPEN_METRICS=1 enabled; /metrics is unauthenticated")
            return
        raise HTTPException(status_code=503, detail="Metrics key not configured")
    raise HTTPException(status_code=401, detail="Unauthorized metrics access")
