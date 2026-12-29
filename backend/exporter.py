"""Multi-sheet Excel (.xlsx), UTF-8-BOM CSV, and JSON exporter for Opia survey data."""

from __future__ import annotations

import csv
import io
import json
from typing import Any, Dict, List

import openpyxl
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter

from backend.schema import ALL_QUESTION_IDS, QUESTION_MAP, QUESTIONS
from backend.stats import compute_stats

_HEADER_FILL = PatternFill(start_color="0F6B75", end_color="0F6B75", fill_type="solid")
_HEADER_FONT = Font(color="FFFFFF", bold=True, size=10)
_SECTION_FILL = PatternFill(start_color="E6F0F1", end_color="E6F0F1", fill_type="solid")
_SECTION_FONT = Font(color="0F4E56", bold=True, size=10)


def _style_header_row(ws, row_idx: int, col_count: int) -> None:
    for c in range(1, col_count + 1):
        cell = ws.cell(row=row_idx, column=c)
        cell.fill = _HEADER_FILL
        cell.font = _HEADER_FONT
        cell.alignment = Alignment(horizontal="center", vertical="center", wrap_text=True)


def _autofit(ws, max_width: int = 44) -> None:
    for col in ws.columns:
        max_len = 0
        col_letter = get_column_letter(col[0].column)
        for cell in col:
            val = cell.value
            if val is not None:
                length = len(str(val).split("\n")[0])
                if length > max_len:
                    max_len = length
        ws.column_dimensions[col_letter].width = min(max_width, max(10, max_len + 3))


def export_xlsx_bytes(responses: List[Dict[str, Any]]) -> bytes:
    stats = compute_stats(responses)
    wb = openpyxl.Workbook()

    # 1) Ham Yanıtlar
    ws_raw = wb.active
    ws_raw.title = "Ham Yanıtlar"
    raw_headers = ["Kayıt ID", "Kaynak", "Kaynak Dosya", "Grup / Parti", "Oluşturulma Tarihi", "Kısım 2 Ort.", "SUS Skoru (0-100)"]
    for q in QUESTIONS:
        raw_headers.append(f"{q['id'].upper()} - {q.get('short_label', q['id'])}")
    ws_raw.append(raw_headers)
    _style_header_row(ws_raw, 1, len(raw_headers))
    ws_raw.freeze_panes = "A2"

    for r in responses:
        ans = r["answers"]
        row = [
            r["id"][:8],
            r["source"],
            r.get("source_file") or "",
            r.get("batch_name") or "",
            (r.get("created_at") or "")[:19].replace("T", " "),
            r.get("pedagogic_mean"),
            r.get("sus_score"),
        ]
        for qid in ALL_QUESTION_IDS:
            val = ans.get(qid)
            if isinstance(val, list):
                row.append(", ".join(str(x) for x in val))
            else:
                row.append(val)
        ws_raw.append(row)
    _autofit(ws_raw, 34)

    # 2) Özet & Güvenilirlik
    ws_sum = wb.create_sheet("Özet & Güvenilirlik")
    ov = stats["overview"]
    ws_sum.append(["Gösterge", "Değer"])
    _style_header_row(ws_sum, 1, 2)
    summary_rows = [
        ("Toplam Yanıt Sayısı (N)", ov["total_responses"]),
        ("Optik Okuyucu (Toplam)", ov["optik_total"]),
        ("  - Taranmış Kağıt", ov["source_counts"]["optik_tarama"]),
        ("  - Kamera Fotoğrafı", ov["source_counts"]["optik_fotograf"]),
        ("Google Forms İçe Aktarma", ov["source_counts"]["google_forms"]),
        ("Onam Onaylayan (Evet)", f"{ov['consent_yes']} ({ov['consent_pct']}%)"),
        ("Onam Reddeden (Hayır)", ov["consent_no"]),
        ("Kısım 2 Pedagojik Ortalama (1–5)", ov["pedagogic"]["mean"]),
        ("Kısım 2 Standart Sapma", ov["pedagogic"]["sd"]),
        ("Kısım 2 Medyan", ov["pedagogic"]["median"]),
        ("Kısım 2 Cronbach Alfa (α)", ov["pedagogic"]["cronbach_alpha"]),
        ("SUS Ortalama Skor (0–100)", ov["sus"]["mean"]),
        ("SUS Standart Sapma", ov["sus"]["sd"]),
        ("SUS Medyan", ov["sus"]["median"]),
        ("SUS Not / Derece (Bangor)", f"{ov['sus']['grade']} — {ov['sus']['adjective']}"),
        ("SUS Kabul Edilebilirlik", ov["sus"]["acceptability"]),
        ("SUS Cronbach Alfa (α, ters kodlu)", ov["sus"]["cronbach_alpha"]),
    ]
    for label, val in summary_rows:
        ws_sum.append([label, val if val is not None else "—"])
    ws_sum.append([])
    ws_sum.append(["Alt Boyut (Kısım 2)", "N", "Ortalama", "SS", "Medyan"])
    _style_header_row(ws_sum, ws_sum.max_row, 5)
    for d in stats["pedagogic"]["dimensions"]:
        ws_sum.append([f"{d['code']}. {d['title']}", d["n"], d["mean"], d["sd"], d["median"]])
    _autofit(ws_sum, 48)

    # 3) Demografik Dağılım
    ws_dem = wb.create_sheet("Demografik Dağılım")
    ws_dem.append(["Soru", "Seçenek", "Frekans (n)", "Yüzde (%)"])
    _style_header_row(ws_dem, 1, 4)
    for block in stats["demographics"]:
        ws_dem.append([f"Soru {block['number']}: {block['label']}", "", "", ""])
        for c in range(1, 5):
            ws_dem.cell(ws_dem.max_row, c).fill = _SECTION_FILL
            ws_dem.cell(ws_dem.max_row, c).font = _SECTION_FONT
        for it in block["items"]:
            ws_dem.append([block["short_label"], it["option"], it["count"], f"{it['pct']}%"])
    _autofit(ws_dem, 48)

    # 4) Kısım 2 Pedagojik
    ws_p = wb.create_sheet("Kısım 2 Pedagojik")
    p_headers = ["Madde", "Alt Boyut", "İfade", "N", "1", "2", "3", "4", "5", "Ort.", "SS", "Medyan", "Katılım (4+5) %"]
    ws_p.append(p_headers)
    _style_header_row(ws_p, 1, len(p_headers))
    for it in stats["pedagogic"]["items"]:
        ws_p.append([
            it["id"].upper(),
            it["dimension"],
            it["label"],
            it["n"],
            it["counts"][1],
            it["counts"][2],
            it["counts"][3],
            it["counts"][4],
            it["counts"][5],
            it["mean"],
            it["sd"],
            it["median"],
            f"{it['agree_pct']}%",
        ])
    _autofit(ws_p, 52)

    # 5) Kısım 3 SUS
    ws_s = wb.create_sheet("Kısım 3 SUS")
    s_headers = ["Madde", "Yön", "İfade", "N", "1", "2", "3", "4", "5", "Ort.", "SS", "Medyan", "4+5 %"]
    ws_s.append(s_headers)
    _style_header_row(ws_s, 1, len(s_headers))
    for it in stats["sus"]["items"]:
        ws_s.append([
            it["id"].upper(),
            "Olumlu (+)" if it["polarity"] == "positive" else "Olumsuz (−)",
            it["label"],
            it["n"],
            it["counts"][1],
            it["counts"][2],
            it["counts"][3],
            it["counts"][4],
            it["counts"][5],
            it["mean"],
            it["sd"],
            it["median"],
            f"{it['agree_pct']}%",
        ])
    _autofit(ws_s, 52)

    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


def export_csv_bytes(responses: List[Dict[str, Any]]) -> bytes:
    buf = io.StringIO()
    writer = csv.writer(buf)
    headers = ["id", "source", "source_file", "batch_name", "created_at", "pedagogic_mean", "sus_score"]
    headers += ALL_QUESTION_IDS
    writer.writerow(headers)
    for r in responses:
        ans = r["answers"]
        row = [
            r["id"],
            r["source"],
            r.get("source_file") or "",
            r.get("batch_name") or "",
            r.get("created_at") or "",
            r.get("pedagogic_mean"),
            r.get("sus_score"),
        ]
        for qid in ALL_QUESTION_IDS:
            v = ans.get(qid)
            row.append(", ".join(str(x) for x in v) if isinstance(v, list) else ("" if v is None else v))
        writer.writerow(row)
    return buf.getvalue().encode("utf-8-sig")


def export_json_bytes(responses: List[Dict[str, Any]]) -> bytes:
    stats = compute_stats(responses)
    payload = {
        "stats": stats,
        "responses": responses,
    }
    return json.dumps(payload, ensure_ascii=False, indent=2).encode("utf-8")
