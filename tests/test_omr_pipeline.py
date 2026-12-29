"""End-to-end automated tests for the Opia OMR pipeline."""

from __future__ import annotations

import io
from pathlib import Path

import cv2
import numpy as np
from PIL import Image

from backend.omr.calibrate import DEMO_ANSWERS, draw_pen_mark
from backend.omr.engine import CANON_REF_PATH, load_pages_from_bytes, load_template, process_image_bgr

ASSETS_DIR = Path(__file__).resolve().parent.parent / "assets"


def _make_flatbed_scan(answers: dict, seed: int = 11, styles=("cross", "fill", "check")) -> np.ndarray:
    tpl = load_template()
    flat = cv2.imread(str(CANON_REF_PATH)).copy()
    flat = np.clip((flat.astype(np.float32) - 90.0) * 1.65 + 45.0, 0, 255).astype(np.uint8)
    rng = np.random.default_rng(seed)
    mask = np.zeros((flat.shape[0], flat.shape[1]), dtype=np.uint8)
    for b in tpl["checkboxes"]:
        exp = answers.get(b["question_id"])
        if exp is None:
            continue
        is_sel = (b["option_value"] in exp) if isinstance(exp, list) else (b["option_value"] == exp)
        if is_sel:
            draw_pen_mark(mask, b, str(rng.choice(styles)), rng)
    alpha = (mask.astype(np.float32) / 255.0)[:, :, None]
    out = np.clip(flat.astype(np.float32) * (1.0 - alpha * 0.85) + np.array([28, 28, 34]) * (alpha * 0.85), 0, 255)
    # Tightly crop to exclude paper edges (simulates flatbed scan)
    return out.astype(np.uint8)[110:1895, 45:1360]


def test_real_blank_photo_zero_false_positives():
    blank = cv2.imread(str(ASSETS_DIR / "sample_blank_photo.jpg"))
    res = process_image_bgr(blank, "blank.jpg", save_artifacts=False)
    fps = [b for b in res["boxes"] if b["score"] >= res["threshold"]]
    assert len(fps) == 0, f"Expected 0 false positives on blank photo, got: {fps}"
    assert res["summary"]["empty"] == 27
    assert res["alignment"]["quality_pct"] >= 90


def test_demo_filled_photo_exact_27_of_27():
    filled = cv2.imread(str(ASSETS_DIR / "sample_filled_demo.jpg"))
    res = process_image_bgr(filled, "demo.jpg", save_artifacts=False)
    for qid, exp in DEMO_ANSWERS.items():
        assert res["answers"][qid] == exp, f"{qid}: expected {exp}, got {res['answers'][qid]}"
    assert res["summary"]["conflict"] == 0


def test_rotated_90_180_and_shadowed_photos():
    filled = cv2.imread(str(ASSETS_DIR / "sample_filled_demo.jpg"))
    r90 = cv2.rotate(filled, cv2.ROTATE_90_CLOCKWISE)
    r180 = cv2.rotate(filled, cv2.ROTATE_180)
    h, w = filled.shape[:2]
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    grad = 0.45 + 0.55 * (xx / w * 0.6 + yy / h * 0.4)
    shadowed = np.clip(filled.astype(np.float32) * grad[:, :, None], 0, 255).astype(np.uint8)

    for label, img in [("rot90", r90), ("rot180", r180), ("shadow", shadowed)]:
        res = process_image_bgr(img, label, save_artifacts=False)
        for qid, exp in DEMO_ANSWERS.items():
            assert res["answers"][qid] == exp, f"{label} {qid}: expected {exp}, got {res['answers'][qid]}"


def test_flatbed_tight_crop_0deg_and_90deg():
    scan = _make_flatbed_scan(DEMO_ANSWERS, seed=7)
    for label, img in [("flat0", scan), ("flat90", cv2.rotate(scan, cv2.ROTATE_90_COUNTERCLOCKWISE))]:
        res = process_image_bgr(img, label, source_type="optik_tarama", save_artifacts=False)
        for qid, exp in DEMO_ANSWERS.items():
            assert res["answers"][qid] == exp, f"{label} {qid}: expected {exp}, got {res['answers'][qid]}"
        assert res["summary"]["conflict"] == 0


def test_multipage_pdf_scan():
    ans_a = {**DEMO_ANSWERS, "q2": "Özel Lise", "q3": "12.", "q4": "Kimya", "q5": ["PhET", "Desmos"]}
    ans_b = {**DEMO_ANSWERS, "q2": "Özel Ortaokul", "q3": "8.", "q4": "Biyoloji", "q5": ["Daha önce kullanmadım"], "s1": 3, "s2": 3}
    im_a = Image.fromarray(cv2.cvtColor(_make_flatbed_scan(ans_a, seed=3), cv2.COLOR_BGR2RGB))
    im_b = Image.fromarray(cv2.cvtColor(_make_flatbed_scan(ans_b, seed=9), cv2.COLOR_BGR2RGB))
    pdf_buf = io.BytesIO()
    im_a.save(pdf_buf, format="PDF", save_all=True, append_images=[im_b], resolution=150.0)

    pages = load_pages_from_bytes("sinif_tarama.pdf", pdf_buf.getvalue())
    assert len(pages) == 2
    for (label, bgr), exp in zip(pages, [ans_a, ans_b]):
        res = process_image_bgr(bgr, label, source_type="optik_tarama", save_artifacts=False)
        for qid, val in exp.items():
            assert res["answers"][qid] == val, f"{label} {qid}: expected {val}, got {res['answers'][qid]}"


def test_double_mark_conflict_and_blank_item_detection():
    tpl = load_template()
    custom = {**DEMO_ANSWERS, "p5": None}  # Leave p5 blank
    scan = _make_flatbed_scan(custom, seed=19, styles=("fill",))
    # Restore offset for cropped scan [110:1895, 45:1360]
    # Add double mark on p2 options 2 and 4 (already has 4; add 2!)
    p2_2 = next(b for b in tpl["checkboxes"] if b["id"] == "p2_1")
    bx, by, bw, bh = p2_2["x"] - 45, p2_2["y"] - 110, p2_2["w"], p2_2["h"]
    cv2.rectangle(scan, (bx + 2, by + 2), (bx + bw - 2, by + bh - 2), (25, 25, 30), -1)

    res = process_image_bgr(scan, "conflict.png", save_artifacts=False)
    assert res["question_status"]["p5"]["status"] == "empty"
    assert res["question_status"]["p2"]["status"] == "conflict"
