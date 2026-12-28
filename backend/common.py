from __future__ import annotations

import base64
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
import hashlib
import hmac
import json
import logging
import math
import os
import re
import sys
import threading
from typing import TYPE_CHECKING, Any, Optional

if TYPE_CHECKING:
    from cryptography.fernet import MultiFernet

MERCHANT_ID_PATTERN = re.compile(r"\A[A-Za-z0-9_-]{3,64}\Z")
DEVICE_ID_PATTERN = re.compile(r"\A[A-Za-z0-9_-]{1,64}\Z")
SIGNATURE_HEX_PATTERN = re.compile(r"\A[0-9a-fA-F]{64}\Z")
SIGNATURE_HEX_128_PATTERN = re.compile(r"\A[0-9a-fA-F]{128}\Z")
SIGNATURE_B64_PATTERN = re.compile(r"\A[A-Za-z0-9+/]{43}=\Z")
DIGITS_PATTERN = re.compile(r"\A[0-9]{10,16}\Z")
FCM_TOKEN_PATTERN = re.compile(r"\A[\x21-\x7e]{20,4096}\Z")
STRICT_RUPEE_STR_PATTERN = re.compile(r"\A[0-9]+(?:\.[0-9]+)?\Z")

CONTROL_CHARS_PATTERN = re.compile(
    r"[\x00-\x1f\x7f-\x9f\u200b-\u200f\u202a-\u202e\u2066-\u2069\ufeff]+"
)
MULTI_SPACE_PATTERN = re.compile(r"\s+")

_SENSITIVE_URL_PATTERN = re.compile(
    r"((?:postgres(?:ql)?|redis|rediss|amqps?|mongodb(?:\+srv)?)://[^:\s/@]+:)([^@\s/]+)(@)",
    re.IGNORECASE,
)
_PRIVATE_KEY_BLOCK_PATTERN = re.compile(
    r"-----BEGIN [A-Z0-9 ]{1,40}-----[^\n]*(?:\n[^\n]{1,200}){1,200}?\n-----END [A-Z0-9 ]{1,40}-----",
)
_BEARER_PATTERN = re.compile(r"(Bearer\s+)[^\s\"',;}]{1,512}", re.IGNORECASE)
_SENSITIVE_KV_PATTERN = re.compile(
    r'(["\']?(?:fcm_token|webhook_secret|api_secret|api_key|password|passwd|'
    r'secret_encryption_keys?|admin_api_key|metrics_api_key|x-admin-key|'
    r'x-metrics-key|x-razorpay-signature|x-webhook-signature|'
    r'x-firebase-appcheck|authorization|totp_secret|totp_code|'
    r'session_token|invite_code|private_key)["\']?\s*[:=]\s*["\']?)([^\s"\',;}]{1,512})',
    re.IGNORECASE,
)

MAX_SENDER_LENGTH = 120
MAX_DEVICE_LABEL_LENGTH = 64
MAX_METHOD_LENGTH = 32
MAX_AMOUNT_PAISE = 10_000_000_000
_MAX_AMOUNT_RUPEES = Decimal(MAX_AMOUNT_PAISE) / Decimal(100)
_MAX_AMOUNT_STR_LEN = 32
_MAX_SERVICE_ACCOUNT_BYTES = 1_048_576
_MAX_JSON_BYTES = 2_097_152

METHOD_LABELS = {
    "upi": "UPI",
    "card": "Card",
    "cc": "Card",
    "dc": "Card",
    "credit_card": "Card",
    "debit_card": "Card",
    "netbanking": "NetBanking",
    "net_banking": "NetBanking",
    "nb": "NetBanking",
    "wallet": "Wallet",
    "cash": "Wallet",
    "app": "Wallet",
    "emi": "EMI",
    "bank_transfer": "Bank Transfer",
}

_VALID_LOG_LEVELS = {"DEBUG", "INFO", "WARNING", "ERROR", "CRITICAL"}
_firebase_lock = threading.Lock()
_common_logger = logging.getLogger("nexa-common")


def mask_sensitive_text(text: str) -> str:
    if not isinstance(text, str) or not text:
        return ""
    bounded = text[:65536]
    masked = _PRIVATE_KEY_BLOCK_PATTERN.sub("[REDACTED_KEY]", bounded)
    masked = _SENSITIVE_URL_PATTERN.sub(r"\1[REDACTED]\3", masked)
    masked = _BEARER_PATTERN.sub(r"\1[REDACTED]", masked)
    masked = _SENSITIVE_KV_PATTERN.sub(r"\1[REDACTED]", masked)
    return masked


class SensitiveDataMaskFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        try:
            msg = record.getMessage()
            masked = mask_sensitive_text(msg)
            if masked != msg:
                record.msg = masked
                record.args = ()
            if record.exc_text:
                record.exc_text = mask_sensitive_text(record.exc_text)
        except Exception:
            pass
        return True


class JsonFormatter(logging.Formatter):
    def format(self, record: logging.LogRecord) -> str:
        payload: dict[str, Any] = {
            "ts": datetime.now(timezone.utc).isoformat(),
            "level": record.levelname,
            "logger": record.name,
            "msg": mask_sensitive_text(record.getMessage()),
        }
        if record.exc_info:
            payload["exc"] = mask_sensitive_text(self.formatException(record.exc_info))
        return json.dumps(payload, ensure_ascii=False, default=str)


def configure_logging(logger_name: str) -> logging.Logger:
    root = logging.getLogger()
    mask_filter = SensitiveDataMaskFilter()

    if not any(isinstance(f, SensitiveDataMaskFilter) for f in root.filters):
        root.addFilter(mask_filter)

    if not root.handlers:
        handler = logging.StreamHandler(sys.stdout)
        handler.setFormatter(JsonFormatter())
        handler.addFilter(mask_filter)
        handler._nexa_managed = True  # type: ignore[attr-defined]
        root.addHandler(handler)
    else:
        for handler in root.handlers:
            if not any(isinstance(f, SensitiveDataMaskFilter) for f in handler.filters):
                handler.addFilter(mask_filter)
            if getattr(handler, "_nexa_managed", False) and not isinstance(
                handler.formatter, JsonFormatter
            ):
                handler.setFormatter(JsonFormatter())

    raw_level = (os.getenv("LOG_LEVEL") or "INFO").strip().upper()
    if raw_level not in _VALID_LOG_LEVELS:
        raw_level = "INFO"
    root.setLevel(raw_level)
    return logging.getLogger(logger_name)


def get_env(name: str, default: Optional[str] = None) -> Optional[str]:
    val = os.getenv(name)
    if isinstance(val, str):
        stripped = val.strip()
        if stripped:
            return stripped
    return default


def get_bool_env(name: str, default: bool = False) -> bool:
    raw = get_env(name)
    if raw is None:
        return default
    lowered = raw.lower()
    if lowered in ("1", "true", "yes", "on"):
        return True
    if lowered in ("0", "false", "no", "off"):
        return False
    _common_logger.warning("Invalid boolean for env %s=%r; using %s", name, raw, default)
    return default


def get_int_env(
    name: str,
    default: int,
    min_val: int = 1,
    max_val: Optional[int] = None,
) -> int:
    if max_val is not None and min_val > max_val:
        raise ValueError(f"Invalid bounds for {name}: min_val={min_val} > max_val={max_val}")
    raw = get_env(name)
    if raw is None:
        return default
    try:
        parsed = int(raw)
    except ValueError:
        _common_logger.warning("Invalid integer for env %s=%r; using %d", name, raw, default)
        return default
    if parsed < min_val:
        _common_logger.warning(
            "Env %s=%d is below min %d; clamping to %d", name, parsed, min_val, min_val
        )
        return min_val
    if max_val is not None and parsed > max_val:
        _common_logger.warning(
            "Env %s=%d exceeds max %d; clamping to %d", name, parsed, max_val, max_val
        )
        return max_val
    return parsed


def constant_time_equals(a: str, b: str) -> bool:
    if not isinstance(a, str) or not isinstance(b, str):
        return False
    return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))


def _reject_json_constant(token: str) -> None:
    raise ValueError(f"Invalid JSON constant: {token}")


def _no_duplicate_keys_hook(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    obj: dict[str, Any] = {}
    for key, value in pairs:
        if key in obj:
            raise ValueError(f"Duplicate JSON key: {key!r}")
        obj[key] = value
    return obj


def parse_strict_json(
    raw_bytes: bytes | bytearray | memoryview,
    reject_duplicates: bool = True,
    max_bytes: int = _MAX_JSON_BYTES,
) -> Any:
    if not isinstance(raw_bytes, (bytes, bytearray, memoryview)):
        raise ValueError("JSON input must be bytes")
    raw = bytes(raw_bytes)
    if len(raw) > max_bytes:
        raise ValueError("JSON payload exceeds size limit")
    text = raw.decode("utf-8", errors="strict")
    pairs_hook = _no_duplicate_keys_hook if reject_duplicates else None
    try:
        return json.loads(
            text,
            parse_constant=_reject_json_constant,
            object_pairs_hook=pairs_hook,
        )
    except RecursionError as exc:
        raise ValueError("JSON nesting too deep") from exc


def load_multi_fernet() -> Optional[MultiFernet]:
    from cryptography.fernet import Fernet, MultiFernet

    raw_multi = get_env("SECRET_ENCRYPTION_KEYS")
    raw_source = raw_multi if raw_multi is not None else get_env("SECRET_ENCRYPTION_KEY")
    if not raw_source:
        return None

    entries = [item.strip() for item in raw_source.split(",") if item.strip()]
    if not entries:
        return None

    fernets: list[Fernet] = []
    for idx, candidate in enumerate(entries):
        try:
            fernets.append(Fernet(candidate.encode("ascii")))
        except (ValueError, TypeError, UnicodeEncodeError):
            _common_logger.error(
                "Invalid Fernet key at position %d in encryption config; refusing partial keyset.",
                idx,
            )
            return None
    return MultiFernet(fernets)


def load_fernet() -> Optional[MultiFernet]:
    return load_multi_fernet()


def encrypt_secret(plaintext: str, fernet: MultiFernet) -> str:
    if not isinstance(plaintext, str) or not plaintext:
        raise ValueError("Plaintext secret must be a non-empty string")
    return fernet.encrypt(plaintext.encode("utf-8")).decode("ascii")


def decrypt_secret(ciphertext: str, fernet: MultiFernet) -> str:
    from cryptography.fernet import InvalidToken

    if not isinstance(ciphertext, str) or not ciphertext:
        raise ValueError("Ciphertext must be a non-empty string")
    try:
        return fernet.decrypt(ciphertext.encode("ascii")).decode("utf-8")
    except (InvalidToken, ValueError, TypeError, UnicodeError) as exc:
        raise ValueError("Failed to decrypt secret") from exc


def rotate_secret(ciphertext: str, fernet: MultiFernet) -> str:
    from cryptography.fernet import InvalidToken

    if not isinstance(ciphertext, str) or not ciphertext:
        raise ValueError("Ciphertext must be a non-empty string")
    try:
        return fernet.rotate(ciphertext.encode("ascii")).decode("ascii")
    except (InvalidToken, ValueError, TypeError, UnicodeError) as exc:
        raise ValueError("Failed to rotate encrypted secret") from exc


def sanitize_text(value: Any, max_len: int = MAX_SENDER_LENGTH) -> str:
    if not isinstance(value, str) or max_len <= 0:
        return ""
    cleaned = CONTROL_CHARS_PATTERN.sub(" ", value)
    cleaned = MULTI_SPACE_PATTERN.sub(" ", cleaned).strip()
    return cleaned[:max_len]


def normalize_method(raw_method: Any, has_vpa: bool = False) -> str:
    if isinstance(raw_method, str):
        cleaned = CONTROL_CHARS_PATTERN.sub("", raw_method).strip().lower()
        cleaned = MULTI_SPACE_PATTERN.sub("_", cleaned)[:MAX_METHOD_LENGTH]
        if cleaned:
            return cleaned
    return "upi" if has_vpa else "unknown"


def hash_token(token: str) -> str:
    if not isinstance(token, str):
        raise ValueError("Token must be a string")
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def free_plan_status(plan_status: str) -> dict[str, Any]:
    suspended = isinstance(plan_status, str) and plan_status.strip().lower() == "suspended"
    return {
        "state": "suspended" if suspended else "active",
        "alerts_allowed": not suspended,
        "free_forever": True,
        "ad_free": True,
        "days_remaining": -1,
        "grace_days_remaining": 0,
        "show_reminder": False,
        "plan_expires_at": None,
    }


def parse_rupees_to_paise(raw_amount: Any) -> Optional[int]:
    if isinstance(raw_amount, bool) or raw_amount is None:
        return None

    if isinstance(raw_amount, int):
        if raw_amount <= 0 or raw_amount > (MAX_AMOUNT_PAISE // 100):
            return None
        return raw_amount * 100

    if isinstance(raw_amount, Decimal):
        if not raw_amount.is_finite() or raw_amount <= 0 or raw_amount > _MAX_AMOUNT_RUPEES:
            return None
        dec = raw_amount
    elif isinstance(raw_amount, float):
        if not math.isfinite(raw_amount) or raw_amount <= 0:
            return None
        dec = Decimal(str(raw_amount))
    elif isinstance(raw_amount, str):
        text = raw_amount.strip()
        if not text or len(text) > _MAX_AMOUNT_STR_LEN or not STRICT_RUPEE_STR_PATTERN.fullmatch(text):
            return None
        try:
            dec = Decimal(text)
        except InvalidOperation:
            return None
    else:
        return None

    if not dec.is_finite() or dec <= 0 or dec > _MAX_AMOUNT_RUPEES:
        return None

    paise_dec = dec * Decimal(100)
    try:
        if paise_dec != paise_dec.to_integral_value():
            return None
        paise = int(paise_dec)
    except (InvalidOperation, ValueError, OverflowError):
        return None

    if paise <= 0 or paise > MAX_AMOUNT_PAISE:
        return None
    return paise


def verify_razorpay_signature(raw_body: bytes, signature_header: str, secret: str) -> bool:
    if (
        not isinstance(raw_body, (bytes, bytearray, memoryview))
        or not isinstance(signature_header, str)
        or not isinstance(secret, str)
        or not secret
    ):
        return False
    if not SIGNATURE_HEX_PATTERN.fullmatch(signature_header):
        return False
    expected = hmac.new(secret.encode("utf-8"), bytes(raw_body), hashlib.sha256).hexdigest()
    return constant_time_equals(expected, signature_header.lower())


def verify_cashfree_signature(
    raw_body: bytes,
    timestamp_header: str,
    signature_header: str,
    secret: str,
) -> bool:
    if (
        not isinstance(raw_body, (bytes, bytearray, memoryview))
        or not isinstance(timestamp_header, str)
        or not isinstance(signature_header, str)
        or not isinstance(secret, str)
        or not secret
    ):
        return False
    if not DIGITS_PATTERN.fullmatch(timestamp_header):
        return False
    if not SIGNATURE_B64_PATTERN.fullmatch(signature_header):
        return False

    signed_payload = timestamp_header.encode("ascii") + bytes(raw_body)
    digest = hmac.new(secret.encode("utf-8"), signed_payload, hashlib.sha256).digest()
    expected_b64 = base64.b64encode(digest).decode("ascii")
    return constant_time_equals(expected_b64, signature_header)


def verify_payu_reverse_hash(form_data: dict[str, Any], salt: str) -> bool:
    if not isinstance(form_data, dict) or not isinstance(salt, str) or not salt:
        return False

    def _f(name: str) -> str:
        val = form_data.get(name)
        return "" if val is None else str(val)

    received_hash = _f("hash").strip().lower()
    if not SIGNATURE_HEX_128_PATTERN.fullmatch(received_hash):
        return False

    key = _f("key")
    txnid = _f("txnid")
    amount = _f("amount")
    status = _f("status")
    if not key.strip() or not txnid.strip() or not amount.strip() or not status.strip():
        return False

    parts = [
        salt,
        status,
        _f("udf10"),
        _f("udf9"),
        _f("udf8"),
        _f("udf7"),
        _f("udf6"),
        _f("udf5"),
        _f("udf4"),
        _f("udf3"),
        _f("udf2"),
        _f("udf1"),
        _f("email"),
        _f("firstname"),
        _f("productinfo"),
        amount,
        txnid,
        key,
    ]
    additional = _f("additionalCharges")
    if additional.strip():
        parts.insert(0, additional)

    hash_string = "|".join(parts)
    expected = hashlib.sha512(hash_string.encode("utf-8")).hexdigest()
    return constant_time_equals(expected, received_hash)


def _validate_service_account_dict(obj: Any) -> dict[str, Any]:
    if not isinstance(obj, dict):
        raise ValueError("Firebase service account must be a JSON object")
    if obj.get("type") != "service_account":
        raise ValueError("Firebase credential 'type' must be 'service_account'")
    for required_key in ("project_id", "client_email", "private_key"):
        val = obj.get(required_key)
        if not isinstance(val, str) or not val.strip():
            raise ValueError(f"Firebase credential missing required field: {required_key}")
    return obj


def load_service_account_dict() -> Optional[dict[str, Any]]:
    raw_json = get_env("FIREBASE_SERVICE_ACCOUNT_JSON")
    if raw_json is not None:
        parsed = parse_strict_json(raw_json.encode("utf-8"), reject_duplicates=True)
        return _validate_service_account_dict(parsed)

    cred_path = get_env("FIREBASE_CRED_PATH", "serviceAccountKey.json")
    if cred_path and os.path.isfile(cred_path):
        size = os.path.getsize(cred_path)
        if size <= 0 or size > _MAX_SERVICE_ACCOUNT_BYTES:
            raise ValueError(f"Firebase credentials file size invalid: {size} bytes")
        with open(cred_path, "rb") as f:
            parsed = parse_strict_json(f.read(), reject_duplicates=True)
        return _validate_service_account_dict(parsed)
    return None


def is_firebase_ready() -> bool:
    try:
        import firebase_admin
    except ImportError:
        return False
    try:
        firebase_admin.get_app()
        return True
    except ValueError:
        return False


def init_firebase(target_logger: Optional[logging.Logger] = None) -> bool:
    log = target_logger or _common_logger
    with _firebase_lock:
        if is_firebase_ready():
            return True
        try:
            import firebase_admin
            from firebase_admin import credentials
        except ImportError:
            log.error("firebase-admin package is not installed; Auth verification unavailable.")
            return False

        try:
            sa_dict = load_service_account_dict()
            if sa_dict is None:
                log.warning("Firebase credentials not configured yet.")
                return False
            cred = credentials.Certificate(sa_dict)
            firebase_admin.initialize_app(cred)
            log.info("Firebase Admin initialized for Auth JWT verification.")
            return True
        except Exception:
            log.exception("Failed to initialize Firebase Admin.")
            return False
