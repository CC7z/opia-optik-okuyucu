"""Multi-sheet Excel (.xlsx), UTF-8-BOM CSV, and JSON exporter for Opia survey data."""

from __future__ import annotations

import csv
import io
import json
from typing import Any, Dict, List

import openpyxl
from openpyxl.styles import Alignment, Font, PatternFill
from openpyxl.utils import get_column_letter

from backend.schema import ALL_QUESTION_IDS, QUESTIONS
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


def _autofit(ws, max_width: int = 46) -> None:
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


def export_xlsx_bytes(responses: List[Dict[str, Any]], quality_mode: str = "exclude_random") -> bytes:
    stats = compute_stats(responses, quality_mode=quality_mode)
    wb = openpyxl.Workbook()

    # 1) Ham Yanıtlar
    ws_raw = wb.active
    ws_raw.title = "Ham Yanıtlar"
    raw_headers = [
        "Kayıt ID", "Kaynak", "Kaynak Dosya", "Grup / Parti", "Oluşturulma Tarihi",
        "Kalite Durumu", "Risk Skoru", "Ters Madde Farkı (D_PN)", "Kısım 2 Ort.", "SUS Skoru (0-100)",
    ]
    for q in QUESTIONS:
        raw_headers.append(f"{q['id'].upper()} - {q.get('short_label', q['id'])}")
    ws_raw.append(raw_headers)
    _style_header_row(ws_raw, 1, len(raw_headers))
    ws_raw.freeze_panes = "A2"

    for r in responses:
        ans = r["answers"]
        qi = r.get("quality") or {}
        row = [
            r["id"][:8],
            r["source"],
            r.get("source_file") or "",
            r.get("batch_name") or "",
            (r.get("created_at") or "")[:19].replace("T", " "),
            qi.get("label") or "Tutarlı",
            qi.get("risk_score", 0),
            qi.get("pn_discrepancy"),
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
    dq = stats["data_quality"]
    ws_sum.append(["Gösterge", "Değer"])
    _style_header_row(ws_sum, 1, 2)
    ped = ov["pedagogic"]
    sus = ov["sus"]
    summary_rows = [
        ("Analiz Edilen Yanıt Sayısı (Aktif N)", ov["total_responses"]),
        ("Toplam Kayıt Havuzu", dq["total_pool"]),
        ("Kalite Filtresi Modu", dq["quality_mode"]),
        ("Kalite Filtresiyle Hariç Tutulan", dq["excluded_n"]),
        ("Optik Okuyucu (Toplam)", ov["optik_total"]),
        ("  - Taranmış Kağıt", ov["source_counts"]["optik_tarama"]),
        ("  - Kamera Fotoğrafı", ov["source_counts"]["optik_fotograf"]),
        ("Google Forms İçe Aktarma", ov["source_counts"]["google_forms"]),
        ("Kısım 2 Pedagojik Ortalama (1–5)", ped["mean"]),
        ("Kısım 2 %95 Güven Aralığı", f"[{ped['ci95_low']}, {ped['ci95_high']}]" if ped["ci95_low"] is not None else "—"),
        ("Kısım 2 SS / Medyan / IQR", f"{ped['sd']} / {ped['median']} / {ped['iqr']}"),
        ("Kısım 2 Çarpıklık / Basıklık", f"{ped['skewness']} / {ped['kurtosis']}"),
        ("Kısım 2 Cronbach Alfa (α)", f"{ped['cronbach_alpha']} ({ped['alpha_label']})"),
        ("SUS Ortalama Skor (0–100)", sus["mean"]),
        ("SUS %95 Güven Aralığı", f"[{sus['ci95_low']}, {sus['ci95_high']}]" if sus["ci95_low"] is not None else "—"),
        ("SUS SS / Medyan / IQR", f"{sus['sd']} / {sus['median']} / {sus['iqr']}"),
        ("SUS Kullanılabilirlik / Öğrenilebilirlik Alt Skoru", f"{sus['usability_mean']} / {sus['learnability_mean']}"),
        ("SUS Not / Derece (Bangor)", f"{sus['grade']} — {sus['adjective']}"),
        ("SUS Kabul Edilebilirlik", sus["acceptability"]),
        ("SUS Cronbach Alfa (α, ters kodlu)", f"{sus['cronbach_alpha']} ({sus['alpha_label']})"),
    ]
    for label, val in summary_rows:
        ws_sum.append([label, val if val is not None else "—"])
    ws_sum.append([])
    ws_sum.append(["Alt Boyut (Kısım 2)", "N", "Ortalama", "SS", "Medyan", "Q1", "Q3", "%95 GA"])
    _style_header_row(ws_sum, ws_sum.max_row, 8)
    for d in stats["pedagogic"]["dimensions"]:
        ci = f"[{d['ci95_low']}, {d['ci95_high']}]" if d["ci95_low"] is not None else "—"
        ws_sum.append([f"{d['code']}. {d['title']}", d["n"], d["mean"], d["sd"], d["median"], d["q1"], d["q3"], ci])
    _autofit(ws_sum, 48)

    # 3) Veri Kalitesi & Ters Maddeler
    ws_q = wb.create_sheet("Ters Madde & Kalite")
    ws_q.append(["Ters Kodlu Madde", "Bölüm", "İfade", "Ham Ort.", "Ters Çevrilmiş Ort.", "Kodlama Kuralı"])
    _style_header_row(ws_q, 1, 6)
    for rm in dq["reverse_items"]:
        ws_q.append([rm["short_label"], rm["section"], rm["label"], rm["raw_mean"], rm["reversed_mean"], rm["scoring_rule"]])
    ws_q.append([])
    ws_q.append(["Rastgele / Şüpheli Tespit Edilen Kayıtlar", "Durum", "Risk", "D_PN", "Kısım 2", "SUS", "Gerekçeler"])
    _style_header_row(ws_q, ws_q.max_row, 7)
    for fr in dq["flagged_responses"]:
        ws_q.append([
            fr["source_file"], fr["label"], fr["risk_score"], fr["pn_discrepancy"],
            fr["pedagogic_mean"], fr["sus_score"], " | ".join(fr["reasons"]),
        ])
    _autofit(ws_q, 54)

    # 4) İstatistiksel Testler & Korelasyon
    ws_t = wb.create_sheet("İstatistiksel Testler")
    ws_t.append(["Test", "İstatistik", "df", "p değeri", "Etki Büyüklüğü", "Sonuç"])
    _style_header_row(ws_t, 1, 6)
    inf = stats["inferential"]
    for t in inf["t_tests"].values():
        ws_t.append([
            t["label"], f"t = {t['t']}" if t["t"] is not None else "—", t["df"],
            t["p"], f"d = {t['cohens_d']} ({t['effect_label']})" if t["cohens_d"] is not None else "—",
            "Anlamlı (p < 0.05)" if t["significant"] else "Anlamlı değil",
        ])
    for kw in inf["kruskal_wallis"].values():
        ws_t.append([
            kw["label"], f"H = {kw['H']}" if kw["H"] is not None else "—", kw["df"],
            kw["p"], f"ε² = {kw['epsilon_sq']}" if kw["epsilon_sq"] is not None else "—", kw["note"],
        ])
    for mw in inf["mann_whitney"].values():
        ws_t.append([
            mw["label"], f"U = {mw['U']} (z={mw['z']})" if mw["U"] is not None else "—", "—",
            mw["p"], f"r = {mw['r_effect']}" if mw["r_effect"] is not None else "—", mw["note"],
        ])
    ws_t.append([])
    vars_meta = inf["correlation"]["variables"]
    ws_t.append(["Spearman ρ Korelasyon Matrisi"] + [v["label"] for v in vars_meta])
    _style_header_row(ws_t, ws_t.max_row, len(vars_meta) + 1)
    for i, v in enumerate(vars_meta):
        ws_t.append([v["label"]] + [cell["rho"] for cell in inf["correlation"]["matrix"][i]])
    _autofit(ws_t, 48)

    # 5) Demografik Dağılım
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

    # 6) Kısım 2 Pedagojik
    ws_p = wb.create_sheet("Kısım 2 Pedagojik")
    p_headers = ["Madde", "Alt Boyut", "İfade", "N", "1", "2", "3", "4", "5", "Ort.", "SS", "Medyan", "Madde-Top. r", "Katılım (4+5) %"]
    ws_p.append(p_headers)
    _style_header_row(ws_p, 1, len(p_headers))
    for it in stats["pedagogic"]["items"]:
        ws_p.append([
            it["id"].upper(), it["dimension"], it["label"], it["n"],
            it["counts"][1], it["counts"][2], it["counts"][3], it["counts"][4], it["counts"][5],
            it["mean"], it["sd"], it["median"], it.get("corrected_r"), f"{it['agree_pct']}%",
        ])
    _autofit(ws_p, 52)

    # 7) Kısım 3 SUS
    ws_s = wb.create_sheet("Kısım 3 SUS")
    s_headers = ["Madde", "Yön", "İfade", "N", "1", "2", "3", "4", "5", "Ham Ort.", "Ters Ort.", "SS", "Madde-Top. r"]
    ws_s.append(s_headers)
    _style_header_row(ws_s, 1, len(s_headers))
    for it in stats["sus"]["items"]:
        ws_s.append([
            it["id"].upper(), "Olumlu (+)" if it["polarity"] == "positive" else "Ters (−)",
            it["label"], it["n"],
            it["counts"][1], it["counts"][2], it["counts"][3], it["counts"][4], it["counts"][5],
            it["mean"], it["reversed_mean"], it["sd"], it.get("corrected_r"),
        ])
    _autofit(ws_s, 52)

    buf = io.BytesIO()
    wb.save(buf)
    return buf.getvalue()


def export_csv_bytes(responses: List[Dict[str, Any]]) -> bytes:
    buf = io.StringIO()
    writer = csv.writer(buf)
    headers = ["id", "source", "source_file", "batch_name", "created_at", "quality_flag", "risk_score", "pedagogic_mean", "sus_score"]
    headers += ALL_QUESTION_IDS
    writer.writerow(headers)
    for r in responses:
        ans = r["answers"]
        qi = r.get("quality") or {}
        row = [
            r["id"],
            r["source"],
            r.get("source_file") or "",
            r.get("batch_name") or "",
            r.get("created_at") or "",
            qi.get("flag", "clean"),
            qi.get("risk_score", 0),
            r.get("pedagogic_mean"),
            r.get("sus_score"),
        ]
        for qid in ALL_QUESTION_IDS:
            v = ans.get(qid)
            row.append(", ".join(str(x) for x in v) if isinstance(v, list) else ("" if v is None else v))
        writer.writerow(row)
    return buf.getvalue().encode("utf-8-sig")


def export_json_bytes(responses: List[Dict[str, Any]], quality_mode: str = "exclude_random") -> bytes:
    stats = compute_stats(responses, quality_mode=quality_mode)
    payload = {
        "stats": stats,
        "responses": responses,
    }
    return json.dumps(payload, ensure_ascii=False, indent=2).encode("utf-8")
