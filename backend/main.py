"""FastAPI application for Opia TÜBİTAK 2204-A Optik Okuyucu & İstatistik Platformu."""

from __future__ import annotations

from pathlib import Path
from typing import Any, Dict, List, Optional

import cv2
from fastapi import FastAPI, File, Form, HTTPException, Query, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import Response
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from backend.db import (
    bulk_create_responses,
    bulk_delete_responses,
    delete_response,
    get_pending_scan,
    get_response,
    init_db,
    list_responses,
    save_pending_scan,
    update_response,
)
from backend.exporter import export_csv_bytes, export_json_bytes, export_xlsx_bytes
from backend.google_forms import (
    commit_google_forms,
    generate_sample_gforms_csv,
    preview_google_forms,
)
from backend.omr.engine import (
    DEFAULT_THRESHOLD,
    SCANS_DIR,
    load_pages_from_bytes,
    load_template,
    process_image_bgr,
)
from backend.quality import is_consent_declined
from backend.schema import get_schema_payload
from backend.stats import compute_stats

BASE_DIR = Path(__file__).resolve().parent.parent
ASSETS_DIR = BASE_DIR / "assets"
FRONTEND_DIR = BASE_DIR / "frontend"

app = FastAPI(title="Opia TÜBİTAK 2204-A Optik Okuyucu & İstatistik Platformu", version="1.1.0")

app.add_middleware(
    CORSMiddleware,
    allow_origins=["*"],
    allow_credentials=True,
    allow_methods=["*"],
    allow_headers=["*"],
)


@app.on_event("startup")
def _startup() -> None:
    init_db()
    SCANS_DIR.mkdir(parents=True, exist_ok=True)


# ---------- Pydantic Models ----------

class RescanRequest(BaseModel):
    rotation_deg: int = 0
    threshold: float = DEFAULT_THRESHOLD
    manual_corners: Optional[List[List[float]]] = None


class CommitScanItem(BaseModel):
    scan_id: str
    source_type: str = "optik_fotograf"
    source_file: str = ""
    batch_name: str = ""
    answers: Dict[str, Any]
    meta: Optional[Dict[str, Any]] = None


class CommitScansRequest(BaseModel):
    items: List[CommitScanItem]


class CommitGFormsRequest(BaseModel):
    import_token: str
    column_mapping: Dict[str, str]
    skip_duplicates: bool = True
    batch_name: str = ""


class UpdateResponseRequest(BaseModel):
    answers: Dict[str, Any]
    batch_name: Optional[str] = None


class BulkDeleteRequest(BaseModel):
    ids: List[str]


# ---------- Schema & Health ----------

@app.get("/api/health")
def health() -> Dict[str, Any]:
    return {"status": "ok"}


@app.get("/api/schema")
def api_schema() -> Dict[str, Any]:
    payload = get_schema_payload()
    tpl = load_template()
    payload["canonical_w"] = tpl["canonical_w"]
    payload["canonical_h"] = tpl["canonical_h"]
    payload["default_threshold"] = DEFAULT_THRESHOLD
    return payload


# ---------- OMR Endpoints ----------

@app.post("/api/omr/scan")
async def api_omr_scan(
    files: List[UploadFile] = File(...),
    source_type: str = Form("optik_fotograf"),
    threshold: float = Form(DEFAULT_THRESHOLD),
) -> Dict[str, Any]:
    if not files:
        raise HTTPException(status_code=400, detail="En az bir dosya yükleyin.")
    if source_type not in ("optik_tarama", "optik_fotograf"):
        source_type = "optik_fotograf"
    thr = max(0.05, min(0.50, float(threshold)))

    results: List[Dict[str, Any]] = []
    errors: List[Dict[str, str]] = []
    for f in files:
        fname = f.filename or "yukleme.jpg"
        try:
            data = await f.read()
            pages = load_pages_from_bytes(fname, data)
            for label, bgr in pages:
                res = process_image_bgr(
                    bgr,
                    source_file=label,
                    source_type=source_type,
                    threshold=thr,
                    save_artifacts=True,
                )
                save_pending_scan(res)
                results.append(res)
        except Exception as exc:
            errors.append({"file": fname, "error": str(exc)})

    if not results and errors:
        raise HTTPException(status_code=400, detail=f"Dosya okunamadı: {errors[0]['error']}")

    return {"scans": results, "errors": errors}


@app.post("/api/omr/scan-demo")
def api_omr_scan_demo(mode: str = Query("filled"), threshold: float = Query(DEFAULT_THRESHOLD)) -> Dict[str, Any]:
    fname = "sample_blank_photo.jpg" if mode == "blank" else "sample_filled_demo.jpg"
    path = ASSETS_DIR / fname
    if not path.exists():
        raise HTTPException(status_code=404, detail="Örnek form dosyası bulunamadı.")
    bgr = cv2.imread(str(path))
    if bgr is None:
        raise HTTPException(status_code=500, detail="Örnek görsel okunamadı.")
    label = "Örnek Boş Form (Fotoğraf)" if mode == "blank" else "Örnek Dolu Form (Fotoğraf)"
    res = process_image_bgr(
        bgr,
        source_file=label,
        source_type="optik_fotograf",
        threshold=max(0.05, min(0.50, float(threshold))),
        save_artifacts=True,
    )
    save_pending_scan(res)
    return {"scans": [res], "errors": []}


@app.post("/api/omr/rescan/{scan_id}")
def api_omr_rescan(scan_id: str, req: RescanRequest) -> Dict[str, Any]:
    orig_path = SCANS_DIR / f"{scan_id}_orig.jpg"
    if not orig_path.exists():
        raise HTTPException(status_code=404, detail="Orijinal tarama görseli bulunamadı.")
    bgr = cv2.imread(str(orig_path))
    if bgr is None:
        raise HTTPException(status_code=500, detail="Görsel yüklenemedi.")
    prev = get_pending_scan(scan_id) or {}
    res = process_image_bgr(
        bgr,
        source_file=prev.get("source_file", f"{scan_id}.jpg"),
        source_type=prev.get("source_type", "optik_fotograf"),
        threshold=max(0.05, min(0.50, float(req.threshold))),
        rotation_deg=int(req.rotation_deg),
        manual_corners=req.manual_corners,
        scan_id=scan_id,
        save_artifacts=True,
    )
    save_pending_scan(res)
    return res


@app.post("/api/omr/commit")
def api_omr_commit(req: CommitScansRequest) -> Dict[str, Any]:
    if not req.items:
        raise HTTPException(status_code=400, detail="Kaydedilecek form bulunamadı.")
    to_insert = []
    rejected_declined = 0
    for item in req.items:
        if is_consent_declined(item.answers):
            rejected_declined += 1
            continue
        pending = get_pending_scan(item.scan_id) or {}
        warped_img = pending.get("warped_image_url") or f"/scans/{item.scan_id}_warped.jpg"
        meta = item.meta or {}
        if pending:
            meta = {
                **meta,
                "alignment": pending.get("alignment", {}),
                "threshold": pending.get("threshold", DEFAULT_THRESHOLD),
                "boxes": pending.get("boxes", []),
            }
        to_insert.append(
            {
                "source": item.source_type if item.source_type in ("optik_tarama", "optik_fotograf") else "optik_fotograf",
                "source_file": item.source_file or pending.get("source_file", ""),
                "batch_name": item.batch_name or "Optik Tarama",
                "scan_id": item.scan_id,
                "warped_image": warped_img,
                "answers": item.answers,
                "meta": meta,
            }
        )
    inserted = bulk_create_responses(to_insert) if to_insert else []
    return {
        "inserted_count": len(inserted),
        "rejected_declined_count": rejected_declined,
        "responses": inserted,
    }


# ---------- Google Forms Import Endpoints ----------

@app.post("/api/import/google-forms/preview")
async def api_gforms_preview(file: UploadFile = File(...)) -> Dict[str, Any]:
    fname = file.filename or "forms.csv"
    try:
        data = await file.read()
        return preview_google_forms(fname, data)
    except Exception as exc:
        raise HTTPException(status_code=400, detail=f"Dosya çözümlenemedi: {exc}")


@app.post("/api/import/google-forms/commit")
def api_gforms_commit(req: CommitGFormsRequest) -> Dict[str, Any]:
    try:
        return commit_google_forms(
            import_token=req.import_token,
            column_mapping=req.column_mapping,
            skip_duplicates=req.skip_duplicates,
            batch_name=req.batch_name,
        )
    except ValueError as exc:
        raise HTTPException(status_code=400, detail=str(exc))


@app.get("/api/import/google-forms/sample-csv")
def api_gforms_sample_csv() -> Response:
    csv_bytes = generate_sample_gforms_csv()
    return Response(
        content=csv_bytes,
        media_type="text/csv; charset=utf-8",
        headers={"Content-Disposition": 'attachment; filename="opia_google_forms_ornek.csv"'},
    )


# ---------- Statistics & CRUD Endpoints ----------

@app.get("/api/stats")
def api_stats(
    source: str = Query("all"),
    consent: str = Query("all"),
    q2: str = Query(""),
    q3: str = Query(""),
    q4: str = Query(""),
    quality: str = Query("exclude_random"),
) -> Dict[str, Any]:
    all_items = list_responses(source=source, consent=consent, q2=q2, q3=q3, q4=q4, quality="all")
    return compute_stats(all_items, quality_mode=quality)


@app.get("/api/responses")
def api_list_responses(
    source: str = Query("all"),
    consent: str = Query("all"),
    q2: str = Query(""),
    q3: str = Query(""),
    q4: str = Query(""),
    search: str = Query(""),
    quality: str = Query("all"),
) -> Dict[str, Any]:
    items = list_responses(source=source, consent=consent, q2=q2, q3=q3, q4=q4, search=search, quality=quality)
    slim = []
    for r in items:
        slim.append({k: v for k, v in r.items() if k != "meta"})
    return {"total": len(slim), "items": slim}


@app.post("/api/responses/delete-flagged")
def api_delete_flagged(mode: str = Query("random")) -> Dict[str, Any]:
    """Delete responses flagged as random (or all flagged: random + suspicious)."""
    all_items = list_responses(quality="all")
    if mode == "all_flagged":
        ids = [r["id"] for r in all_items if (r.get("quality") or {}).get("flag") in ("random", "suspicious")]
    else:
        ids = [r["id"] for r in all_items if (r.get("quality") or {}).get("flag") == "random"]
    deleted = bulk_delete_responses(ids)
    return {"deleted_count": deleted, "mode": mode}


@app.get("/api/responses/{response_id}")
def api_get_response(response_id: str) -> Dict[str, Any]:
    item = get_response(response_id)
    if not item:
        raise HTTPException(status_code=404, detail="Kayıt bulunamadı.")
    return item


@app.put("/api/responses/{response_id}")
def api_update_response(response_id: str, req: UpdateResponseRequest) -> Dict[str, Any]:
    updated = update_response(response_id, req.answers, batch_name=req.batch_name)
    if not updated:
        raise HTTPException(status_code=404, detail="Kayıt bulunamadı.")
    return updated


@app.delete("/api/responses/{response_id}")
def api_delete_response(response_id: str) -> Dict[str, Any]:
    ok = delete_response(response_id)
    if not ok:
        raise HTTPException(status_code=404, detail="Kayıt bulunamadı.")
    return {"deleted": True}


@app.post("/api/responses/bulk-delete")
def api_bulk_delete(req: BulkDeleteRequest) -> Dict[str, Any]:
    deleted = bulk_delete_responses(req.ids)
    return {"deleted_count": deleted}


# ---------- Export Endpoints ----------

@app.get("/api/export/xlsx")
def api_export_xlsx(
    source: str = Query("all"),
    consent: str = Query("all"),
    q2: str = Query(""),
    q3: str = Query(""),
    q4: str = Query(""),
    quality: str = Query("exclude_random"),
) -> Response:
    items = list_responses(source=source, consent=consent, q2=q2, q3=q3, q4=q4, quality="all")
    data = export_xlsx_bytes(items, quality_mode=quality)
    return Response(
        content=data,
        media_type="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        headers={"Content-Disposition": 'attachment; filename="opia_anket_istatistikleri.xlsx"'},
    )


@app.get("/api/export/csv")
def api_export_csv(
    source: str = Query("all"),
    consent: str = Query("all"),
    q2: str = Query(""),
    q3: str = Query(""),
    q4: str = Query(""),
    quality: str = Query("exclude_random"),
) -> Response:
    items = list_responses(source=source, consent=consent, q2=q2, q3=q3, q4=q4, quality=quality)
    data = export_csv_bytes(items)
    return Response(
        content=data,
        media_type="text/csv; charset=utf-8",
        headers={"Content-Disposition": 'attachment; filename="opia_anket_yanitlari.csv"'},
    )


@app.get("/api/export/json")
def api_export_json(
    source: str = Query("all"),
    consent: str = Query("all"),
    q2: str = Query(""),
    q3: str = Query(""),
    q4: str = Query(""),
    quality: str = Query("exclude_random"),
) -> Response:
    items = list_responses(source=source, consent=consent, q2=q2, q3=q3, q4=q4, quality="all")
    data = export_json_bytes(items, quality_mode=quality)
    return Response(
        content=data,
        media_type="application/json; charset=utf-8",
        headers={"Content-Disposition": 'attachment; filename="opia_anket_verileri.json"'},
    )


# ---------- Static Mounts ----------
SCANS_DIR.mkdir(parents=True, exist_ok=True)
app.mount("/scans", StaticFiles(directory=str(SCANS_DIR)), name="scans")
if FRONTEND_DIR.exists():
    app.mount("/", StaticFiles(directory=str(FRONTEND_DIR), html=True), name="frontend")
