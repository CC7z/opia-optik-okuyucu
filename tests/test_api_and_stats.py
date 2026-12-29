"""Automated tests for FastAPI endpoints, Google Forms import, statistics math, and exports."""

from __future__ import annotations

import io
import zipfile
from pathlib import Path

import openpyxl
from fastapi.testclient import TestClient

from backend import db
from backend.google_forms import generate_sample_gforms_csv
from backend.main import app
from backend.schema import QUESTIONS, compute_sus_score
from backend.stats import compute_stats, cronbach_alpha


def _isolated_client(tmp_path: Path, monkeypatch) -> TestClient:
    test_db = tmp_path / "test_opia.db"
    monkeypatch.setattr(db, "DB_PATH", test_db)
    db.init_db(test_db)
    return TestClient(app)


def test_schema_has_27_questions_134_checkboxes(tmp_path, monkeypatch):
    client = _isolated_client(tmp_path, monkeypatch)
    r = client.get("/api/schema")
    assert r.status_code == 200
    data = r.json()
    assert data["total_questions"] == 27
    assert data["total_checkboxes"] == 134


def test_omr_demo_commit_edit_delete_lifecycle(tmp_path, monkeypatch):
    client = _isolated_client(tmp_path, monkeypatch)
    r = client.post("/api/omr/scan-demo?mode=filled")
    assert r.status_code == 200
    scan = r.json()["scans"][0]
    assert scan["summary"]["conflict"] == 0
    assert scan["answers"]["q1"] == "Evet, onaylıyorum."
    assert scan["answers"]["q5"] == ["GeoGebra", "EBA / OGM Materyal"]

    # Commit to DB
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

    # List & get
    assert client.get("/api/responses").json()["total"] == 1
    got = client.get(f"/api/responses/{rid}").json()
    assert got["sus_score"] == compute_sus_score(scan["answers"])

    # Edit
    new_ans = {**scan["answers"], "s1": 3, "s2": 3}
    ur = client.put(f"/api/responses/{rid}", json={"answers": new_ans})
    assert ur.status_code == 200
    assert ur.json()["sus_score"] == compute_sus_score(new_ans)

    # Delete
    assert client.delete(f"/api/responses/{rid}").status_code == 200
    assert client.get("/api/responses").json()["total"] == 0


def test_google_forms_csv_zip_cp1254_xlsx_and_dedup(tmp_path, monkeypatch):
    client = _isolated_client(tmp_path, monkeypatch)

    # 1) UTF-8-BOM sample CSV
    sample_csv = generate_sample_gforms_csv()
    p1 = client.post(
        "/api/import/google-forms/preview",
        files={"file": ("forms.csv", sample_csv, "text/csv")},
    )
    assert p1.status_code == 200
    d1 = p1.json()
    assert d1["total_rows"] == 12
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
    assert c1.json()["inserted_count"] == 12

    # Re-importing same CSV inside .zip skips all 12 duplicates!
    zbuf = io.BytesIO()
    with zipfile.ZipFile(zbuf, "w") as zf:
        zf.writestr("yanitlar.csv", sample_csv)
    p2 = client.post(
        "/api/import/google-forms/preview",
        files={"file": ("yanitlar.csv.zip", zbuf.getvalue(), "application/zip")},
    )
    assert p2.status_code == 200
    assert p2.json()["duplicate_count"] == 12
    c2 = client.post(
        "/api/import/google-forms/commit",
        json={
            "import_token": p2.json()["import_token"],
            "column_mapping": p2.json()["column_mapping"],
            "skip_duplicates": True,
        },
    )
    assert c2.json()["inserted_count"] == 0
    assert c2.json()["skipped_duplicates"] == 12

    # 2) Windows-1254 CSV encoding test (single new row)
    headers = ["Zaman damgası"] + [q["label"] for q in QUESTIONS]
    row = ["2026/12/25 14:00:00", "Evet", "Devlet Fen Lisesi", "9. Sınıf", "Matematik/Geometri", "PhET, EBA / OGM Materyal"]
    row += ["5"] * 12 + ["5", "1", "5", "1", "5", "1", "5", "1", "5", "1"]
    import csv as _csv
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
    assert p4.json()["mapped_question_count"] == 27
    c4 = client.post(
        "/api/import/google-forms/commit",
        json={"import_token": p4.json()["import_token"], "column_mapping": p4.json()["column_mapping"]},
    )
    assert c4.json()["inserted_count"] == 1

    # Total should be 12 + 1 + 1 = 14
    assert client.get("/api/responses").json()["total"] == 14

    # Check stats filters & exports
    st_all = client.get("/api/stats?consent=all").json()
    st_app = client.get("/api/stats?consent=approved_only").json()
    assert st_all["overview"]["total_responses"] == 14
    assert st_app["overview"]["total_responses"] == 13
    assert st_app["overview"]["sus"]["mean"] is not None
    assert st_app["overview"]["pedagogic"]["cronbach_alpha"] is not None
    assert st_app["overview"]["sus"]["cronbach_alpha"] is not None

    # Verify XLSX export opens cleanly with 5 sheets
    ex_xlsx = client.get("/api/export/xlsx?consent=approved_only")
    assert ex_xlsx.status_code == 200
    wb_out = openpyxl.load_workbook(io.BytesIO(ex_xlsx.content))
    assert len(wb_out.sheetnames) == 5

    # Verify CSV export has UTF-8 BOM
    ex_csv = client.get("/api/export/csv?consent=approved_only")
    assert ex_csv.status_code == 200
    assert ex_csv.content.startswith(b"\xef\xbb\xbf")

    # Verify JSON export
    ex_json = client.get("/api/export/json?consent=approved_only")
    assert ex_json.status_code == 200
    assert len(ex_json.json()["responses"]) == 13


def test_sus_and_cronbach_exact_math():
    # All 5s on positive, all 1s on negative => SUS = 100.0
    perfect = {"s1": 5, "s2": 1, "s3": 5, "s4": 1, "s5": 5, "s6": 1, "s7": 5, "s8": 1, "s9": 5, "s10": 1}
    assert compute_sus_score(perfect) == 100.0
    # All 3s => SUS = 50.0
    neutral = {f"s{i}": 3 for i in range(1, 11)}
    assert compute_sus_score(neutral) == 50.0
    # All 1s on positive, all 5s on negative => SUS = 0.0
    worst = {"s1": 1, "s2": 5, "s3": 1, "s4": 5, "s5": 1, "s6": 5, "s7": 1, "s8": 5, "s9": 1, "s10": 5}
    assert compute_sus_score(worst) == 0.0
    # Perfectly correlated matrix has Cronbach alpha = 1.0
    mat = [[1, 1, 1], [2, 2, 2], [3, 3, 3], [4, 4, 4]]
    assert cronbach_alpha(mat) == 1.0
