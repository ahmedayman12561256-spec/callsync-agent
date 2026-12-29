"""
Consent-based Call Log Sync Backend (Enterprise CRM / Family Safety).

All devices must explicitly opt in using a one-time pairing code generated
from the admin dashboard, with consent_accepted=True recorded on the server.
"""

from __future__ import annotations

import csv
import hashlib
import hmac
import io
import os
import secrets
import sqlite3
from contextlib import contextmanager
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Literal, Optional

from fastapi import Depends, FastAPI, Header, HTTPException, Query, Request, Response
from fastapi.responses import FileResponse, StreamingResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel, Field

BASE_DIR = Path(__file__).resolve().parent
DATA_DIR = Path(os.environ.get("CALLSYNC_DATA_DIR", str(BASE_DIR / "data")))
DB_PATH = Path(os.environ.get("CALLSYNC_DB_PATH", str(DATA_DIR / "callsync.db")))
STATIC_DIR = BASE_DIR / "static"

ADMIN_PASSWORD = os.environ.get("CALLSYNC_ADMIN_PASSWORD", "callsync-admin")
SESSION_TTL_HOURS = 12
PAIRING_TTL_MINUTES = 15
SESSION_COOKIE_NAME = "callsync_session"

Direction = Literal["incoming", "outgoing", "missed", "rejected"]
SyncStatus = Literal["active", "paused"]

app = FastAPI(
    title="CallSync API — نظام مزامنة المكالمات بموافقة صريحة",
    version="1.0.0",
    description="واجهة برمجية لمزامنة بيانات المكالمات بموافقة صريحة من صاحب الجهاز.",
)


# ---------------------------------------------------------------------------
# Database helpers
# ---------------------------------------------------------------------------

def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def utc_now_iso() -> str:
    return utc_now().isoformat(timespec="seconds")


def hash_secret(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def generate_pairing_code() -> str:
    alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"  # excludes ambiguous 0/O/1/I
    part1 = "".join(secrets.choice(alphabet) for _ in range(4))
    part2 = "".join(secrets.choice(alphabet) for _ in range(4))
    return f"{part1}-{part2}"


def normalize_pairing_code(raw: str) -> str:
    cleaned = "".join(ch for ch in raw.upper().strip() if ch.isalnum())
    if len(cleaned) == 8:
        return f"{cleaned[:4]}-{cleaned[4:]}"
    return raw.upper().strip()


@contextmanager
def get_db():
    DATA_DIR.mkdir(parents=True, exist_ok=True)
    DB_PATH.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(DB_PATH, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA foreign_keys = ON;")
    try:
        yield conn
        conn.commit()
    finally:
        conn.close()


def init_db() -> None:
    with get_db() as conn:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS admin_sessions (
                token_hash TEXT PRIMARY KEY,
                created_at TEXT NOT NULL,
                expires_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS pairing_codes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                code TEXT UNIQUE NOT NULL,
                label TEXT NOT NULL,
                created_at TEXT NOT NULL,
                expires_at TEXT NOT NULL,
                used_at TEXT,
                used_by_device_id INTEGER
            );

            CREATE TABLE IF NOT EXISTS devices (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                model TEXT,
                android_version TEXT,
                token_hash TEXT UNIQUE NOT NULL,
                consent_accepted INTEGER NOT NULL DEFAULT 1,
                consent_at TEXT NOT NULL,
                sync_status TEXT NOT NULL DEFAULT 'active',
                paired_at TEXT NOT NULL,
                last_seen_at TEXT,
                revoked_at TEXT
            );

            CREATE TABLE IF NOT EXISTS call_logs (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                device_id INTEGER NOT NULL,
                external_id TEXT NOT NULL,
                phone_number TEXT NOT NULL,
                contact_name TEXT,
                direction TEXT NOT NULL,
                duration_seconds INTEGER NOT NULL DEFAULT 0,
                started_at TEXT NOT NULL,
                synced_at TEXT NOT NULL,
                UNIQUE(device_id, external_id),
                FOREIGN KEY(device_id) REFERENCES devices(id) ON DELETE CASCADE
            );

            CREATE INDEX IF NOT EXISTS idx_calls_started_at ON call_logs(started_at DESC);
            CREATE INDEX IF NOT EXISTS idx_calls_device_id ON call_logs(device_id);
            CREATE INDEX IF NOT EXISTS idx_calls_direction ON call_logs(direction);
            """
        )


@app.on_event("startup")
def on_startup() -> None:
    init_db()


# ---------------------------------------------------------------------------
# Request / Response Models
# ---------------------------------------------------------------------------

class AdminLoginRequest(BaseModel):
    password: str = Field(..., min_length=1, max_length=200)


class CreatePairingCodeRequest(BaseModel):
    label: str = Field(..., min_length=1, max_length=80)
    expires_minutes: int = Field(default=PAIRING_TTL_MINUTES, ge=1, le=120)


class PairDeviceRequest(BaseModel):
    pairing_code: str = Field(..., min_length=4, max_length=20)
    device_name: str = Field(..., min_length=1, max_length=80)
    device_model: Optional[str] = Field(default=None, max_length=80)
    android_version: Optional[str] = Field(default=None, max_length=40)
    consent_accepted: bool = Field(...)


class HeartbeatRequest(BaseModel):
    sync_status: SyncStatus = "active"


class CallItem(BaseModel):
    external_id: str = Field(..., min_length=1, max_length=120)
    phone_number: str = Field(..., min_length=1, max_length=40)
    contact_name: Optional[str] = Field(default=None, max_length=120)
    direction: Direction
    duration_seconds: int = Field(default=0, ge=0, le=86400 * 7)
    started_at: str = Field(..., min_length=10, max_length=40)


class UploadCallsRequest(BaseModel):
    calls: list[CallItem] = Field(..., min_length=1, max_length=200)


# ---------------------------------------------------------------------------
# Auth Dependencies
# ---------------------------------------------------------------------------

def _extract_bearer(authorization: Optional[str]) -> Optional[str]:
    if not authorization:
        return None
    parts = authorization.strip().split(" ", 1)
    if len(parts) == 2 and parts[0].lower() == "bearer":
        return parts[1].strip()
    return None


def require_admin(
    request: Request,
    authorization: Optional[str] = Header(default=None),
) -> str:
    token = _extract_bearer(authorization) or request.cookies.get(SESSION_COOKIE_NAME)
    if not token:
        raise HTTPException(status_code=401, detail="يلزم تسجيل الدخول كمسؤول.")

    token_hash = hash_secret(token)
    now_iso = utc_now_iso()
    with get_db() as conn:
        row = conn.execute(
            "SELECT token_hash, expires_at FROM admin_sessions WHERE token_hash = ?",
            (token_hash,),
        ).fetchone()
        if not row or row["expires_at"] <= now_iso:
            raise HTTPException(status_code=401, detail="انتهت جلسة المسؤول، يرجى تسجيل الدخول مجدداً.")
    return token_hash


def require_device(authorization: Optional[str] = Header(default=None)) -> sqlite3.Row:
    token = _extract_bearer(authorization)
    if not token:
        raise HTTPException(status_code=401, detail="رمز الجهاز مفقود.")

    token_hash = hash_secret(token)
    with get_db() as conn:
        row = conn.execute(
            "SELECT * FROM devices WHERE token_hash = ? AND revoked_at IS NULL",
            (token_hash,),
        ).fetchone()
        if not row:
            raise HTTPException(status_code=401, detail="تم إلغاء ربط هذا الجهاز أو رمز الدخول غير صالح.")
    return row


# ---------------------------------------------------------------------------
# Public / Health Endpoints
# ---------------------------------------------------------------------------

@app.get("/api/health")
def health():
    return {"status": "ok", "service": "callsync", "time": utc_now_iso()}


# ---------------------------------------------------------------------------
# Admin Auth Endpoints
# ---------------------------------------------------------------------------

@app.post("/api/admin/login")
def admin_login(payload: AdminLoginRequest, response: Response):
    if not hmac.compare_digest(payload.password, ADMIN_PASSWORD):
        raise HTTPException(status_code=401, detail="كلمة المرور غير صحيحة.")

    raw_token = secrets.token_urlsafe(32)
    token_hash = hash_secret(raw_token)
    created_at = utc_now_iso()
    expires_at = (utc_now() + timedelta(hours=SESSION_TTL_HOURS)).isoformat(timespec="seconds")

    with get_db() as conn:
        conn.execute("DELETE FROM admin_sessions WHERE expires_at <= ?", (created_at,))
        conn.execute(
            "INSERT INTO admin_sessions (token_hash, created_at, expires_at) VALUES (?, ?, ?)",
            (token_hash, created_at, expires_at),
        )

    response.set_cookie(
        key=SESSION_COOKIE_NAME,
        value=raw_token,
        httponly=True,
        samesite="lax",
        max_age=SESSION_TTL_HOURS * 3600,
    )
    return {
        "authenticated": True,
        "token": raw_token,
        "expires_at": expires_at,
    }


@app.post("/api/admin/logout")
def admin_logout(
    request: Request,
    response: Response,
    authorization: Optional[str] = Header(default=None),
):
    token = _extract_bearer(authorization) or request.cookies.get(SESSION_COOKIE_NAME)
    if token:
        with get_db() as conn:
            conn.execute("DELETE FROM admin_sessions WHERE token_hash = ?", (hash_secret(token),))
    response.delete_cookie(SESSION_COOKIE_NAME)
    return {"authenticated": False}


@app.get("/api/admin/me")
def admin_me(_: str = Depends(require_admin)):
    return {
        "authenticated": True,
        "default_password_in_use": ADMIN_PASSWORD == "callsync-admin",
    }


# ---------------------------------------------------------------------------
# Pairing Code Endpoints (Admin)
# ---------------------------------------------------------------------------

@app.post("/api/pairing-codes", status_code=201)
def create_pairing_code(
    payload: CreatePairingCodeRequest,
    _: str = Depends(require_admin),
):
    now = utc_now()
    created_at = now.isoformat(timespec="seconds")
    expires_at = (now + timedelta(minutes=payload.expires_minutes)).isoformat(timespec="seconds")

    with get_db() as conn:
        code = generate_pairing_code()
        while conn.execute("SELECT 1 FROM pairing_codes WHERE code = ?", (code,)).fetchone():
            code = generate_pairing_code()

        cursor = conn.execute(
            """
            INSERT INTO pairing_codes (code, label, created_at, expires_at)
            VALUES (?, ?, ?, ?)
            """,
            (code, payload.label.strip(), created_at, expires_at),
        )
        code_id = cursor.lastrowid

    return {
        "id": code_id,
        "code": code,
        "label": payload.label.strip(),
        "created_at": created_at,
        "expires_at": expires_at,
    }


@app.get("/api/pairing-codes")
def list_pairing_codes(_: str = Depends(require_admin)):
    now_iso = utc_now_iso()
    with get_db() as conn:
        rows = conn.execute(
            """
            SELECT id, code, label, created_at, expires_at
            FROM pairing_codes
            WHERE used_at IS NULL AND expires_at > ?
            ORDER BY id DESC
            """,
            (now_iso,),
        ).fetchall()
    return {"pairing_codes": [dict(r) for r in rows]}


@app.delete("/api/pairing-codes/{code_id}")
def delete_pairing_code(code_id: int, _: str = Depends(require_admin)):
    with get_db() as conn:
        cursor = conn.execute(
            "DELETE FROM pairing_codes WHERE id = ? AND used_at IS NULL",
            (code_id,),
        )
        if cursor.rowcount == 0:
            raise HTTPException(status_code=404, detail="رمز الإقران غير موجود أو تم استخدامه بالفعل.")
    return {"deleted": True}


# ---------------------------------------------------------------------------
# Device Endpoints
# ---------------------------------------------------------------------------

@app.post("/api/devices/pair", status_code=201)
def pair_device(payload: PairDeviceRequest):
    if not payload.consent_accepted:
        raise HTTPException(
            status_code=400,
            detail="لا يمكن ربط الجهاز بدون الموافقة الصريحة من صاحبه.",
        )

    code = normalize_pairing_code(payload.pairing_code)
    now_iso = utc_now_iso()

    with get_db() as conn:
        pairing = conn.execute(
            "SELECT * FROM pairing_codes WHERE code = ?",
            (code,),
        ).fetchone()

        if not pairing:
            raise HTTPException(status_code=404, detail="رمز الإقران غير صحيح.")
        if pairing["used_at"] is not None:
            raise HTTPException(status_code=409, detail="تم استخدام رمز الإقران هذا مسبقاً.")
        if pairing["expires_at"] <= now_iso:
            raise HTTPException(status_code=410, detail="انتهت صلاحية رمز الإقران، أنشئ رمزاً جديداً.")

        raw_token = secrets.token_urlsafe(32)
        token_hash = hash_secret(raw_token)
        final_name = payload.device_name.strip() or pairing["label"]

        cursor = conn.execute(
            """
            INSERT INTO devices (
                name, model, android_version, token_hash,
                consent_accepted, consent_at, sync_status, paired_at, last_seen_at
            )
            VALUES (?, ?, ?, ?, 1, ?, 'active', ?, ?)
            """,
            (
                final_name,
                payload.device_model,
                payload.android_version,
                token_hash,
                now_iso,
                now_iso,
                now_iso,
            ),
        )
        device_id = cursor.lastrowid

        conn.execute(
            "UPDATE pairing_codes SET used_at = ?, used_by_device_id = ? WHERE id = ?",
            (now_iso, device_id, pairing["id"]),
        )

    return {
        "device_id": device_id,
        "device_name": final_name,
        "pairing_label": pairing["label"],
        "device_token": raw_token,
        "sync_status": "active",
        "consent_at": now_iso,
    }


@app.post("/api/devices/heartbeat")
def device_heartbeat(
    payload: HeartbeatRequest,
    device: sqlite3.Row = Depends(require_device),
):
    now_iso = utc_now_iso()
    with get_db() as conn:
        conn.execute(
            "UPDATE devices SET sync_status = ?, last_seen_at = ? WHERE id = ?",
            (payload.sync_status, now_iso, device["id"]),
        )
    return {
        "device_id": device["id"],
        "sync_status": payload.sync_status,
        "last_seen_at": now_iso,
    }


@app.post("/api/devices/unpair")
def device_unpair(device: sqlite3.Row = Depends(require_device)):
    now_iso = utc_now_iso()
    with get_db() as conn:
        conn.execute(
            "UPDATE devices SET revoked_at = ?, sync_status = 'paused' WHERE id = ?",
            (now_iso, device["id"]),
        )
    return {"unpaired": True, "device_id": device["id"]}


@app.get("/api/devices")
def list_devices(_: str = Depends(require_admin)):
    with get_db() as conn:
        rows = conn.execute(
            """
            SELECT
                d.id,
                d.name,
                d.model,
                d.android_version,
                d.consent_accepted,
                d.consent_at,
                d.sync_status,
                d.paired_at,
                d.last_seen_at,
                d.revoked_at,
                COUNT(c.id) AS call_count,
                MAX(c.started_at) AS last_call_at
            FROM devices d
            LEFT JOIN call_logs c ON c.device_id = d.id
            GROUP BY d.id
            ORDER BY (d.revoked_at IS NOT NULL) ASC, d.id DESC
            """
        ).fetchall()
    return {"devices": [dict(r) for r in rows]}


@app.delete("/api/devices/{device_id}")
def revoke_device(
    device_id: int,
    delete_calls: bool = Query(default=False),
    _: str = Depends(require_admin),
):
    now_iso = utc_now_iso()
    with get_db() as conn:
        existing = conn.execute("SELECT id FROM devices WHERE id = ?", (device_id,)).fetchone()
        if not existing:
            raise HTTPException(status_code=404, detail="الجهاز غير موجود.")

        conn.execute(
            "UPDATE devices SET revoked_at = ?, sync_status = 'paused' WHERE id = ?",
            (now_iso, device_id),
        )
        deleted_calls = 0
        if delete_calls:
            cur = conn.execute("DELETE FROM call_logs WHERE device_id = ?", (device_id,))
            deleted_calls = cur.rowcount

    return {
        "revoked": True,
        "device_id": device_id,
        "deleted_calls": deleted_calls,
    }


# ---------------------------------------------------------------------------
# Call Log Endpoints
# ---------------------------------------------------------------------------

def _validate_iso_timestamp(value: str) -> str:
    candidate = value.strip().replace("Z", "+00:00")
    try:
        dt = datetime.fromisoformat(candidate)
    except ValueError as exc:
        raise HTTPException(
            status_code=400,
            detail=f"صيغة التوقيت غير صالحة: {value}",
        ) from exc
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt.astimezone(timezone.utc).isoformat(timespec="seconds")


@app.post("/api/calls", status_code=201)
def upload_calls(
    payload: UploadCallsRequest,
    device: sqlite3.Row = Depends(require_device),
):
    now_iso = utc_now_iso()
    inserted = 0
    duplicates = 0

    with get_db() as conn:
        for item in payload.calls:
            started_iso = _validate_iso_timestamp(item.started_at)
            phone = item.phone_number.strip()
            contact = item.contact_name.strip() if item.contact_name else None
            cur = conn.execute(
                """
                INSERT OR IGNORE INTO call_logs (
                    device_id, external_id, phone_number, contact_name,
                    direction, duration_seconds, started_at, synced_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    device["id"],
                    item.external_id.strip(),
                    phone,
                    contact,
                    item.direction,
                    item.duration_seconds,
                    started_iso,
                    now_iso,
                ),
            )
            if cur.rowcount > 0:
                inserted += 1
            else:
                duplicates += 1

        conn.execute(
            "UPDATE devices SET last_seen_at = ?, sync_status = 'active' WHERE id = ?",
            (now_iso, device["id"]),
        )

    return {
        "device_id": device["id"],
        "inserted": inserted,
        "duplicates": duplicates,
        "received": len(payload.calls),
        "synced_at": now_iso,
    }


def _build_calls_where(
    device_id: Optional[int],
    direction: Optional[str],
    q: Optional[str],
) -> tuple[str, list]:
    clauses: list[str] = []
    params: list = []

    if device_id is not None:
        clauses.append("c.device_id = ?")
        params.append(device_id)
    if direction in {"incoming", "outgoing", "missed", "rejected"}:
        clauses.append("c.direction = ?")
        params.append(direction)
    if q and q.strip():
        like = f"%{q.strip()}%"
        clauses.append("(c.phone_number LIKE ? OR COALESCE(c.contact_name, '') LIKE ? OR d.name LIKE ?)")
        params.extend([like, like, like])

    where_sql = f"WHERE {' AND '.join(clauses)}" if clauses else ""
    return where_sql, params


@app.get("/api/calls")
def list_calls(
    device_id: Optional[int] = Query(default=None),
    direction: Optional[str] = Query(default=None),
    q: Optional[str] = Query(default=None),
    limit: int = Query(default=50, ge=1, le=200),
    offset: int = Query(default=0, ge=0),
    _: str = Depends(require_admin),
):
    where_sql, params = _build_calls_where(device_id, direction, q)
    with get_db() as conn:
        total = conn.execute(
            f"""
            SELECT COUNT(*) AS cnt
            FROM call_logs c
            JOIN devices d ON d.id = c.device_id
            {where_sql}
            """,
            params,
        ).fetchone()["cnt"]

        rows = conn.execute(
            f"""
            SELECT
                c.id,
                c.device_id,
                d.name AS device_name,
                c.external_id,
                c.phone_number,
                c.contact_name,
                c.direction,
                c.duration_seconds,
                c.started_at,
                c.synced_at
            FROM call_logs c
            JOIN devices d ON d.id = c.device_id
            {where_sql}
            ORDER BY c.started_at DESC, c.id DESC
            LIMIT ? OFFSET ?
            """,
            [*params, limit, offset],
        ).fetchall()

    return {
        "total": total,
        "limit": limit,
        "offset": offset,
        "calls": [dict(r) for r in rows],
    }


@app.get("/api/calls/export")
def export_calls_csv(
    device_id: Optional[int] = Query(default=None),
    direction: Optional[str] = Query(default=None),
    q: Optional[str] = Query(default=None),
    _: str = Depends(require_admin),
):
    where_sql, params = _build_calls_where(device_id, direction, q)
    direction_labels = {
        "incoming": "واردة",
        "outgoing": "صادرة",
        "missed": "فائتة",
        "rejected": "مرفوضة",
    }

    with get_db() as conn:
        rows = conn.execute(
            f"""
            SELECT
                d.name AS device_name,
                c.phone_number,
                COALESCE(c.contact_name, '') AS contact_name,
                c.direction,
                c.duration_seconds,
                c.started_at,
                c.synced_at
            FROM call_logs c
            JOIN devices d ON d.id = c.device_id
            {where_sql}
            ORDER BY c.started_at DESC
            LIMIT 5000
            """,
            params,
        ).fetchall()

    buffer = io.StringIO()
    buffer.write("\ufeff")  # UTF-8 BOM for proper Arabic rendering in Excel
    writer = csv.writer(buffer)
    writer.writerow(["الجهاز", "رقم الهاتف", "الاسم المحفوظ", "النوع", "المدة (ثانية)", "وقت المكالمة", "وقت المزامنة"])
    for r in rows:
        writer.writerow([
            r["device_name"],
            r["phone_number"],
            r["contact_name"],
            direction_labels.get(r["direction"], r["direction"]),
            r["duration_seconds"],
            r["started_at"],
            r["synced_at"],
        ])

    buffer.seek(0)
    return StreamingResponse(
        iter([buffer.getvalue()]),
        media_type="text/csv; charset=utf-8",
        headers={"Content-Disposition": 'attachment; filename="call_logs.csv"'},
    )


@app.get("/api/stats")
def get_stats(_: str = Depends(require_admin)):
    with get_db() as conn:
        summary = conn.execute(
            """
            SELECT
                COUNT(*) AS total_calls,
                SUM(CASE WHEN direction = 'incoming' THEN 1 ELSE 0 END) AS incoming_calls,
                SUM(CASE WHEN direction = 'outgoing' THEN 1 ELSE 0 END) AS outgoing_calls,
                SUM(CASE WHEN direction = 'missed' THEN 1 ELSE 0 END) AS missed_calls,
                SUM(CASE WHEN direction = 'rejected' THEN 1 ELSE 0 END) AS rejected_calls,
                COALESCE(SUM(duration_seconds), 0) AS total_duration_seconds
            FROM call_logs
            """
        ).fetchone()

        device_counts = conn.execute(
            """
            SELECT
                COUNT(*) AS total_devices,
                SUM(CASE WHEN revoked_at IS NULL AND sync_status = 'active' THEN 1 ELSE 0 END) AS active_devices,
                SUM(CASE WHEN revoked_at IS NULL AND sync_status = 'paused' THEN 1 ELSE 0 END) AS paused_devices
            FROM devices
            """
        ).fetchone()

        per_device = conn.execute(
            """
            SELECT
                d.id,
                d.name,
                d.sync_status,
                d.revoked_at,
                COUNT(c.id) AS call_count,
                COALESCE(SUM(c.duration_seconds), 0) AS total_duration_seconds
            FROM devices d
            LEFT JOIN call_logs c ON c.device_id = d.id
            WHERE d.revoked_at IS NULL
            GROUP BY d.id
            ORDER BY call_count DESC, d.id DESC
            LIMIT 8
            """
        ).fetchall()

    return {
        "total_calls": summary["total_calls"] or 0,
        "incoming_calls": summary["incoming_calls"] or 0,
        "outgoing_calls": summary["outgoing_calls"] or 0,
        "missed_calls": summary["missed_calls"] or 0,
        "rejected_calls": summary["rejected_calls"] or 0,
        "total_duration_seconds": summary["total_duration_seconds"] or 0,
        "total_devices": device_counts["total_devices"] or 0,
        "active_devices": device_counts["active_devices"] or 0,
        "paused_devices": device_counts["paused_devices"] or 0,
        "per_device": [dict(r) for r in per_device],
    }


# ---------------------------------------------------------------------------
# Seed Demo Endpoint (explicitly invoked by user from dashboard when empty)
# ---------------------------------------------------------------------------

@app.post("/api/admin/seed-demo")
def seed_demo_data(_: str = Depends(require_admin)):
    """Adds sample consented devices & calls so the user can explore the UI."""
    now = utc_now()
    with get_db() as conn:
        existing_count = conn.execute("SELECT COUNT(*) AS cnt FROM devices").fetchone()["cnt"]
        if existing_count > 0:
            return {"seeded": False, "message": "توجد أجهزة مسجلة بالفعل."}

        demo_devices = [
            ("هاتف المبيعات — أحمد", "Samsung Galaxy A55", "Android 15", "active"),
            ("هاتف الدعم الفني — سارة", "Pixel 8", "Android 15", "active"),
            ("هاتف المتابعة — عمر", "Xiaomi Redmi Note 13", "Android 14", "paused"),
        ]
        device_ids = []
        for idx, (name, model, version, status) in enumerate(demo_devices):
            ts = (now - timedelta(days=5 - idx)).isoformat(timespec="seconds")
            last_seen = (now - timedelta(minutes=3 + idx * 18)).isoformat(timespec="seconds")
            tok_hash = hash_secret(secrets.token_urlsafe(32))
            cur = conn.execute(
                """
                INSERT INTO devices (
                    name, model, android_version, token_hash,
                    consent_accepted, consent_at, sync_status, paired_at, last_seen_at
                )
                VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?)
                """,
                (name, model, version, tok_hash, ts, status, ts, last_seen),
            )
            device_ids.append(cur.lastrowid)

        sample_calls = [
            (0, "+201001234567", "شركة النيل للتوريدات", "incoming", 245, 4),
            (0, "+201223344556", "محمود عبد الرحمن", "outgoing", 180, 19),
            (1, "+201119876543", None, "missed", 0, 32),
            (0, "+201554433221", "عميل - طلب رقم 482", "incoming", 412, 58),
            (1, "+201065544332", "مريم حسن", "outgoing", 95, 76),
            (2, "+201200998877", "كريم فؤاد", "rejected", 0, 110),
            (1, "+201099887766", "مكتب الدلتا للاستشارات", "incoming", 320, 165),
            (0, "+201144556677", None, "missed", 0, 210),
            (2, "+201288776655", "يوسف السيد", "outgoing", 154, 290),
            (0, "+201011223344", "أ. نادية الشريف", "incoming", 610, 420),
            (1, "+201501239876", "عميل جديد - الإسكندرية", "outgoing", 275, 515),
            (0, "+201009988112", "طارق منصور", "incoming", 128, 690),
        ]
        for idx, (d_idx, phone, contact, direction, dur, mins_ago) in enumerate(sample_calls, start=1):
            started = (now - timedelta(minutes=mins_ago)).isoformat(timespec="seconds")
            synced = (now - timedelta(minutes=max(0, mins_ago - 1))).isoformat(timespec="seconds")
            conn.execute(
                """
                INSERT OR IGNORE INTO call_logs (
                    device_id, external_id, phone_number, contact_name,
                    direction, duration_seconds, started_at, synced_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (device_ids[d_idx], f"demo-{idx}", phone, contact, direction, dur, started, synced),
            )

    return {"seeded": True, "devices": len(demo_devices), "calls": len(sample_calls)}


# ---------------------------------------------------------------------------
# Static Frontend
# ---------------------------------------------------------------------------

if STATIC_DIR.exists():
    app.mount("/static", StaticFiles(directory=str(STATIC_DIR)), name="static")


@app.get("/")
def serve_index():
    index_path = STATIC_DIR / "index.html"
    if not index_path.exists():
        return {"message": "CallSync API is running. Static dashboard not found."}
    return FileResponse(str(index_path))
