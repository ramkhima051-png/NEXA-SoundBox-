from __future__ import annotations

from datetime import datetime, timezone
import json
import logging
import re
import threading
import time
from typing import Any, Callable, Optional

from common import (
    CONTROL_CHARS_PATTERN,
    configure_logging,
    get_env,
    get_int_env,
    mask_sensitive_text,
)

logger = configure_logging("nexa-observability")

_METRIC_NAME_RE = re.compile(r"^[a-zA-Z_:][a-zA-Z0-9_:]*$")
_LABEL_NAME_RE = re.compile(r"^[a-zA-Z_][a-zA-Z0-9_]*$")
_MAX_COUNTER_SERIES = 4000
_MAX_HISTOGRAM_SERIES = 2000


def _escape_prom_label(value: Any) -> str:
    text = str(value if value is not None else "")
    text = CONTROL_CHARS_PATTERN.sub(" ", text)
    return text.replace("\\", "\\\\").replace("\n", "\\n").replace('"', '\\"')


def _format_labels(labels: Optional[dict[str, Any]]) -> str:
    if not labels:
        return ""
    items: list[str] = []
    for k in sorted(labels.keys()):
        if not _LABEL_NAME_RE.match(k):
            continue
        items.append(f'{k}="{_escape_prom_label(labels[k])}"')
    return "{" + ",".join(items) + "}" if items else ""


def _sanitize_meta(value: Any, depth: int = 0) -> Any:
    if depth >= 4:
        return "<truncated>"
    if isinstance(value, str):
        return mask_sensitive_text(CONTROL_CHARS_PATTERN.sub(" ", value))[:240]
    if isinstance(value, (int, float, bool)) or value is None:
        return value
    if isinstance(value, list):
        return [_sanitize_meta(item, depth + 1) for item in value[:20]]
    if isinstance(value, dict):
        out: dict[str, Any] = {}
        for idx, (k, v) in enumerate(value.items()):
            if idx >= 25:
                break
            out[str(k)[:64]] = _sanitize_meta(v, depth + 1)
        return out
    return mask_sensitive_text(str(value))[:240]


class MetricsRegistry:
    """Thread-safe Prometheus text-format counter, gauge, and histogram registry."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._counters: dict[tuple[str, tuple[tuple[str, str], ...]], float] = {}
        self._gauges: dict[tuple[str, tuple[tuple[str, str], ...]], float] = {}
        self._histograms: dict[
            tuple[str, tuple[tuple[str, str], ...]],
            tuple[list[float], list[int], float, int],
        ] = {}
        self._meta: dict[str, tuple[str, str]] = {}
        self._dropped_series: int = 0

    @staticmethod
    def _freeze_labels(labels: Optional[dict[str, Any]]) -> tuple[tuple[str, str], ...]:
        if not labels:
            return ()
        pairs: list[tuple[str, str]] = []
        for k in sorted(labels.keys()):
            if k == "le" or not _LABEL_NAME_RE.match(k):
                continue
            pairs.append((k, _escape_prom_label(labels[k])))
        return tuple(pairs)

    def _register_meta(self, name: str, metric_type: str, help_text: str) -> None:
        if not _METRIC_NAME_RE.match(name):
            return
        if name not in self._meta:
            clean_help = mask_sensitive_text(CONTROL_CHARS_PATTERN.sub(" ", help_text)).strip()
            self._meta[name] = (metric_type, clean_help or name)

    def inc_counter(
        self,
        name: str,
        value: float = 1.0,
        labels: Optional[dict[str, Any]] = None,
        help_text: str = "",
    ) -> None:
        if not _METRIC_NAME_RE.match(name) or value < 0:
            return
        key = self._freeze_labels(labels)
        with self._lock:
            self._register_meta(name, "counter", help_text or name)
            full_key = (name, key)
            if full_key not in self._counters and len(self._counters) >= _MAX_COUNTER_SERIES:
                self._dropped_series += 1
                return
            self._counters[full_key] = self._counters.get(full_key, 0.0) + float(value)

    def set_gauge(
        self,
        name: str,
        value: float,
        labels: Optional[dict[str, Any]] = None,
        help_text: str = "",
    ) -> None:
        if not _METRIC_NAME_RE.match(name):
            return
        key = self._freeze_labels(labels)
        with self._lock:
            self._register_meta(name, "gauge", help_text or name)
            self._gauges[(name, key)] = float(value)

    def observe_histogram(
        self,
        name: str,
        value: float,
        labels: Optional[dict[str, Any]] = None,
        buckets: Optional[list[float]] = None,
        help_text: str = "",
    ) -> None:
        if not _METRIC_NAME_RE.match(name) or value < 0:
            return
        key = self._freeze_labels(labels)
        default_buckets = buckets or [
            0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0
        ]
        with self._lock:
            self._register_meta(name, "histogram", help_text or name)
            full_key = (name, key)
            existing = self._histograms.get(full_key)
            if existing is None:
                if len(self._histograms) >= _MAX_HISTOGRAM_SERIES:
                    self._dropped_series += 1
                    return
                bounds = sorted({float(b) for b in default_buckets if float(b) > 0})
                counts = [0 for _ in bounds]
                total_sum = 0.0
                total_count = 0
            else:
                bounds, old_counts, total_sum, total_count = existing
                counts = list(old_counts)

            for idx, bound in enumerate(bounds):
                if value <= bound:
                    counts[idx] += 1
            total_sum += float(value)
            total_count += 1
            self._histograms[full_key] = (bounds, counts, total_sum, total_count)

    def reset_series(self) -> None:
        with self._lock:
            self._counters.clear()
            self._gauges.clear()
            self._histograms.clear()
            self._dropped_series = 0

    def render_prometheus(self) -> str:
        lines: list[str] = []
        with self._lock:
            by_name: dict[str, list[tuple[str, tuple[tuple[str, str], ...], Any]]] = {}
            for (name, labels), val in self._counters.items():
                by_name.setdefault(name, []).append(("counter", labels, val))
            for (name, labels), val in self._gauges.items():
                by_name.setdefault(name, []).append(("gauge", labels, val))
            for (name, labels), hist in self._histograms.items():
                by_name.setdefault(name, []).append(("histogram", labels, hist))

            for name in sorted(self._meta.keys()):
                mtype, mhelp = self._meta[name]
                lines.append(f"# HELP {name} {mhelp}")
                lines.append(f"# TYPE {name} {mtype}")
                entries = by_name.get(name, [])
                if mtype in ("counter", "gauge"):
                    for _, labels, val in entries:
                        lbl = _format_labels(dict(labels))
                        lines.append(f"{name}{lbl} {val:g}")
                elif mtype == "histogram":
                    for _, labels, hist in entries:
                        bounds, counts, total_sum, total_count = hist
                        base_dict = dict(labels)
                        running = 0
                        for bound, cnt in zip(bounds, counts):
                            running += cnt
                            b_lbl = _format_labels({**base_dict, "le": f"{bound:g}"})
                            lines.append(f"{name}_bucket{b_lbl} {running}")
                        inf_lbl = _format_labels({**base_dict, "le": "+Inf"})
                        lines.append(f"{name}_bucket{inf_lbl} {total_count}")
                        s_lbl = _format_labels(base_dict)
                        lines.append(f"{name}_sum{s_lbl} {total_sum:g}")
                        c_lbl = _format_labels(base_dict)
                        lines.append(f"{name}_count{c_lbl} {total_count}")

            if self._dropped_series > 0:
                lines.append("# HELP nexa_metrics_dropped_series_total Series dropped due to cardinality cap")
                lines.append("# TYPE nexa_metrics_dropped_series_total counter")
                lines.append(f"nexa_metrics_dropped_series_total {self._dropped_series}")

        return "\n".join(lines) + ("\n" if lines else "")


metrics = MetricsRegistry()


def _normalize_metric_path(path: str) -> str:
    safe_path = path if path.startswith("/") else "/unknown"
    parts = [p for p in safe_path.split("/") if p]
    if not parts:
        return "/"
    if parts[0] == "webhook" and len(parts) >= 3:
        return f"/webhook/{parts[1]}/<merchant>"
    if len(parts) >= 3 and parts[0] in {"merchants", "admin", "orders"}:
        return f"/{parts[0]}/<id>/{parts[2]}"
    return "/" + "/".join(parts[:3])


def record_http_metric(method: str, path: str, status_code: int, duration_sec: float) -> None:
    safe_path = _normalize_metric_path(path)
    metrics.inc_counter(
        "nexa_http_requests_total",
        labels={"method": method.upper(), "path": safe_path, "status": str(status_code)},
        help_text="Total HTTP requests served by NEXA API",
    )
    metrics.observe_histogram(
        "nexa_http_request_duration_seconds",
        max(0.0, float(duration_sec)),
        labels={"method": method.upper(), "path": safe_path},
        help_text="HTTP request latency in seconds",
    )


async def send_ops_alert(
    title: str,
    message: str,
    *,
    severity: str = "warning",
    meta: Optional[dict[str, Any]] = None,
) -> None:
    """
    Sends operational alerts to optional webhook (Slack/Discord/PagerDuty-compatible)
    with cooldown deduplication so alert storms do not overwhelm operators.
    """
    webhook_url = get_env("OPS_ALERT_WEBHOOK_URL")
    if not webhook_url:
        return
    if not webhook_url.startswith("https://"):
        logger.warning("OPS_ALERT_WEBHOOK_URL must use https://; skipping alert")
        return

    cooldown_sec = get_int_env("OPS_ALERT_COOLDOWN_SEC", 300, min_val=10, max_val=86400)
    safe_severity = severity if severity in {"info", "warning", "critical"} else "warning"
    safe_title = mask_sensitive_text(CONTROL_CHARS_PATTERN.sub(" ", title))[:160]
    dedupe_key = f"{safe_severity}:{safe_title}"
    now = time.monotonic()

    last_sent = getattr(send_ops_alert, "_last_sent", None)
    if not isinstance(last_sent, dict):
        last_sent = {}
        setattr(send_ops_alert, "_last_sent", last_sent)

    prev = last_sent.get(dedupe_key, 0.0)
    if now - prev < cooldown_sec:
        return
    last_sent[dedupe_key] = now

    payload = {
        "service": "nexa-soundbox",
        "severity": safe_severity,
        "title": safe_title,
        "message": mask_sensitive_text(CONTROL_CHARS_PATTERN.sub(" ", message))[:1000],
        "meta": _sanitize_meta(meta or {}),
        "ts": datetime.now(timezone.utc).isoformat(),
    }

    try:
        import httpx  # type: ignore[import-not-found]
    except ImportError:
        logger.warning("httpx not installed; cannot send ops alert webhook")
        return

    try:
        async with httpx.AsyncClient(timeout=5.0, follow_redirects=False) as client:
            resp = await client.post(webhook_url, json=payload)
            if resp.status_code >= 400:
                logger.warning("Ops alert webhook returned HTTP %s", resp.status_code)
    except Exception as exc:
        logger.warning("Ops alert webhook dispatch failed: %s", mask_sensitive_text(str(exc)))


def create_request_timing_middleware() -> Callable:
    """Optional FastAPI middleware factory (keeps observability importable in workers)."""
    from fastapi import Request

    async def timing_middleware(request: Request, call_next):
        start = time.monotonic()
        raw_req_id = request.headers.get("x-request-id") or ""
        req_id = CONTROL_CHARS_PATTERN.sub("", raw_req_id).strip()[:64]
        if not req_id:
            req_id = f"req-{int(start * 1_000_000) % 100_000_000}"

        route = request.scope.get("route")
        route_path = getattr(route, "path", None) or request.url.path

        try:
            response = await call_next(request)
        except Exception:
            duration = time.monotonic() - start
            record_http_metric(request.method, route_path, 500, duration)
            raise
        duration = time.monotonic() - start
        record_http_metric(request.method, route_path, response.status_code, duration)
        response.headers["X-Request-Id"] = req_id
        return response

    return timing_middleware
