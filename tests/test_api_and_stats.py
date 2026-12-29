"""Automated tests for FastAPI endpoints, Google Forms import, reverse-item quality, consent auto-delete, and statistics math."""

from __future__ import annotations

import csv as _csv
import io
import zipfile
from pathlib import Path

import openpyxl
from fastapi.testclient import TestClient

from backend import db
from backend.google_forms import generate_sample_gforms_csv
from backend.main import app
from backend.quality import DECLINED_CONSENT, REVERSE_ITEM_IDS, analyze_response_quality
from backend.schema import QUESTIONS, compute_sus_score
from backend.stats import compute_stats, cronbach_alpha


def _isolated_client(tmp_path: Path, monkeypatch) -> TestClient:
    test_db = tmp_path / "test_opia.db"
    monkeypatch.setattr(db, "DB_PATH", test_db)
    db.init_db(test_db)
    return TestClient(app)


def test_schema_has_27_questions_134_checkboxes_and_5_reverse_items(tmp_path, monkeypatch):
    client = _isolated_client(tmp_path, monkeypatch)
    r = client.get("/api/schema")
    assert r.status_code == 200
    data = r.json()
    assert data["total_questions"] == 27
    assert data["total_checkboxes"] == 134
    assert data["reverse_items"] == ["s2", "s4", "s6", "s8", "s10"]


def test_omr_demo_commit_edit_and_consent_auto_delete(tmp_path, monkeypatch):
    client = _isolated_client(tmp_path, monkeypatch)
    r = client.post("/api/omr/scan-demo?mode=filled")
    assert r.status_code == 200
    scan = r.json()["scans"][0]
    assert scan["summary"]["conflict"] == 0
    assert scan["answers"]["q1"] == "Evet, onaylıyorum."
    assert scan["answers"]["q5"] == ["GeoGebra", "EBA / OGM Materyal"]
    assert scan["quality"]["flag"] == "clean"

    # Submitting a declined-consent OMR form must auto-reject it (never stored!)
    decl_ans = {**scan["answers"], "q1": DECLINED_CONSENT}
    rej = client.post(
        "/api/omr/commit",
        json={"items": [{"scan_id": scan["scan_id"], "answers": decl_ans}]},
    )
    assert rej.status_code == 200
    assert rej.json()["inserted_count"] == 0
    assert rej.json()["rejected_declined_count"] == 1
    assert client.get("/api/responses").json()["total"] == 0

    # Commit valid scan to DB
    cr = client.post(
        "/api/omr/commit",
        json={
            "items": [
                {
                    "scan_id": scan["scan_id"],
                    "source_type": "optik_fotograf",
                    "source_file": scan["source_file"],
                    "batch_name": "Test Parti",
                    "answers": scan["answers"],
                }
            ]
        },
    )
    assert cr.status_code == 200
    rid = cr.json()["responses"][0]["id"]
    assert client.get("/api/responses").json()["total"] == 1

    # Edit normal field
    new_ans = {**scan["answers"], "s1": 3, "s2": 3}
    ur = client.put(f"/api/responses/{rid}", json={"answers": new_ans})
    assert ur.status_code == 200
    assert ur.json()["sus_score"] == compute_sus_score(new_ans)

    # Editing q1 to declined consent must auto-delete the record immediately
    ur_del = client.put(f"/api/responses/{rid}", json={"answers": {**new_ans, "q1": DECLINED_CONSENT}})
    assert ur_del.status_code == 200
    assert ur_del.json()["deleted"] is True
    assert client.get("/api/responses").json()["total"] == 0


def test_google_forms_csv_zip_cp1254_xlsx_dedup_and_exports(tmp_path, monkeypatch):
    client = _isolated_client(tmp_path, monkeypatch)

    # 1) UTF-8-BOM sample CSV (12 rows: 11 approved + 1 declined)
    sample_csv = generate_sample_gforms_csv()
    p1 = client.post(
        "/api/import/google-forms/preview",
        files={"file": ("forms.csv", sample_csv, "text/csv")},
    )
    assert p1.status_code == 200
    d1 = p1.json()
    assert d1["total_rows"] == 12
    assert d1["declined_count"] == 1
    assert d1["mapped_question_count"] == 27
    c1 = client.post(
        "/api/import/google-forms/commit",
        json={
            "import_token": d1["import_token"],
            "column_mapping": d1["column_mapping"],
            "skip_duplicates": True,
            "batch_name": "Forms 1",
        },
    )
    assert c1.status_code == 200
    assert c1.json()["inserted_count"] == 11
    assert c1.json()["skipped_declined"] == 1

    # Re-importing same CSV inside .zip skips all 11 duplicates + 1 declined!
    zbuf = io.BytesIO()
    with zipfile.ZipFile(zbuf, "w") as zf:
        zf.writestr("yanitlar.csv", sample_csv)
    p2 = client.post(
        "/api/import/google-forms/preview",
        files={"file": ("yanitlar.csv.zip", zbuf.getvalue(), "application/zip")},
    )
    assert p2.status_code == 200
    assert p2.json()["duplicate_count"] == 11
    assert p2.json()["declined_count"] == 1
    c2 = client.post(
        "/api/import/google-forms/commit",
        json={
            "import_token": p2.json()["import_token"],
            "column_mapping": p2.json()["column_mapping"],
            "skip_duplicates": True,
        },
    )
    assert c2.json()["inserted_count"] == 0
    assert c2.json()["skipped_duplicates"] == 11
    assert c2.json()["skipped_declined"] == 1

    # 2) Windows-1254 CSV encoding test (single new row)
    headers = ["Zaman damgası"] + [q["label"] for q in QUESTIONS]
    row = ["2026/12/25 14:00:00", "Evet", "Devlet Fen Lisesi", "9. Sınıf", "Matematik/Geometri", "PhET, EBA / OGM Materyal"]
    row += ["5"] * 12 + ["5", "1", "5", "1", "5", "1", "5", "1", "5", "1"]
    sio = io.StringIO()
    w = _csv.writer(sio, delimiter=";")
    w.writerow(headers)
    w.writerow(row)
    cp_bytes = sio.getvalue().encode("cp1254")
    p3 = client.post(
        "/api/import/google-forms/preview",
        files={"file": ("win1254.csv", cp_bytes, "text/csv")},
    )
    assert p3.status_code == 200
    assert p3.json()["mapped_question_count"] == 27
    first_ans = p3.json()["preview_rows"][0]["answers"]
    assert first_ans["q1"] == "Evet, onaylıyorum."
    assert first_ans["q3"] == "9."
    assert first_ans["q4"] == "Matematik / Geometri"
    assert first_ans["q5"] == ["PhET", "EBA / OGM Materyal"]
    client.post(
        "/api/import/google-forms/commit",
        json={"import_token": p3.json()["import_token"], "column_mapping": p3.json()["column_mapping"]},
    )

    # 3) Excel (.xlsx) import test
    wb = openpyxl.Workbook()
    ws = wb.active
    ws.append(headers)
    row_xl = ["2026/12/26 09:00:00", "Evet, onaylıyorum.", "Özel Lise", "Mezun", "Fizik", "GeoGebra"]
    row_xl += ["4"] * 12 + ["4", "2", "4", "2", "4", "2", "4", "2", "4", "2"]
    ws.append(row_xl)
    xbuf = io.BytesIO()
    wb.save(xbuf)
    p4 = client.post(
        "/api/import/google-forms/preview",
        files={"file": ("anket.xlsx", xbuf.getvalue(), "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")},
    )
    assert p4.status_code == 200
    c4 = client.post(
        "/api/import/google-forms/commit",
        json={"import_token": p4.json()["import_token"], "column_mapping": p4.json()["column_mapping"]},
    )
    assert c4.json()["inserted_count"] == 1

    # Total should be 11 + 1 + 1 = 13 (declined row auto-deleted!)
    assert client.get("/api/responses").json()["total"] == 13

    # Check stats, inferential tests, and exports
    st = client.get("/api/stats?quality=exclude_random").json()
    assert st["overview"]["total_responses"] == 13
    assert st["overview"]["sus"]["mean"] is not None
    assert st["overview"]["sus"]["usability_mean"] is not None
    assert st["overview"]["sus"]["learnability_mean"] is not None
    assert st["overview"]["pedagogic"]["cronbach_alpha"] is not None
    assert st["overview"]["sus"]["cronbach_alpha"] is not None
    assert st["inferential"]["t_tests"]["sus_vs_68"]["t"] is not None
    assert st["inferential"]["t_tests"]["ped_vs_3"]["significant"] is True
    assert len(st["inferential"]["correlation"]["matrix"]) == 6
    assert st["inferential"]["kruskal_wallis"]["sus_by_institution"]["H"] is not None
    assert st["data_quality"]["reverse_item_ids"] == REVERSE_ITEM_IDS

    # Verify XLSX export opens cleanly with 7 sheets
    ex_xlsx = client.get("/api/export/xlsx?quality=exclude_random")
    assert ex_xlsx.status_code == 200
    wb_out = openpyxl.load_workbook(io.BytesIO(ex_xlsx.content))
    assert len(wb_out.sheetnames) == 7

    # Verify CSV export has UTF-8 BOM
    ex_csv = client.get("/api/export/csv?quality=exclude_random")
    assert ex_csv.status_code == 200
    assert ex_csv.content.startswith(b"\xef\xbb\xbf")

    # Verify JSON export
    ex_json = client.get("/api/export/json?quality=exclude_random")
    assert ex_json.status_code == 200
    assert len(ex_json.json()["responses"]) == 13


def test_reverse_item_random_response_detection_and_purge(tmp_path, monkeypatch):
    client = _isolated_client(tmp_path, monkeypatch)

    clean_ans = {
        "q1": "Evet, onaylıyorum.", "q2": "Devlet Fen Lisesi", "q3": "10.", "q4": "Fizik", "q5": ["PhET"],
        **{f"p{i}": 5 for i in range(1, 13)},
        "s1": 5, "s2": 1, "s3": 4, "s4": 1, "s5": 5, "s6": 1, "s7": 4, "s8": 1, "s9": 5, "s10": 1,
    }
    # Straightliner: all 5s across both positive and reverse-coded SUS items!
    straightliner = {
        "q1": "Evet, onaylıyorum.", "q2": "Özel Ortaokul", "q3": "7.", "q4": "Kimya", "q5": ["Daha önce kullanmadım"],
        **{f"p{i}": 5 for i in range(1, 13)},
        **{f"s{i}": 5 for i in range(1, 11)},
    }
    # Contradictory high P2 + low chaotic SUS
    contradictory = {
        "q1": "Evet, onaylıyorum.", "q2": "Özel Ortaokul", "q3": "7.", "q4": "Matematik / Geometri", "q5": ["Daha önce kullanmadım"],
        **{f"p{i}": 5 for i in range(1, 13)},
        "s1": 4, "s2": 4, "s3": 2, "s4": 5, "s5": 4, "s6": 3, "s7": 2, "s8": 3, "s9": 5, "s10": 5,
    }

    assert analyze_response_quality(clean_ans)["flag"] == "clean"
    q_sl = analyze_response_quality(straightliner)
    assert q_sl["flag"] == "random"
    assert q_sl["pn_discrepancy"] == 4.0
    q_ct = analyze_response_quality(contradictory)
    assert q_ct["flag"] == "random"

    # Insert all 3 into DB
    db.bulk_create_responses([
        {"source": "optik_fotograf", "source_file": "clean.jpg", "answers": clean_ans},
        {"source": "optik_fotograf", "source_file": "straight.jpg", "answers": straightliner},
        {"source": "optik_fotograf", "source_file": "contra.jpg", "answers": contradictory},
    ])
    st_excl = client.get("/api/stats?quality=exclude_random").json()
    assert st_excl["overview"]["pool_total"] == 3
    assert st_excl["overview"]["total_responses"] == 1
    assert st_excl["data_quality"]["counts"]["random"] == 2
    assert st_excl["data_quality"]["counts"]["clean"] == 1

    # Purge flagged random responses via API
    del_res = client.post("/api/responses/delete-flagged?mode=random")
    assert del_res.status_code == 200
    assert del_res.json()["deleted_count"] == 2
    assert client.get("/api/responses").json()["total"] == 1


def test_sus_and_cronbach_exact_math():
    perfect = {"s1": 5, "s2": 1, "s3": 5, "s4": 1, "s5": 5, "s6": 1, "s7": 5, "s8": 1, "s9": 5, "s10": 1}
    assert compute_sus_score(perfect) == 100.0
    neutral = {f"s{i}": 3 for i in range(1, 11)}
    assert compute_sus_score(neutral) == 50.0
    worst = {"s1": 1, "s2": 5, "s3": 1, "s4": 5, "s5": 1, "s6": 5, "s7": 1, "s8": 5, "s9": 1, "s10": 5}
    assert compute_sus_score(worst) == 0.0
    mat = [[1, 1, 1], [2, 2, 2], [3, 3, 3], [4, 4, 4]]
    assert cronbach_alpha(mat) == 1.0


def test_streaming_multipage_pdf_and_auto_commit(tmp_path, monkeypatch):
    import json as _json
    from PIL import Image
    from backend.main import ASSETS_DIR

    client = _isolated_client(tmp_path, monkeypatch)
    demo_img = Image.open(ASSETS_DIR / "sample_filled_demo.jpg").convert("RGB")
    blank_img = Image.open(ASSETS_DIR / "sample_blank_photo.jpg").convert("RGB")
    pdf_buf = io.BytesIO()
    demo_img.save(pdf_buf, format="PDF", save_all=True, append_images=[demo_img, blank_img], resolution=150.0)

    r = client.post(
        "/api/omr/scan-stream",
        files=[("files", ("toplu_test.pdf", pdf_buf.getvalue(), "application/pdf"))],
        data={"source_type": "optik_tarama", "threshold": "0.12", "auto_commit_clean": "true", "batch_name": "Toplu PDF"},
    )
    assert r.status_code == 200
    events = [_json.loads(line) for line in r.text.strip().splitlines() if line.strip()]
    types = [e["type"] for e in events]
    assert types[0] == "start"
    assert "progress" in types
    assert types[-1] == "done"
    done = events[-1]
    assert done["processed_pages"] == 3
    assert done["auto_saved"] >= 2
    assert client.get("/api/responses").json()["total"] == done["auto_saved"]

