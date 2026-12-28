from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
from dataclasses import dataclass
import logging
import re
import ssl
import time
from typing import AsyncIterator, Optional
from urllib.parse import parse_qsl, quote, urlencode, urlsplit, urlunsplit

import asyncpg

from common import configure_logging, get_bool_env, get_env, get_int_env

logger = configure_logging("nexa-db-router")

_SCHEME_RE = re.compile(r"^(postgres(?:ql)?)((\+asyncpg|\+psycopg2)://)", re.IGNORECASE)
_ALLOWED_SSLMODES = {"disable", "allow", "prefer", "require", "verify-ca", "verify-full"}


def normalize_asyncpg_dsn(raw_dsn: str) -> str:
    """Convert SQLAlchemy/psycopg/postgres URLs into an asyncpg-compatible DSN."""
    if not isinstance(raw_dsn, str) or not raw_dsn.strip():
        raise ValueError("Database DSN must be a non-empty string")
    dsn = _SCHEME_RE.sub(r"postgresql://", raw_dsn.strip(), count=1)
    parts = urlsplit(dsn)
    if not parts.query:
        return dsn
    filtered_q = [
        (k, v)
        for k, v in parse_qsl(parts.query, keep_blank_values=True)
        if k.lower() not in {"sslmode", "channel_binding"}
    ]
    new_query = urlencode(filtered_q)
    return urlunsplit((parts.scheme, parts.netloc, parts.path, new_query, parts.fragment))


def redact_dsn(raw_dsn: Optional[str]) -> str:
    if not raw_dsn:
        return "<unset>"
    try:
        parts = urlsplit(normalize_asyncpg_dsn(raw_dsn))
        if not parts.hostname:
            return "<invalid-dsn>"
        user = quote(parts.username or "", safe="")
        host = parts.hostname
        port = f":{parts.port}" if parts.port else ""
        auth = f"{user}:***@" if user else ""
        return urlunsplit(("postgresql", f"{auth}{host}{port}", parts.path, "", ""))
    except Exception:
        return "<redacted-dsn>"


def _resolve_ssl_mode() -> Optional[str]:
    explicit = (get_env("DB_SSLMODE") or "").strip().lower()
    if explicit:
        if explicit not in _ALLOWED_SSLMODES:
            logger.warning("Invalid DB_SSLMODE=%r; ignoring", explicit)
            return None
        return explicit
    if get_bool_env("DB_REQUIRE_SSL", False):
        return "verify-full"
    return None


def _build_ssl_arg(sslmode: Optional[str]) -> Optional[ssl.SSLContext]:
    if not sslmode or sslmode in {"disable", "allow", "prefer"}:
        return None
    ca_file = get_env("DB_SSL_CA_FILE")
    if sslmode == "require":
        # Explicit opt-in only via DB_SSLMODE=require; default is verify-full
        ctx = ssl.create_default_context(cafile=ca_file)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        return ctx
    if sslmode == "verify-ca":
        ctx = ssl.create_default_context(cafile=ca_file)
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_REQUIRED
        return ctx
    return ssl.create_default_context(cafile=ca_file)


def _pool_is_open(pool: Optional[asyncpg.Pool]) -> bool:
    if pool is None:
        return False
    is_closing = getattr(pool, "_closing", None)
    if isinstance(is_closing, bool):
        return not is_closing
    closed = getattr(pool, "_closed", None)
    if isinstance(closed, bool):
        return not closed
    return True


@dataclass(frozen=True)
class PoolConfig:
    primary_dsn: str
    replica_dsn: Optional[str]
    direct_dsn: Optional[str]
    min_size: int
    max_size: int
    command_timeout_sec: float
    statement_cache_size: int
    max_inactive_connection_lifetime_sec: float
    connect_timeout_sec: float
    sslmode: Optional[str]


def load_pool_config(*, require_direct: bool = False) -> PoolConfig:
    primary = get_env("DATABASE_URL")
    if not primary:
        raise RuntimeError("DATABASE_URL is required")
    primary_dsn = normalize_asyncpg_dsn(primary)

    replica_raw = get_env("READ_REPLICA_DATABASE_URL") or get_env("DATABASE_READ_URL")
    replica_dsn = normalize_asyncpg_dsn(replica_raw) if replica_raw else None

    direct_raw = get_env("DIRECT_DATABASE_URL")
    if require_direct and not direct_raw:
        logger.warning("DIRECT_DATABASE_URL unset; falling back to DATABASE_URL for worker/listener")
    direct_dsn = normalize_asyncpg_dsn(direct_raw) if direct_raw else primary_dsn

    min_size = get_int_env("DB_POOL_MIN", 2, min_val=1, max_val=100)
    max_size = get_int_env("DB_POOL_MAX", 20, min_val=min_size, max_val=500)
    stmt_cache = get_int_env("DB_STATEMENT_CACHE_SIZE", 0, min_val=0, max_val=2048)

    cmd_timeout = float(get_int_env("DB_COMMAND_TIMEOUT_SEC", 15, min_val=1, max_val=300))
    idle_lifetime = float(get_int_env("DB_IDLE_LIFETIME_SEC", 300, min_val=30, max_val=3600))
    connect_timeout = float(get_int_env("DB_CONNECT_TIMEOUT_SEC", 10, min_val=2, max_val=60))

    sslmode = _resolve_ssl_mode()
    if sslmode == "require":
        logger.warning("DB_SSLMODE=require disables certificate verification; prefer verify-full")

    return PoolConfig(
        primary_dsn=primary_dsn,
        replica_dsn=replica_dsn,
        direct_dsn=direct_dsn,
        min_size=min_size,
        max_size=max_size,
        command_timeout_sec=cmd_timeout,
        statement_cache_size=stmt_cache,
        max_inactive_connection_lifetime_sec=idle_lifetime,
        connect_timeout_sec=connect_timeout,
        sslmode=sslmode,
    )


class DatabaseRouter:
    """
    Routes writes/critical reads to primary pool (PgBouncer transaction-safe),
    optional reads to replica pool, and LISTEN/NOTIFY to a dedicated direct connection.
    """

    def __init__(self, config: PoolConfig) -> None:
        self.config = config
        self._primary: Optional[asyncpg.Pool] = None
        self._replica: Optional[asyncpg.Pool] = None
        self._lock = asyncio.Lock()
        self._started_at: Optional[float] = None
        self._replica_failures = 0
        self._replica_disabled_until = 0.0

    @property
    def is_ready(self) -> bool:
        return _pool_is_open(self._primary)

    @property
    def has_replica(self) -> bool:
        return _pool_is_open(self._replica)

    async def _init_conn(self, conn: asyncpg.Connection) -> None:
        timeout_ms = int(self.config.command_timeout_sec * 1000)
        await conn.execute(f"SET statement_timeout = {timeout_ms}")
        await conn.execute("SET lock_timeout = 5000")

    async def _create_pool(self, dsn: str, *, min_size: int, max_size: int) -> asyncpg.Pool:
        ssl_arg = _build_ssl_arg(self.config.sslmode)
        kwargs = {
            "dsn": dsn,
            "min_size": min_size,
            "max_size": max_size,
            "command_timeout": self.config.command_timeout_sec,
            "statement_cache_size": self.config.statement_cache_size,
            "max_inactive_connection_lifetime": self.config.max_inactive_connection_lifetime_sec,
            "timeout": self.config.connect_timeout_sec,
            "init": self._init_conn,
        }
        if ssl_arg is not None:
            kwargs["ssl"] = ssl_arg
        return await asyncpg.create_pool(**kwargs)

    async def startup(self) -> None:
        async with self._lock:
            if _pool_is_open(self._primary):
                return
            logger.info("Connecting DB primary=%s", redact_dsn(self.config.primary_dsn))
            self._primary = await self._create_pool(
                self.config.primary_dsn,
                min_size=self.config.min_size,
                max_size=self.config.max_size,
            )
            if self.config.replica_dsn:
                try:
                    logger.info("Connecting DB replica=%s", redact_dsn(self.config.replica_dsn))
                    self._replica = await self._create_pool(
                        self.config.replica_dsn,
                        min_size=max(1, self.config.min_size // 2),
                        max_size=max(2, self.config.max_size // 2),
                    )
                except Exception as exc:
                    logger.warning("Replica pool unavailable; using primary for reads: %s", exc)
                    self._replica = None
            self._started_at = time.monotonic()

    async def shutdown(self) -> None:
        async with self._lock:
            primary, self._primary = self._primary, None
            replica, self._replica = self._replica, None
            for label, pool in (("replica", replica), ("primary", primary)):
                if _pool_is_open(pool):
                    assert pool is not None
                    try:
                        await asyncio.wait_for(pool.close(), timeout=10.0)
                    except Exception as exc:
                        logger.warning("Error closing %s pool; terminating: %s", label, exc)
                        pool.terminate()

    def _primary_pool(self) -> asyncpg.Pool:
        if not _pool_is_open(self._primary):
            raise RuntimeError("DatabaseRouter primary pool is not started")
        assert self._primary is not None
        return self._primary

    def _can_use_replica(self) -> bool:
        if not self.has_replica:
            return False
        return time.monotonic() >= self._replica_disabled_until

    def _record_replica_failure(self, exc: Exception) -> None:
        self._replica_failures += 1
        backoff = min(60.0, 2.0 ** min(self._replica_failures, 5))
        self._replica_disabled_until = time.monotonic() + backoff
        logger.warning(
            "Replica read failed (%d); falling back to primary for %.1fs: %s",
            self._replica_failures,
            backoff,
            exc,
        )

    def _record_replica_success(self) -> None:
        self._replica_failures = 0
        self._replica_disabled_until = 0.0

    @asynccontextmanager
    async def primary_conn(self) -> AsyncIterator[asyncpg.Connection]:
        pool = self._primary_pool()
        async with pool.acquire() as conn:
            yield conn

    @asynccontextmanager
    async def read_conn(self, *, consistent: bool = False) -> AsyncIterator[asyncpg.Connection]:
        if consistent or not self._can_use_replica():
            async with self.primary_conn() as conn:
                yield conn
            return

        replica = self._replica
        assert replica is not None
        try:
            async with replica.acquire() as conn:
                yield conn
            self._record_replica_success()
            return
        except (asyncpg.PostgresError, OSError, asyncio.TimeoutError) as exc:
            self._record_replica_failure(exc)

        async with self.primary_conn() as conn:
            yield conn

    @asynccontextmanager
    async def primary_tx(self, *, isolation: Optional[str] = None) -> AsyncIterator[asyncpg.Connection]:
        async with self.primary_conn() as conn:
            if isolation:
                async with conn.transaction(isolation=isolation):
                    yield conn
            else:
                async with conn.transaction():
                    yield conn

    async def connect_direct(self) -> asyncpg.Connection:
        dsn = self.config.direct_dsn or self.config.primary_dsn
        ssl_arg = _build_ssl_arg(self.config.sslmode)
        kwargs = {
            "dsn": dsn,
            "timeout": self.config.connect_timeout_sec,
            "statement_cache_size": 0,
        }
        if ssl_arg is not None:
            kwargs["ssl"] = ssl_arg
        conn = await asyncpg.connect(**kwargs)
        try:
            timeout_ms = int(self.config.command_timeout_sec * 1000)
            await conn.execute(f"SET statement_timeout = {timeout_ms}")
            await conn.execute("SET lock_timeout = 5000")
            return conn
        except Exception:
            await conn.close()
            raise

    async def healthcheck(self) -> dict[str, object]:
        start = time.monotonic()
        primary_ok = False
        primary_error: Optional[str] = None
        try:
            async with self.primary_conn() as conn:
                val = await asyncio.wait_for(conn.fetchval("SELECT 1"), timeout=3.0)
                primary_ok = val == 1
        except Exception as exc:
            primary_error = exc.__class__.__name__

        replica_ok: Optional[bool] = None
        if self.has_replica and self._replica is not None:
            try:
                async with self._replica.acquire() as conn:
                    val = await asyncio.wait_for(conn.fetchval("SELECT 1"), timeout=3.0)
                    replica_ok = val == 1
            except Exception:
                replica_ok = False

        latency_ms = round((time.monotonic() - start) * 1000.0, 2)
        pool = self._primary
        return {
            "ok": primary_ok,
            "latency_ms": latency_ms,
            "primary_error": primary_error,
            "replica_configured": self.config.replica_dsn is not None,
            "replica_ok": replica_ok,
            "replica_active": self._can_use_replica(),
            "pool_size": pool.get_size() if pool else 0,
            "pool_free": pool.get_idle_size() if pool else 0,
            "uptime_sec": round(time.monotonic() - self._started_at, 1) if self._started_at else 0.0,
        }


def create_router_from_env(*, require_direct: bool = False) -> DatabaseRouter:
    cfg = load_pool_config(require_direct=require_direct)
    return DatabaseRouter(cfg)
