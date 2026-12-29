"""Google Forms export importer (.csv, .tsv, .xlsx, .csv.zip) with Turkish encoding & fuzzy column auto-mapping."""

from __future__ import annotations

import csv
import io
import re
import uuid
import zipfile
from difflib import SequenceMatcher
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import openpyxl

from backend.db import (
    bulk_create_responses,
    compute_row_hash,
    delete_pending_import,
    get_existing_hashes,
    get_pending_import,
    save_pending_import,
)
from backend.quality import is_consent_declined
from backend.schema import ALL_QUESTION_IDS, QUESTION_MAP, QUESTIONS, tr_fold

_LIKERT_PHRASES = [
    ("kesinlikle katilmiyorum", 1),
    ("hic katilmiyorum", 1),
    ("kesinlikle katiliyorum", 5),
    ("tamamen katiliyorum", 5),
    ("katilmiyorum", 2),
    ("kararsizim", 3),
    ("notr", 3),
    ("katiliyorum", 4),
]

_STOPWORDS = {
    "ve", "veya", "ile", "bir", "bu", "icin", "gibi", "daha", "cok", "en",
    "mi", "mu", "ne", "ya", "da", "de", "in", "nin", "nun", "i", "a", "e",
}


def _tokens(text: str) -> set[str]:
    folded = tr_fold(text)
    cleaned = re.sub(r"[^a-z0-9\s]", " ", folded)
    return {t for t in cleaned.split() if len(t) > 1 and t not in _STOPWORDS}


def _extract_bracket_text(header: str) -> Tuple[str, str]:
    """Split Google Forms grid header like 'KISIM 2 [1. Opia...]' into (prefix, bracket_inner)."""
    m = re.search(r"\[(.*)\]\s*$", header)
    if m:
        return header[: m.start()].strip(), m.group(1).strip()
    return header.strip(), ""


def _decode_csv_bytes(raw: bytes) -> str:
    for enc in ("utf-8-sig", "utf-8", "cp1254", "iso-8859-9"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def _parse_tabular(filename: str, data: bytes) -> Tuple[List[str], List[List[str]]]:
    ext = Path(filename).suffix.lower()

    if ext == ".zip":
        with zipfile.ZipFile(io.BytesIO(data)) as zf:
            csv_names = [n for n in zf.namelist() if n.lower().endswith((".csv", ".tsv")) and not n.startswith("__MACOSX")]
            if not csv_names:
                raise ValueError("ZIP arşivinde CSV veya TSV dosyası bulunamadı.")
            inner_name = csv_names[0]
            data = zf.read(inner_name)
            ext = Path(inner_name).suffix.lower()

    if ext in (".xlsx", ".xlsm"):
        wb = openpyxl.load_workbook(io.BytesIO(data), data_only=True, read_only=True)
        ws = wb.active
        all_rows: List[List[str]] = []
        for row in ws.iter_rows(values_only=True):
            vals = ["" if v is None else str(v).strip() for v in row]
            if any(vals):
                all_rows.append(vals)
        wb.close()
        if not all_rows:
            raise ValueError("Excel dosyası boş görünüyor.")
        headers = all_rows[0]
        return headers, all_rows[1:]

    # CSV / TSV
    text = _decode_csv_bytes(data)
    if not text.strip():
        raise ValueError("Dosya boş görünüyor.")
    sample = text[:4096]
    if ext == ".tsv":
        delim = "\t"
    else:
        try:
            dialect = csv.Sniffer().sniff(sample, delimiters=",;\t")
            delim = dialect.delimiter
        except csv.Error:
            delim = ";" if sample.count(";") > sample.count(",") else ","

    reader = csv.reader(io.StringIO(text), delimiter=delim)
    rows = [r for r in reader if any(cell.strip() for cell in r)]
    if not rows:
        raise ValueError("CSV dosyasında veri satırı bulunamadı.")
    headers = [h.strip() for h in rows[0]]
    body = []
    n_cols = len(headers)
    for r in rows[1:]:
        padded = [c.strip() for c in r[:n_cols]] + [""] * max(0, n_cols - len(r))
        body.append(padded)
    return headers, body


def _match_header_to_target(header: str) -> Tuple[Optional[str], int]:
    """Return (target_id or 'timestamp' or None, confidence 0..100)."""
    hf = tr_fold(header)
    if any(k in hf for k in ("zaman damgasi", "timestamp", "tarih", "gonderim zamani")):
        if len(hf) < 35:
            return "timestamp", 98

    # Direct ID match (e.g., "q1", "p3", "s10")
    raw_id = hf.strip()
    if raw_id in QUESTION_MAP:
        return raw_id, 100

    prefix, inner = _extract_bracket_text(header)
    search_text = inner if inner else header
    sf = tr_fold(search_text)
    pf = tr_fold(prefix)
    stoks = _tokens(search_text)

    # Hint section from prefix or bracket header for Likert disambiguation (e.g., item 1 in KISIM 2 vs KISIM 3)
    sec_hint: Optional[int] = None
    if any(w in pf or w in hf for w in ("kisim 3", "sus", "kullanilabilirlik", "sistem kullanilabilirlik")):
        sec_hint = 3
    elif any(w in pf or w in hf for w in ("kisim 2", "pedagojik", "arayuz", "degerlendirme")):
        sec_hint = 2
    elif any(w in pf or w in hf for w in ("kisim 1", "demografik", "onam")):
        sec_hint = 1

    # Check direct short-code prefix inside header like "P1:" or "S4 -" or "Q2."
    m_code = re.match(r"^(q[1-5]|p(?:1[0-2]|[1-9])|s(?:10|[1-9]))\b", sf)
    if m_code and m_code.group(1) in QUESTION_MAP:
        return m_code.group(1), 98

    best_qid: Optional[str] = None
    best_score = 0.0

    for q in QUESTIONS:
        qid = q["id"]
        qf = tr_fold(q["label"])
        qtoks = _tokens(q["label"])
        qshort = tr_fold(q.get("short_label", ""))

        # Exact or strong substring match
        if sf == qf or (len(sf) >= 18 and (sf in qf or qf in sf)):
            sc = 0.96
        else:
            seq = SequenceMatcher(None, sf, qf).ratio()
            overlap = len(stoks & qtoks) / max(1, len(stoks | qtoks))
            recall = len(stoks & qtoks) / max(1, min(len(stoks), len(qtoks))) if stoks else 0.0
            sc = 0.42 * seq + 0.35 * overlap + 0.23 * recall
            # Short-label bonus for demographic columns ("Kurum Türü", "Sınıf", "Ders Modülü")
            if qshort and qshort in sf:
                sc = max(sc, 0.85)

        # Boost if section hint agrees
        if sec_hint is not None:
            if q["section"] == sec_hint:
                sc += 0.14
            else:
                sc -= 0.08

        # Special disambiguation between p12 and s1 (both mention "tekrar/sık sık kullanmak isterim")
        if qid == "p12" and ("odev" in sf or "ders calisirken" in sf or "tekrar" in sf):
            sc += 0.18
        if qid == "s1" and ("sik sik" in sf or "bireysel calisma" in sf):
            sc += 0.18

        if sc > best_score:
            best_score = sc
            best_qid = qid

    conf = int(round(max(0.0, min(1.0, best_score)) * 100))
    if conf < 42:
        return None, conf
    return best_qid, min(100, conf)


def auto_map_columns(headers: List[str]) -> Tuple[Dict[str, str], List[Dict[str, Any]]]:
    """Return (col_index_str -> target_id, detailed_column_meta_list)."""
    candidates: List[Tuple[int, int, str, int]] = []  # (neg_conf, col_idx, target, conf)
    details: List[Dict[str, Any]] = []

    for idx, h in enumerate(headers):
        target, conf = _match_header_to_target(h)
        if target is not None:
            candidates.append((-conf, idx, target, conf))
        details.append({"index": idx, "header": h, "suggested": target, "confidence": conf})

    # Greedy 1-to-1 assignment preferring highest confidence
    candidates.sort()
    used_targets: set[str] = set()
    assigned: Dict[str, str] = {}
    for _, idx, target, conf in candidates:
        if target in used_targets:
            continue
        used_targets.add(target)
        assigned[str(idx)] = target

    for d in details:
        d["mapped_to"] = assigned.get(str(d["index"]), "")
    return assigned, details


def _normalize_likert_value(val: str) -> Optional[int]:
    if not val:
        return None
    s = val.strip()
    if s in {"1", "2", "3", "4", "5"}:
        return int(s)
    # Handle "5 - Kesinlikle Katılıyorum" or "4.0" or "4 (Katılıyorum)"
    m_num = re.match(r"^([1-5])(?:[.,]0+)?(?:\s*[-:.)(\s]|$)", s)
    if m_num:
        return int(m_num.group(1))
    sf = tr_fold(s)
    for phrase, score in _LIKERT_PHRASES:
        if phrase in sf:
            return score
    return None


def _normalize_single_option(val: str, options: List[str], qid: str) -> Optional[str]:
    if not val:
        return None
    s = val.strip()
    if s in options:
        return s
    sf = tr_fold(s)
    # Specific ergonomic rules for Turkish Google Forms answers
    if qid == "q1":
        if sf.startswith("evet") or "onayliyorum" in sf:
            return "Evet, onaylıyorum."
        if sf.startswith("hayir") or "istemiyorum" in sf:
            return "Hayır, katılmak istemiyorum."
    if qid == "q3":
        if "mezun" in sf:
            return "Mezun (Özel Öğretim Kursu)"
        m = re.search(r"\b(5|6|7|8|9|10|11|12)\b", sf)
        if m:
            return f"{m.group(1)}."
    if qid == "q4":
        if "matematik" in sf or "geometri" in sf:
            return "Matematik / Geometri"

    # Fuzzy match against canonical options
    best_opt = None
    best_r = 0.0
    for opt in options:
        of = tr_fold(opt)
        if sf == of or (len(sf) >= 4 and (sf in of or of in sf)):
            return opt
        r = SequenceMatcher(None, sf, of).ratio()
        if r > best_r:
            best_r = r
            best_opt = opt
    return best_opt if best_r >= 0.62 else None


def _normalize_multi_q5(val: str, options: List[str]) -> List[str]:
    if not val:
        return []
    # Preserve "EBA / OGM Materyal" by splitting on comma or semicolon ONLY
    parts = [p.strip() for p in re.split(r"[,;\n]+", val) if p.strip()]
    selected: List[str] = []
    for part in parts:
        pf = tr_fold(part)
        matched = None
        for opt in options:
            of = tr_fold(opt)
            if pf == of or (len(pf) >= 3 and pf in of) or (len(of) >= 4 and of in pf):
                matched = opt
                break
        if matched is None:
            if "eba" in pf or "ogm" in pf:
                matched = "EBA / OGM Materyal"
            elif "kullanmadim" in pf or "hicbiri" in pf or "yok" == pf:
                matched = "Daha önce kullanmadım"
            elif "phet" in pf:
                matched = "PhET"
            elif "geogebra" in pf:
                matched = "GeoGebra"
            elif "desmos" in pf:
                matched = "Desmos"
        if matched and matched not in selected:
            selected.append(matched)
    return selected


def parse_rows_with_mapping(
    rows: List[List[str]],
    mapping: Dict[str, str],
) -> List[Tuple[str, Dict[str, Any]]]:
    """Parse raw string rows into list of (external_timestamp, answers_dict)."""
    parsed: List[Tuple[str, Dict[str, Any]]] = []
    for row in rows:
        ext_ts = ""
        ans: Dict[str, Any] = {q["id"]: ([] if q["type"] == "multi" else None) for q in QUESTIONS}
        for col_idx_str, target in mapping.items():
            if not target:
                continue
            try:
                ci = int(col_idx_str)
            except ValueError:
                continue
            if ci < 0 or ci >= len(row):
                continue
            raw_val = row[ci]
            if target == "timestamp":
                ext_ts = raw_val
            elif target in QUESTION_MAP:
                q = QUESTION_MAP[target]
                if q["type"] == "likert":
                    ans[target] = _normalize_likert_value(raw_val)
                elif q["type"] == "multi":
                    ans[target] = _normalize_multi_q5(raw_val, q["options"])
                else:
                    ans[target] = _normalize_single_option(raw_val, q["options"], target)
        parsed.append((ext_ts, ans))
    return parsed


def preview_google_forms(filename: str, data: bytes) -> Dict[str, Any]:
    headers, body = _parse_tabular(filename, data)
    mapping, col_details = auto_map_columns(headers)
    # Attach sample values to column details
    for d in col_details:
        ci = d["index"]
        samples = [r[ci] for r in body[:8] if ci < len(r) and r[ci]]
        d["samples"] = samples[:3]

    parsed = parse_rows_with_mapping(body, mapping)
    existing = get_existing_hashes()
    dup_count = 0
    valid_count = 0
    declined_count = 0
    for ext_ts, ans in parsed:
        if is_consent_declined(ans):
            declined_count += 1
            continue
        r_hash = compute_row_hash(ans, ext_ts)
        if r_hash in existing:
            dup_count += 1
        if any(v not in (None, [], "") for v in ans.values()):
            valid_count += 1

    mapped_questions = {v for v in mapping.values() if v in QUESTION_MAP}
    missing_questions = [qid for qid in ALL_QUESTION_IDS if qid not in mapped_questions]

    token = uuid.uuid4().hex[:20]
    save_pending_import(
        token,
        {
            "filename": filename,
            "headers": headers,
            "rows": body,
        },
    )

    preview_rows = [
        {
            "external_timestamp": ts,
            "answers": ans,
            "is_duplicate": compute_row_hash(ans, ts) in existing,
            "is_declined": is_consent_declined(ans),
        }
        for ts, ans in parsed[:5]
    ]

    return {
        "import_token": token,
        "filename": filename,
        "total_rows": len(body),
        "valid_rows": valid_count,
        "duplicate_count": dup_count,
        "declined_count": declined_count,
        "columns": col_details,
        "column_mapping": mapping,
        "mapped_question_count": len(mapped_questions),
        "missing_questions": missing_questions,
        "preview_rows": preview_rows,
    }


def commit_google_forms(
    import_token: str,
    column_mapping: Dict[str, str],
    skip_duplicates: bool = True,
    batch_name: str = "",
) -> Dict[str, Any]:
    pending = get_pending_import(import_token)
    if pending is None:
        raise ValueError("İçe aktarma oturumu bulunamadı veya süresi doldu. Dosyayı yeniden yükleyin.")

    parsed = parse_rows_with_mapping(pending["rows"], column_mapping)
    existing = get_existing_hashes() if skip_duplicates else set()
    to_insert: List[Dict[str, Any]] = []
    skipped_dup = 0
    skipped_empty = 0
    skipped_declined = 0

    for ext_ts, ans in parsed:
        if not any(v not in (None, [], "") for v in ans.values()):
            skipped_empty += 1
            continue
        if is_consent_declined(ans):
            skipped_declined += 1
            continue
        r_hash = compute_row_hash(ans, ext_ts)
        if skip_duplicates and r_hash in existing:
            skipped_dup += 1
            continue
        existing.add(r_hash)
        to_insert.append(
            {
                "source": "google_forms",
                "source_file": pending["filename"],
                "batch_name": batch_name or pending["filename"],
                "external_timestamp": ext_ts,
                "row_hash": r_hash,
                "answers": ans,
                "meta": {"imported_from": pending["filename"]},
            }
        )

    inserted = bulk_create_responses(to_insert)
    delete_pending_import(import_token)
    return {
        "inserted_count": len(inserted),
        "skipped_duplicates": skipped_dup,
        "skipped_empty": skipped_empty,
        "skipped_declined": skipped_declined,
        "total_processed": len(parsed),
    }


def generate_sample_gforms_csv() -> bytes:
    """Return a realistic 12-row Turkish Google Forms CSV export (UTF-8-BOM) matching all 27 Opia questions."""
    headers = ["Zaman damgası"]
    for q in QUESTIONS:
        if q["section"] == 1:
            headers.append(q["label"])
        elif q["section"] == 2:
            headers.append(f"KISIM 2: Karşılaştırmalı Pedagojik Değerlendirme [{q['number']}. {q['label']}]")
        else:
            headers.append(f"KISIM 3: Sistem Kullanılabilirlik Ölçeği (SUS) [{q['number']}. {q['label']}]")

    sample_rows = [
        ("2026/12/20 10:12:04 ÖÖ GMT+3", "Evet, onaylıyorum.", "Devlet Fen Lisesi", "10.", "Fizik", "PhET, GeoGebra",
         [5, 4, 5, 5, 4, 5, 5, 5, 4, 5, 5, 5], [5, 1, 5, 2, 5, 1, 5, 1, 5, 2]),
        ("2026/12/20 10:15:33 ÖÖ GMT+3", "Evet, onaylıyorum.", "Devlet Fen Lisesi", "11.", "Kimya", "GeoGebra, EBA / OGM Materyal",
         [4, 4, 4, 5, 4, 4, 5, 4, 4, 5, 4, 4], [4, 2, 4, 2, 4, 2, 4, 2, 4, 2]),
        ("2026/12/20 10:21:08 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Lise", "9.", "Matematik / Geometri", "GeoGebra, Desmos",
         [5, 5, 5, 4, 5, 4, 4, 5, 4, 4, 5, 5], [5, 1, 4, 1, 5, 1, 5, 2, 4, 1]),
        ("2026/12/20 10:28:41 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Ortaokul", "7.", "Biyoloji", "EBA / OGM Materyal",
         [4, 3, 4, 4, 4, 3, 5, 4, 5, 5, 5, 4], [4, 2, 4, 3, 4, 2, 4, 2, 4, 3]),
        ("2026/12/20 10:34:19 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Öğretim Kursu", "Mezun (Özel Öğretim Kursu)", "Fizik", "Daha önce kullanmadım",
         [4, 4, 3, 5, 4, 4, 4, 4, 3, 4, 4, 4], [4, 2, 3, 2, 4, 2, 4, 2, 3, 2]),
        ("2026/12/20 10:42:55 ÖÖ GMT+3", "Evet, onaylıyorum.", "Devlet Fen Lisesi", "12.", "Kimya", "PhET, EBA / OGM Materyal",
         [5, 4, 4, 5, 5, 5, 5, 4, 4, 5, 5, 5], [5, 1, 5, 1, 5, 1, 5, 1, 5, 1]),
        ("2026/12/20 10:50:12 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Lise", "10.", "Biyoloji", "PhET",
         [3, 4, 3, 4, 3, 3, 4, 3, 5, 4, 4, 3], [3, 3, 3, 3, 4, 2, 4, 3, 3, 3]),
        ("2026/12/20 11:02:47 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Ortaokul", "8.", "Matematik / Geometri", "GeoGebra, Desmos, EBA / OGM Materyal",
         [5, 5, 5, 5, 4, 4, 4, 5, 4, 4, 5, 5], [5, 1, 5, 2, 4, 2, 5, 1, 4, 2]),
        ("2026/12/20 11:10:03 ÖÖ GMT+3", "Evet, onaylıyorum.", "Devlet Fen Lisesi", "9.", "Fizik", "PhET, GeoGebra, Desmos",
         [4, 4, 4, 5, 5, 4, 5, 4, 4, 5, 5, 4], [4, 2, 4, 1, 5, 2, 5, 2, 4, 1]),
        ("2026/12/20 11:18:22 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Öğretim Kursu", "12.", "Matematik / Geometri", "EBA / OGM Materyal",
         [4, 3, 4, 4, 4, 4, 4, 5, 3, 4, 4, 4], [4, 2, 4, 2, 4, 2, 4, 2, 4, 2]),
        ("2026/12/20 11:25:14 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Lise", "11.", "Kimya", "PhET, EBA / OGM Materyal",
         [4, 4, 5, 5, 4, 5, 5, 4, 4, 5, 4, 5], [4, 2, 4, 2, 4, 1, 4, 2, 4, 2]),
        ("2026/12/20 11:31:50 ÖÖ GMT+3", "Hayır, katılmak istemiyorum.", "Özel Ortaokul", "6.", "Biyoloji", "Daha önce kullanmadım",
         [3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3, 3], [3, 3, 3, 3, 3, 3, 3, 3, 3, 3]),
    ]

    text_map = {1: "1 - Kesinlikle Katılmıyorum", 2: "2 - Katılmıyorum", 3: "3 - Kararsızım", 4: "4 - Katılıyorum", 5: "5 - Kesinlikle Katılıyorum"}
    buf = io.StringIO()
    writer = csv.writer(buf)
    writer.writerow(headers)
    for i, (ts, q1, q2, q3, q4, q5, ped, sus) in enumerate(sample_rows):
        # Mix numeric and Turkish labeled Likert responses to showcase normalization
        if i % 3 == 0:
            ped_out = [text_map[v] for v in ped]
            sus_out = [str(v) for v in sus]
        else:
            ped_out = [str(v) for v in ped]
            sus_out = [text_map[v] for v in sus] if i % 2 == 0 else [str(v) for v in sus]
        writer.writerow([ts, q1, q2, q3, q4, q5, *ped_out, *sus_out])

    return buf.getvalue().encode("utf-8-sig")
