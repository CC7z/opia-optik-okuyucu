"""SQLite persistence layer for Opia OMR responses, pending scans, and pending Google Forms imports."""

from __future__ import annotations

import hashlib
import json
import sqlite3
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from backend.quality import DECLINED_CONSENT, analyze_response_quality, is_consent_declined
from backend.schema import (
    ALL_QUESTION_IDS,
    compute_pedagogic_mean,
    compute_sus_score,
    sanitize_answers,
)

BASE_DIR = Path(__file__).resolve().parent.parent
DATA_DIR = BASE_DIR / "data"
DB_PATH = DATA_DIR / "opia_omr.db"


def _now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def compute_row_hash(answers: Dict[str, Any], external_timestamp: str = "") -> str:
    payload = {
        "ts": (external_timestamp or "").strip(),
        "a": {k: answers.get(k) for k in ALL_QUESTION_IDS},
    }
    raw = json.dumps(payload, ensure_ascii=False, sort_keys=True)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:32]


def get_connection(db_path: Optional[Path] = None) -> sqlite3.Connection:
    path = db_path or DB_PATH
    path.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(str(path), check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    return conn


def init_db(db_path: Optional[Path] = None) -> None:
    conn = get_connection(db_path)
    try:
        conn.executescript(
            """
            CREATE TABLE IF NOT EXISTS responses (
                id TEXT PRIMARY KEY,
                source TEXT NOT NULL,
                source_file TEXT,
                batch_name TEXT,
                external_timestamp TEXT,
                row_hash TEXT,
                scan_id TEXT,
                warped_image TEXT,
                answers_json TEXT NOT NULL,
                meta_json TEXT,
                sus_score REAL,
                pedagogic_mean REAL,
                consent TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            );
            CREATE INDEX IF NOT EXISTS idx_responses_source ON responses(source);
            CREATE INDEX IF NOT EXISTS idx_responses_hash ON responses(row_hash);
            CREATE INDEX IF NOT EXISTS idx_responses_consent ON responses(consent);

            CREATE TABLE IF NOT EXISTS pending_scans (
                scan_id TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                created_at TEXT NOT NULL
            );

            CREATE TABLE IF NOT EXISTS pending_imports (
                import_token TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                created_at TEXT NOT NULL
            );
            """
        )
        # Automatically remove any declined-consent rows ('Hayır, katılmak istemiyorum.')
        conn.execute("DELETE FROM responses WHERE consent = ?", (DECLINED_CONSENT,))
        conn.commit()
    finally:
        conn.close()


def _row_to_dict(row: sqlite3.Row) -> Dict[str, Any]:
    answers = json.loads(row["answers_json"])
    return {
        "id": row["id"],
        "source": row["source"],
        "source_file": row["source_file"],
        "batch_name": row["batch_name"],
        "external_timestamp": row["external_timestamp"],
        "row_hash": row["row_hash"],
        "scan_id": row["scan_id"],
        "warped_image": row["warped_image"],
        "answers": answers,
        "meta": json.loads(row["meta_json"]) if row["meta_json"] else {},
        "sus_score": row["sus_score"],
        "pedagogic_mean": row["pedagogic_mean"],
        "consent": row["consent"],
        "quality": analyze_response_quality(answers),
        "created_at": row["created_at"],
        "updated_at": row["updated_at"],
    }


def save_pending_scan(scan_result: Dict[str, Any], db_path: Optional[Path] = None) -> None:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        conn.execute(
            "INSERT OR REPLACE INTO pending_scans (scan_id, payload_json, created_at) VALUES (?, ?, ?)",
            (scan_result["scan_id"], json.dumps(scan_result, ensure_ascii=False), _now_iso()),
        )
        conn.commit()
    finally:
        conn.close()


def get_pending_scan(scan_id: str, db_path: Optional[Path] = None) -> Optional[Dict[str, Any]]:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        row = conn.execute("SELECT payload_json FROM pending_scans WHERE scan_id = ?", (scan_id,)).fetchone()
        return json.loads(row["payload_json"]) if row else None
    finally:
        conn.close()


def save_pending_import(token: str, payload: Dict[str, Any], db_path: Optional[Path] = None) -> None:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        conn.execute(
            "INSERT OR REPLACE INTO pending_imports (import_token, payload_json, created_at) VALUES (?, ?, ?)",
            (token, json.dumps(payload, ensure_ascii=False), _now_iso()),
        )
        conn.commit()
    finally:
        conn.close()


def get_pending_import(token: str, db_path: Optional[Path] = None) -> Optional[Dict[str, Any]]:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        row = conn.execute(
            "SELECT payload_json FROM pending_imports WHERE import_token = ?", (token,)
        ).fetchone()
        return json.loads(row["payload_json"]) if row else None
    finally:
        conn.close()


def delete_pending_import(token: str, db_path: Optional[Path] = None) -> None:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        conn.execute("DELETE FROM pending_imports WHERE import_token = ?", (token,))
        conn.commit()
    finally:
        conn.close()


def get_existing_hashes(db_path: Optional[Path] = None) -> set[str]:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        rows = conn.execute("SELECT row_hash FROM responses WHERE row_hash IS NOT NULL").fetchall()
        return {r["row_hash"] for r in rows}
    finally:
        conn.close()


def create_response(
    source: str,
    answers: Dict[str, Any],
    source_file: str = "",
    batch_name: str = "",
    external_timestamp: str = "",
    scan_id: Optional[str] = None,
    warped_image: Optional[str] = None,
    meta: Optional[Dict[str, Any]] = None,
    db_path: Optional[Path] = None,
) -> Optional[Dict[str, Any]]:
    init_db(db_path)
    cleaned = sanitize_answers(answers)
    if is_consent_declined(cleaned):
        return None
    sus = compute_sus_score(cleaned)
    ped = compute_pedagogic_mean(cleaned)
    consent = cleaned.get("q1") or "Belirtilmedi"
    r_hash = compute_row_hash(cleaned, external_timestamp)
    rid = uuid.uuid4().hex
    now = _now_iso()

    conn = get_connection(db_path)
    try:
        conn.execute(
            """
            INSERT INTO responses (
                id, source, source_file, batch_name, external_timestamp, row_hash,
                scan_id, warped_image, answers_json, meta_json, sus_score, pedagogic_mean,
                consent, created_at, updated_at
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                rid,
                source,
                source_file,
                batch_name,
                external_timestamp,
                r_hash,
                scan_id,
                warped_image,
                json.dumps(cleaned, ensure_ascii=False),
                json.dumps(meta or {}, ensure_ascii=False),
                sus,
                ped,
                consent,
                now,
                now,
            ),
        )
        conn.commit()
        row = conn.execute("SELECT * FROM responses WHERE id = ?", (rid,)).fetchone()
        return _row_to_dict(row)
    finally:
        conn.close()


def bulk_create_responses(items: List[Dict[str, Any]], db_path: Optional[Path] = None) -> List[Dict[str, Any]]:
    init_db(db_path)
    now = _now_iso()
    inserted_ids: List[str] = []
    conn = get_connection(db_path)
    try:
        for item in items:
            cleaned = sanitize_answers(item["answers"])
            if is_consent_declined(cleaned):
                continue
            sus = compute_sus_score(cleaned)
            ped = compute_pedagogic_mean(cleaned)
            consent = cleaned.get("q1") or "Belirtilmedi"
            ext_ts = item.get("external_timestamp", "") or ""
            r_hash = item.get("row_hash") or compute_row_hash(cleaned, ext_ts)
            rid = uuid.uuid4().hex
            conn.execute(
                """
                INSERT INTO responses (
                    id, source, source_file, batch_name, external_timestamp, row_hash,
                    scan_id, warped_image, answers_json, meta_json, sus_score, pedagogic_mean,
                    consent, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    rid,
                    item.get("source", "manuel"),
                    item.get("source_file", ""),
                    item.get("batch_name", ""),
                    ext_ts,
                    r_hash,
                    item.get("scan_id"),
                    item.get("warped_image"),
                    json.dumps(cleaned, ensure_ascii=False),
                    json.dumps(item.get("meta") or {}, ensure_ascii=False),
                    sus,
                    ped,
                    consent,
                    now,
                    now,
                ),
            )
            inserted_ids.append(rid)
        conn.commit()
        if not inserted_ids:
            return []
        placeholders = ",".join("?" for _ in inserted_ids)
        rows = conn.execute(f"SELECT * FROM responses WHERE id IN ({placeholders})", inserted_ids).fetchall()
        return [_row_to_dict(r) for r in rows]
    finally:
        conn.close()


def _matches_filters(
    rec: Dict[str, Any],
    source: str = "all",
    consent: str = "all",
    q2: str = "",
    q3: str = "",
    q4: str = "",
    search: str = "",
    quality: str = "all",
) -> bool:
    if source and source != "all":
        if source == "optik":
            if rec["source"] not in ("optik_tarama", "optik_fotograf"):
                return False
        elif rec["source"] != source:
            return False

    if consent == "approved_only" and rec["consent"] != "Evet, onaylıyorum.":
        return False
    elif consent == "declined_only" and rec["consent"] != DECLINED_CONSENT:
        return False

    q_flag = (rec.get("quality") or {}).get("flag", "clean")
    if quality == "exclude_random" and q_flag == "random":
        return False
    elif quality == "clean_only" and q_flag != "clean":
        return False
    elif quality == "flagged_only" and q_flag == "clean":
        return False
    elif quality == "random_only" and q_flag != "random":
        return False

    ans = rec["answers"]
    if q2 and q2 != "all" and ans.get("q2") != q2:
        return False
    if q3 and q3 != "all" and ans.get("q3") != q3:
        return False
    if q4 and q4 != "all" and ans.get("q4") != q4:
        return False

    if search:
        s_low = search.lower()
        hay = " ".join(
            [
                rec.get("source_file") or "",
                rec.get("batch_name") or "",
                rec.get("source") or "",
                str(ans.get("q2") or ""),
                str(ans.get("q3") or ""),
                str(ans.get("q4") or ""),
                " ".join(ans.get("q5") or []),
                str((rec.get("quality") or {}).get("label") or ""),
            ]
        ).lower()
        if s_low not in hay:
            return False

    return True


def list_responses(
    source: str = "all",
    consent: str = "all",
    q2: str = "",
    q3: str = "",
    q4: str = "",
    search: str = "",
    quality: str = "all",
    db_path: Optional[Path] = None,
) -> List[Dict[str, Any]]:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        rows = conn.execute("SELECT * FROM responses ORDER BY created_at DESC").fetchall()
        items = [_row_to_dict(r) for r in rows]
        return [
            r
            for r in items
            if _matches_filters(
                r, source=source, consent=consent, q2=q2, q3=q3, q4=q4, search=search, quality=quality
            )
        ]
    finally:
        conn.close()


def get_response(response_id: str, db_path: Optional[Path] = None) -> Optional[Dict[str, Any]]:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        row = conn.execute("SELECT * FROM responses WHERE id = ?", (response_id,)).fetchone()
        return _row_to_dict(row) if row else None
    finally:
        conn.close()


def update_response(
    response_id: str,
    answers: Dict[str, Any],
    batch_name: Optional[str] = None,
    db_path: Optional[Path] = None,
) -> Optional[Dict[str, Any]]:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        row = conn.execute("SELECT * FROM responses WHERE id = ?", (response_id,)).fetchone()
        if not row:
            return None
        cleaned = sanitize_answers(answers)
        if is_consent_declined(cleaned):
            conn.execute("DELETE FROM responses WHERE id = ?", (response_id,))
            conn.commit()
            return {"id": response_id, "deleted": True, "reason": "consent_declined"}
        sus = compute_sus_score(cleaned)
        ped = compute_pedagogic_mean(cleaned)
        consent = cleaned.get("q1") or "Belirtilmedi"
        r_hash = compute_row_hash(cleaned, row["external_timestamp"] or "")
        new_batch = batch_name if batch_name is not None else row["batch_name"]
        now = _now_iso()
        conn.execute(
            """
            UPDATE responses
            SET answers_json = ?, sus_score = ?, pedagogic_mean = ?, consent = ?,
                row_hash = ?, batch_name = ?, updated_at = ?
            WHERE id = ?
            """,
            (json.dumps(cleaned, ensure_ascii=False), sus, ped, consent, r_hash, new_batch, now, response_id),
        )
        conn.commit()
        updated = conn.execute("SELECT * FROM responses WHERE id = ?", (response_id,)).fetchone()
        return _row_to_dict(updated)
    finally:
        conn.close()


def delete_response(response_id: str, db_path: Optional[Path] = None) -> bool:
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        cur = conn.execute("DELETE FROM responses WHERE id = ?", (response_id,))
        conn.commit()
        return cur.rowcount > 0
    finally:
        conn.close()


def bulk_delete_responses(ids: List[str], db_path: Optional[Path] = None) -> int:
    if not ids:
        return 0
    init_db(db_path)
    conn = get_connection(db_path)
    try:
        placeholders = ",".join("?" for _ in ids)
        cur = conn.execute(f"DELETE FROM responses WHERE id IN ({placeholders})", ids)
        conn.commit()
        return cur.rowcount
    finally:
        conn.close()
