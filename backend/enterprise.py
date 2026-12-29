from __future__ import annotations

import hashlib
import logging
import re
import secrets
from typing import Any, Optional

from common import (
    CONTROL_CHARS_PATTERN,
    DEVICE_ID_PATTERN,
    MERCHANT_ID_PATTERN,
    configure_logging,
    decrypt_secret,
    encrypt_secret,
    get_env,
    hash_token,
    load_multi_fernet,
    sanitize_text,
)

logger = configure_logging("nexa-enterprise")

_INVITE_CODE_RE = re.compile(r"\A[A-Za-z0-9_-]{8,64}\Z")
_REFERRAL_CODE_RE = re.compile(r"\A[A-Z0-9]{6,32}\Z")
_VALID_ROLES = {"owner", "cashier"}
_RESOLVABLE_DELETE_STATUSES = {"completed", "rejected"}


def _hash_invite_code(code: str) -> str:
    pepper = get_env("INVITE_CODE_PEPPER")
    if pepper:
        return hashlib.sha256(f"{pepper}:{code}".encode("utf-8")).hexdigest()
    return hash_token(code)


def normalize_invite_code(raw_code: str) -> str:
    if not isinstance(raw_code, str):
        raise ValueError("Invite code must be a string")
    cleaned = CONTROL_CHARS_PATTERN.sub("", raw_code).strip()
    if not _INVITE_CODE_RE.fullmatch(cleaned):
        raise ValueError("Invalid invite code format")
    return cleaned


def generate_invite_code() -> tuple[str, str]:
    code = f"NX-{secrets.token_urlsafe(12)}"
    return code, _hash_invite_code(code)


def normalize_referral_code(raw_code: str) -> str:
    if not isinstance(raw_code, str):
        raise ValueError("Referral code must be a string")
    cleaned = CONTROL_CHARS_PATTERN.sub("", raw_code).strip().upper()
    if not _REFERRAL_CODE_RE.fullmatch(cleaned):
        raise ValueError("Invalid referral code format")
    return cleaned


def validate_merchant_id(merchant_id: str) -> str:
    if not isinstance(merchant_id, str):
        raise ValueError("merchant_id must be a string")
    cleaned = merchant_id.strip()
    if not MERCHANT_ID_PATTERN.fullmatch(cleaned):
        raise ValueError("Invalid merchant_id")
    return cleaned


def validate_device_id(device_id: str) -> str:
    if not isinstance(device_id, str):
        raise ValueError("device_id must be a string")
    cleaned = device_id.strip()
    if not DEVICE_ID_PATTERN.fullmatch(cleaned):
        raise ValueError("Invalid device_id")
    return cleaned


async def get_merchant_member_role(conn, merchant_id: str, firebase_uid: str) -> Optional[str]:
    mid = validate_merchant_id(merchant_id)
    uid = sanitize_text(firebase_uid, 128)
    if not uid:
        return None
    role = await conn.fetchval(
        """
        SELECT role
        FROM merchant_members
        WHERE merchant_id = $1 AND firebase_uid = $2
        """,
        mid,
        uid,
    )
    if role in _VALID_ROLES:
        return str(role)
    owner_uid = await conn.fetchval(
        "SELECT firebase_uid FROM merchants WHERE merchant_id = $1",
        mid,
    )
    if owner_uid and owner_uid == uid:
        return "owner"
    return None


async def require_merchant_role(
    conn,
    merchant_id: str,
    firebase_uid: str,
    *,
    allowed_roles: set[str],
) -> str:
    role = await get_merchant_member_role(conn, merchant_id, firebase_uid)
    if role is None or role not in allowed_roles:
        raise PermissionError("Insufficient merchant permissions")
    return role


async def create_staff_invite(
    conn,
    *,
    merchant_id: str,
    created_by_uid: str,
    max_uses: int = 1,
    ttl_hours: int = 24,
) -> dict[str, Any]:
    mid = validate_merchant_id(merchant_id)
    creator = sanitize_text(created_by_uid, 128)
    if not creator:
        raise ValueError("Invalid creator UID")
    safe_uses = max(1, min(int(max_uses), 20))
    safe_ttl = max(1, min(int(ttl_hours), 168))

    code, code_hash = generate_invite_code()
    row = await conn.fetchrow(
        """
        INSERT INTO staff_invites (
            invite_code_hash, merchant_id, role, created_by_uid, max_uses, expires_at
        )
        VALUES (
            $1, $2, 'cashier', $3, $4, NOW() + make_interval(hours => $5)
        )
        RETURNING merchant_id, role, max_uses, expires_at, created_at
        """,
        code_hash,
        mid,
        creator,
        safe_uses,
        safe_ttl,
    )
    return {
        "invite_code": code,
        "merchant_id": row["merchant_id"],
        "role": row["role"],
        "max_uses": row["max_uses"],
        "expires_at": row["expires_at"].isoformat(),
    }


async def redeem_staff_invite(conn, *, invite_code: str, firebase_uid: str) -> dict[str, Any]:
    code = normalize_invite_code(invite_code)
    uid = sanitize_text(firebase_uid, 128)
    if not uid:
        raise ValueError("Invalid firebase_uid")
    code_hash = _hash_invite_code(code)

    async with conn.transaction():
        invite = await conn.fetchrow(
            """
            UPDATE staff_invites
            SET uses_count = uses_count + 1
            WHERE invite_code_hash = $1
              AND revoked = FALSE
              AND expires_at > NOW()
              AND uses_count < max_uses
            RETURNING merchant_id, role
            """,
            code_hash,
        )
        if not invite:
            raise ValueError("Invite code is invalid, expired, or exhausted")

        mid = invite["merchant_id"]
        role = invite["role"]
        inserted = await conn.fetchval(
            """
            INSERT INTO merchant_members (merchant_id, firebase_uid, role)
            VALUES ($1, $2, $3)
            ON CONFLICT (merchant_id, firebase_uid) DO NOTHING
            RETURNING firebase_uid
            """,
            mid,
            uid,
            role,
        )
        return {
            "merchant_id": mid,
            "role": role,
            "already_member": inserted is None,
        }


async def save_reconciliation_config(
    conn,
    *,
    merchant_id: str,
    gateway_type: str,
    api_key: str,
    api_secret: str,
) -> None:
    mid = validate_merchant_id(merchant_id)
    gw = gateway_type.strip().lower()
    if gw not in {"razorpay", "cashfree", "payu"}:
        raise ValueError("Unsupported gateway_type")
    if not api_key.strip() or not api_secret.strip():
        raise ValueError("API key and secret are required")

    fernet = load_multi_fernet()
    if fernet is None:
        raise RuntimeError("Encryption keys not configured")

    key_enc = encrypt_secret(api_key.strip(), fernet)
    secret_enc = encrypt_secret(api_secret.strip(), fernet)

    await conn.execute(
        """
        INSERT INTO reconciliation_configs (
            merchant_id, gateway_type, api_key_enc, api_secret_enc
        )
        VALUES ($1, $2, $3, $4)
        ON CONFLICT (merchant_id) DO UPDATE
        SET gateway_type = EXCLUDED.gateway_type,
            api_key_enc = EXCLUDED.api_key_enc,
            api_secret_enc = EXCLUDED.api_secret_enc,
            updated_at = NOW()
        """,
        mid,
        gw,
        key_enc,
        secret_enc,
    )


async def load_reconciliation_credentials(conn, merchant_id: str) -> Optional[dict[str, str]]:
    mid = validate_merchant_id(merchant_id)
    row = await conn.fetchrow(
        """
        SELECT gateway_type, api_key_enc, api_secret_enc
        FROM reconciliation_configs
        WHERE merchant_id = $1
        """,
        mid,
    )
    if not row:
        return None
    fernet = load_multi_fernet()
    if fernet is None:
        raise RuntimeError("Encryption keys not configured")

    api_key = decrypt_secret(row["api_key_enc"], fernet)
    api_secret = decrypt_secret(row["api_secret_enc"], fernet)

    return {
        "gateway_type": row["gateway_type"],
        "api_key": api_key,
        "api_secret": api_secret,
    }


async def ensure_referral_code(conn, merchant_id: str) -> str:
    mid = validate_merchant_id(merchant_id)
    existing = await conn.fetchval(
        "SELECT code FROM referral_codes WHERE merchant_id = $1",
        mid,
    )
    if existing:
        return str(existing)

    for _ in range(5):
        digest = hashlib.sha256(f"{mid}:{secrets.token_hex(6)}".encode("utf-8")).hexdigest().upper()
        code = f"NX{digest[:10]}"
        await conn.execute(
            """
            INSERT INTO referral_codes (merchant_id, code)
            VALUES ($1, $2)
            ON CONFLICT DO NOTHING
            """,
            mid,
            code,
        )
        final_code = await conn.fetchval(
            "SELECT code FROM referral_codes WHERE merchant_id = $1",
            mid,
        )
        if final_code:
            return str(final_code)

    raise RuntimeError("Unable to allocate unique referral code")


async def submit_account_delete_request(
    conn,
    *,
    phone_or_email: str,
    merchant_id: Optional[str] = None,
    reason: Optional[str] = None,
) -> int:
    contact = sanitize_text(phone_or_email, 120)
    if len(contact) < 5:
        raise ValueError("Valid phone or email is required")
    mid = validate_merchant_id(merchant_id) if merchant_id else None
    safe_reason = sanitize_text(reason, 240) if reason else None

    req_id = await conn.fetchval(
        """
        INSERT INTO account_delete_requests (phone_or_email, merchant_id, reason, status)
        VALUES ($1, $2, $3, 'pending')
        RETURNING request_id
        """,
        contact,
        mid,
        safe_reason,
    )
    return int(req_id)


async def resolve_account_delete_request(
    conn,
    *,
    request_id: int,
    status: str,
    handled_by: str,
) -> bool:
    if status not in _RESOLVABLE_DELETE_STATUSES:
        raise ValueError("Invalid status transition")
    actor = sanitize_text(handled_by, 40)
    if not actor:
        raise ValueError("handled_by is required")

    updated = await conn.fetchval(
        """
        UPDATE account_delete_requests
        SET status = $2, handled_by = $3
        WHERE request_id = $1 AND status = 'pending'
        RETURNING request_id
        """,
        int(request_id),
        status,
        actor,
    )
    return updated is not None
