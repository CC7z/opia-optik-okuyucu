"""Production-grade OMR engine for Opia TÜBİTAK 2204-A student surveys.

Supports:
  - Scanned documents (JPG/PNG/WebP/BMP/TIFF and multi-page PDFs via pypdfium2)
  - Camera photos (perspective skew, arbitrary rotation, lighting shadows, paper curl, background clutter)
  - Optional manual rotation and 4-corner perspective override
  - 2-part curl-proof alignment: Global SIFT + Band-1 SIFT homography, plus per-column comb grid locking
  - Local 82nd-percentile background normalization and border-masked interior mark scoring
"""

from __future__ import annotations

import io
import json
import uuid
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import cv2
import numpy as np
from PIL import Image, ImageOps
from scipy.ndimage import percentile_filter

from backend.schema import QUESTIONS, compute_pedagogic_mean, compute_sus_score

OMR_DIR = Path(__file__).resolve().parent
BASE_DIR = OMR_DIR.parent.parent
SCANS_DIR = BASE_DIR / "data" / "scans"
TEMPLATE_JSON_PATH = OMR_DIR / "template_data.json"
CANON_REF_PATH = OMR_DIR / "reference_canonical.png"

DEFAULT_THRESHOLD = 0.16

_TEMPLATE_CACHE: Optional[Dict[str, Any]] = None
_REF_FEATURES_CACHE: Optional[Tuple[np.ndarray, Any, np.ndarray, Tuple[int, int]]] = None


def load_template() -> Dict[str, Any]:
    global _TEMPLATE_CACHE
    if _TEMPLATE_CACHE is None:
        with open(TEMPLATE_JSON_PATH, "r", encoding="utf-8") as f:
            _TEMPLATE_CACHE = json.load(f)
    return _TEMPLATE_CACHE


def _get_ref_features() -> Tuple[np.ndarray, Any, np.ndarray, Tuple[int, int]]:
    global _REF_FEATURES_CACHE
    if _REF_FEATURES_CACHE is not None:
        return _REF_FEATURES_CACHE
    ref_bgr = cv2.imread(str(CANON_REF_PATH))
    if ref_bgr is None:
        raise FileNotFoundError(f"Canonical reference image missing at {CANON_REF_PATH}")
    ref_gray = cv2.cvtColor(ref_bgr, cv2.COLOR_BGR2GRAY)
    clahe = cv2.createCLAHE(clipLimit=2.0, tileGridSize=(8, 8))
    ref_eq = clahe.apply(ref_gray)
    mask = np.zeros_like(ref_eq, dtype=np.uint8)
    mask[140:1895, 35:1365] = 255
    sift = cv2.SIFT_create(nfeatures=5000)
    kp, des = sift.detectAndCompute(ref_eq, mask)
    _REF_FEATURES_CACHE = (ref_gray, kp, des, (ref_gray.shape[1], ref_gray.shape[0]))
    return _REF_FEATURES_CACHE


def _compute_local_ink(gray: np.ndarray, cw: int, ch: int) -> Tuple[np.ndarray, float, float]:
    """Compute shadow-invariant multiplicative reflectance ink map."""
    small_g = cv2.resize(gray, (max(16, cw // 8), max(16, ch // 8)), interpolation=cv2.INTER_AREA)
    bg_small = percentile_filter(small_g, percentile=82, size=9).astype(np.float32)
    bg_full = cv2.resize(bg_small, (cw, ch), interpolation=cv2.INTER_LINEAR)
    ink = np.clip((bg_full - gray.astype(np.float32)) / np.maximum(bg_full, 40.0) * 255.0, 0.0, 255.0)
    vals = ink[ink > 22.0]
    page_ink_p95 = max(65.0, float(np.percentile(vals, 95))) if len(vals) > 500 else 120.0
    dark_thr = max(28.0, 0.24 * page_ink_p95)
    return ink, page_ink_p95, dark_thr


def load_pages_from_bytes(filename: str, data: bytes) -> List[Tuple[str, np.ndarray]]:
    """Decode image or multi-page PDF bytes into a list of (page_label, bgr_ndarray)."""
    ext = Path(filename).suffix.lower()
    if ext == ".pdf":
        import pypdfium2 as pdfium

        doc = pdfium.PdfDocument(data)
        pages: List[Tuple[str, np.ndarray]] = []
        n_pages = len(doc)
        for idx in range(n_pages):
            page = doc[idx]
            bitmap = page.render(scale=200.0 / 72.0)
            pil_img = bitmap.to_pil().convert("RGB")
            arr = cv2.cvtColor(np.array(pil_img), cv2.COLOR_RGB2BGR)
            label = f"{filename} (Sayfa {idx + 1}/{n_pages})" if n_pages > 1 else filename
            pages.append((label, arr))
            page.close()
        doc.close()
        return pages

    pil_img = Image.open(io.BytesIO(data))
    pil_img = ImageOps.exif_transpose(pil_img)
    if pil_img.mode == "RGBA":
        bg = Image.new("RGB", pil_img.size, (255, 255, 255))
        bg.paste(pil_img, mask=pil_img.split()[3])
        pil_img = bg
    else:
        pil_img = pil_img.convert("RGB")
    arr = cv2.cvtColor(np.array(pil_img), cv2.COLOR_RGB2BGR)
    return [(filename, arr)]


def apply_rotation(img_bgr: np.ndarray, rotation_deg: int) -> np.ndarray:
    rot = rotation_deg % 360
    if rot == 90:
        return cv2.rotate(img_bgr, cv2.ROTATE_90_CLOCKWISE)
    if rot == 180:
        return cv2.rotate(img_bgr, cv2.ROTATE_180)
    if rot == 270:
        return cv2.rotate(img_bgr, cv2.ROTATE_90_COUNTERCLOCKWISE)
    return img_bgr


def _order_quad_points(pts: np.ndarray) -> np.ndarray:
    pts = pts.reshape(4, 2).astype(np.float32)
    s = pts.sum(axis=1)
    d = np.diff(pts, axis=1).reshape(-1)
    tl = pts[np.argmin(s)]
    br = pts[np.argmax(s)]
    tr = pts[np.argmin(d)]
    bl = pts[np.argmax(d)]
    return np.array([tl, tr, br, bl], dtype=np.float32)


def _is_valid_homography(
    H: np.ndarray,
    src_shape: Tuple[int, int],
    dst_shape: Tuple[int, int],
    inlier_pts_dst: Optional[np.ndarray] = None,
) -> bool:
    if H is None or H.shape != (3, 3) or not np.all(np.isfinite(H)):
        return False
    if abs(np.linalg.det(H)) < 1e-10:
        return False
    try:
        H_inv = np.linalg.inv(H)
    except np.linalg.LinAlgError:
        return False

    dw, dh = dst_shape
    sw, sh = src_shape
    canon_corners = np.array(
        [[[90.0, 420.0]], [[1310.0, 420.0]], [[1310.0, 1808.0]], [[90.0, 1808.0]]],
        dtype=np.float32,
    )
    proj = cv2.perspectiveTransform(canon_corners, H_inv).reshape(4, 2)
    if not np.all(np.isfinite(proj)):
        return False
    if not cv2.isContourConvex(proj.astype(np.float32)):
        return False
    area = float(cv2.contourArea(proj.astype(np.float32)))
    img_area = float(sw * sh)
    if area < 0.08 * img_area or area > 2.2 * img_area:
        return False
    lens = [float(np.linalg.norm(proj[(i + 1) % 4] - proj[i])) for i in range(4)]
    if min(lens) < 0.15 * min(sw, sh) or max(lens) / (min(lens) + 1e-6) > 3.5:
        return False
    if inlier_pts_dst is not None and len(inlier_pts_dst) >= 4:
        xs = inlier_pts_dst[:, 0]
        ys = inlier_pts_dst[:, 1]
        if (xs.max() - xs.min()) < dw * 0.25 or (ys.max() - ys.min()) < dh * 0.25:
            return False
    return True


def _try_sift_align(img_bgr: np.ndarray, cw: int, ch: int) -> Optional[Tuple[np.ndarray, Dict[str, Any]]]:
    _, kp_ref, des_ref, _ = _get_ref_features()
    gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
    h, w = gray.shape[:2]

    max_dim = 1600.0
    scale = min(1.0, max_dim / max(h, w))
    small = cv2.resize(gray, (int(round(w * scale)), int(round(h * scale))), interpolation=cv2.INTER_AREA) if scale < 1.0 else gray

    clahe = cv2.createCLAHE(clipLimit=2.0, tileGridSize=(8, 8))
    small_eq = clahe.apply(small)

    sift = cv2.SIFT_create(nfeatures=5000)
    kp_src, des_src = sift.detectAndCompute(small_eq, None)
    if des_src is None or len(kp_src) < 15:
        return None

    matcher = cv2.BFMatcher(cv2.NORM_L2)
    matches_knn = matcher.knnMatch(des_src, des_ref, k=2)
    good = [p[0] for p in matches_knn if len(p) == 2 and p[0].distance < 0.72 * p[1].distance]
    if len(good) < 20:
        good = [p[0] for p in matches_knn if len(p) == 2 and p[0].distance < 0.78 * p[1].distance]
    if len(good) < 20:
        return None

    pts_src_all = np.float32([kp_src[m.queryIdx].pt for m in good]) / scale
    pts_dst_all = np.float32([kp_ref[m.trainIdx].pt for m in good])

    h_method = getattr(cv2, "USAC_MAGSAC", cv2.RANSAC)
    H_glob, mask = cv2.findHomography(
        pts_src_all.reshape(-1, 1, 2), pts_dst_all.reshape(-1, 1, 2), h_method, 4.5, maxIters=4000, confidence=0.999
    )
    if H_glob is None or mask is None:
        return None
    inlier_mask = mask.ravel().astype(bool)
    inliers = int(inlier_mask.sum())
    if inliers < 20:
        return None

    inlier_dst = pts_dst_all[inlier_mask]
    if not _is_valid_homography(H_glob, (w, h), (cw, ch), inlier_dst):
        return None

    warped = cv2.warpPerspective(
        img_bgr, H_glob, (cw, ch), flags=cv2.INTER_CUBIC, borderMode=cv2.BORDER_CONSTANT, borderValue=(255, 255, 255)
    )

    # Band 1 local SIFT homography (y ∈ [120, 690], anchored across full width by OPIA logo + QR code)
    # stitched into y=[0:680] so Table 1 stays flat even when paper curls vertically!
    band1_applied = False
    proj_all = cv2.perspectiveTransform(pts_src_all.reshape(-1, 1, 2), H_glob).reshape(-1, 2)
    rough_ok = np.linalg.norm(proj_all - pts_dst_all, axis=1) < 40.0
    p_src_r = pts_src_all[rough_ok]
    p_dst_r = pts_dst_all[rough_ok]
    sel1 = (p_dst_r[:, 1] >= 120.0) & (p_dst_r[:, 1] <= 690.0)
    if int(sel1.sum()) >= 15:
        H1, m1 = cv2.findHomography(
            p_src_r[sel1].reshape(-1, 1, 2), p_dst_r[sel1].reshape(-1, 1, 2), h_method, 3.0, confidence=0.999
        )
        if H1 is not None and m1 is not None and int(m1.sum()) >= 12:
            if _is_valid_homography(H1, (w, h), (cw, ch), p_dst_r[sel1][m1.ravel().astype(bool)]):
                w1 = cv2.warpPerspective(
                    img_bgr, H1, (cw, ch), flags=cv2.INTER_CUBIC, borderMode=cv2.BORDER_CONSTANT, borderValue=(255, 255, 255)
                )
                # Blend subtly along seam y=665..685 to look seamless
                seam_top, seam_bot = 665, 685
                warped[0:seam_top, :] = w1[0:seam_top, :]
                alpha = np.linspace(1.0, 0.0, seam_bot - seam_top, dtype=np.float32).reshape(-1, 1, 1)
                warped[seam_top:seam_bot, :] = np.clip(
                    w1[seam_top:seam_bot, :].astype(np.float32) * alpha
                    + warped[seam_top:seam_bot, :].astype(np.float32) * (1.0 - alpha),
                    0,
                    255,
                ).astype(np.uint8)
                band1_applied = True

    ratio = inliers / max(1, len(good))
    quality = min(99.9, round(100.0 * min(1.0, (inliers / 160.0) * 0.65 + ratio * 0.35), 1))
    inv_H = np.linalg.inv(H_glob)
    canon_outer = np.array([[[0, 0]], [[cw, 0]], [[cw, ch]], [[0, ch]]], dtype=np.float32)
    orig_quad = cv2.perspectiveTransform(canon_outer, inv_H).reshape(4, 2)
    form_outer = np.array([[[90, 420]], [[1310, 420]], [[1310, 1808]], [[90, 1808]]], dtype=np.float32)
    form_quad = cv2.perspectiveTransform(form_outer, inv_H).reshape(4, 2)

    warnings: List[str] = []
    if inliers < 45:
        warnings.append("Düşük özellik eşleşme sayısı — lütfen hizalamayı ve kutucukları kontrol edin.")

    return warped, {
        "method": "sift_band1" if band1_applied else "sift_homography",
        "inliers": inliers,
        "good_matches": len(good),
        "inlier_ratio": round(ratio, 3),
        "quality_pct": quality,
        "detected_corners": [[round(float(p[0]), 1), round(float(p[1]), 1)] for p in form_quad],
        "page_corners": [[round(float(p[0]), 1), round(float(p[1]), 1)] for p in orig_quad],
        "warnings": warnings,
    }


def _try_contour_align(img_bgr: np.ndarray, cw: int, ch: int) -> Optional[Tuple[np.ndarray, Dict[str, Any]]]:
    gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
    h, w = gray.shape[:2]
    blur = cv2.GaussianBlur(gray, (7, 7), 0)
    candidates: List[np.ndarray] = []
    for thr_mode in ("otsu", "canny"):
        if thr_mode == "otsu":
            _, mask = cv2.threshold(blur, 0, 255, cv2.THRESH_BINARY + cv2.THRESH_OTSU)
            mask = cv2.morphologyEx(mask, cv2.MORPH_CLOSE, np.ones((15, 15), np.uint8))
        else:
            edges = cv2.Canny(blur, 40, 130)
            mask = cv2.dilate(edges, np.ones((5, 5), np.uint8), iterations=1)
        cnts, _ = cv2.findContours(mask, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        for c in sorted(cnts, key=cv2.contourArea, reverse=True)[:4]:
            if cv2.contourArea(c) < 0.22 * w * h:
                continue
            peri = cv2.arcLength(c, True)
            for eps in (0.02, 0.03, 0.05):
                approx = cv2.approxPolyDP(c, eps * peri, True)
                if len(approx) == 4 and cv2.isContourConvex(approx):
                    candidates.append(_order_quad_points(approx))
                    break

    if not candidates:
        return None

    ref_gray, _, _, _ = _get_ref_features()
    ref_small = cv2.resize(ref_gray, (280, 396))
    best_warped = None
    best_corr = -1.0
    best_quad = None
    dst_quad = np.array([[0, 0], [cw, 0], [cw, ch], [0, ch]], dtype=np.float32)

    for quad in candidates:
        H = cv2.getPerspectiveTransform(quad, dst_quad)
        warped = cv2.warpPerspective(img_bgr, H, (cw, ch), flags=cv2.INTER_CUBIC, borderValue=(255, 255, 255))
        for deg in (0, 180):
            cand_w = apply_rotation(warped, deg)
            cg = cv2.cvtColor(cv2.resize(cand_w, (280, 396)), cv2.COLOR_BGR2GRAY)
            corr = float(cv2.matchTemplate(cg, ref_small, cv2.TM_CCOEFF_NORMED)[0, 0])
            if corr > best_corr:
                best_corr = corr
                best_warped = cand_w
                best_quad = quad

    if best_warped is None or best_corr < 0.15:
        return None

    refined = _try_sift_align(best_warped, cw, ch)
    if refined is not None:
        w2, meta2 = refined
        meta2["method"] = "contour+sift"
        meta2["warnings"].append("Sayfa kenarları üzerinden hizalandı ve ince ayar yapıldı.")
        return w2, meta2

    return best_warped, {
        "method": "contour_fallback",
        "inliers": 0,
        "good_matches": 0,
        "inlier_ratio": 0.0,
        "quality_pct": round(max(20.0, min(75.0, best_corr * 100.0)), 1),
        "detected_corners": [[round(float(p[0]), 1), round(float(p[1]), 1)] for p in best_quad],
        "page_corners": [[round(float(p[0]), 1), round(float(p[1]), 1)] for p in best_quad],
        "warnings": ["Yedek kenar hizalaması kullanıldı. Sonuç kayıksa 'Manuel 4 Köşe Hizala' aracını kullanın."],
    }


def align_to_canonical(
    img_bgr: np.ndarray,
    manual_corners: Optional[List[List[float]]] = None,
) -> Tuple[np.ndarray, Dict[str, Any]]:
    tpl = load_template()
    cw, ch = tpl["canonical_w"], tpl["canonical_h"]

    if manual_corners and len(manual_corners) == 4:
        quad = _order_quad_points(np.array(manual_corners, dtype=np.float32))
        t1_r = tpl["tables"]["table1"]["rect"]
        t3_r = tpl["tables"]["table3"]["rect"]
        dst_quad = np.array(
            [[t1_r[0], t1_r[1]], [t1_r[2], t1_r[1]], [t3_r[2], t3_r[3]], [t3_r[0], t3_r[3]]],
            dtype=np.float32,
        )
        H = cv2.getPerspectiveTransform(quad, dst_quad)
        warped = cv2.warpPerspective(img_bgr, H, (cw, ch), flags=cv2.INTER_CUBIC, borderValue=(255, 255, 255))
        return warped, {
            "method": "manual_corners",
            "inliers": 0,
            "good_matches": 0,
            "inlier_ratio": 1.0,
            "quality_pct": 85.0,
            "detected_corners": [[round(float(p[0]), 1), round(float(p[1]), 1)] for p in quad],
            "warnings": [],
        }

    sift_res = _try_sift_align(img_bgr, cw, ch)
    if sift_res is not None:
        return sift_res

    cnt_res = _try_contour_align(img_bgr, cw, ch)
    if cnt_res is not None:
        return cnt_res

    h, w = img_bgr.shape[:2]
    warped = cv2.resize(img_bgr, (cw, ch), interpolation=cv2.INTER_CUBIC)
    return warped, {
        "method": "unaligned_fallback",
        "inliers": 0,
        "good_matches": 0,
        "inlier_ratio": 0.0,
        "quality_pct": 10.0,
        "detected_corners": [[0.0, 0.0], [float(w), 0.0], [float(w), float(h)], [0.0, float(h)]],
        "warnings": [
            "Form otomatik hizalanamadı. Lütfen 'Döndür' veya 'Manuel 4 Köşe Hizala' aracını kullanın."
        ],
    }


def _snap_line_1d(energy: np.ndarray, expected: int, search_win: int = 8) -> Tuple[int, float]:
    n = len(energy)
    lo = max(0, expected - search_win)
    hi = min(n, expected + search_win + 1)
    if hi <= lo:
        return expected, 0.0
    seg = energy[lo:hi]
    dists = np.abs(np.arange(lo, hi) - expected)
    weighted = seg * (1.0 - 0.10 * (dists / max(1.0, float(search_win))))
    best_rel = int(np.argmax(weighted))
    best_val = float(seg[best_rel])
    if best_val <= 1.0:
        return expected, 0.0
    return lo + best_rel, best_val


def _build_hollow_tpl_14(side: int = 14) -> np.ndarray:
    """Create a tight hollow-square template matching the actual ~14x14 printed ☐ border."""
    tpl = np.full((side + 2, side + 2), 255, dtype=np.uint8)
    cv2.rectangle(tpl, (1, 1), (side, side), 45, thickness=2)
    return tpl


_HOLLOW_TPL_14 = _build_hollow_tpl_14(14)


def _micro_snap_box(
    gray: np.ndarray,
    x: int,
    y: int,
    bw: int,
    bh: int,
    max_shift: int = 4,
    min_corr: float = 0.42,
) -> Tuple[int, int]:
    """Refine top-left corner (x, y) using a 14x14 hollow square template so borders never drift inside ROI."""
    tpl = _HOLLOW_TPL_14
    th, tw = tpl.shape[:2]
    # Center the 14x14 template inside (bw, bh)
    cx = x + bw * 0.5
    cy = y + bh * 0.5
    exp_tl_x = int(round(cx - tw * 0.5))
    exp_tl_y = int(round(cy - th * 0.5))
    rx0 = max(0, exp_tl_x - max_shift)
    ry0 = max(0, exp_tl_y - max_shift)
    rx1 = min(gray.shape[1], exp_tl_x + tw + max_shift)
    ry1 = min(gray.shape[0], exp_tl_y + th + max_shift)
    roi = gray[ry0:ry1, rx0:rx1]
    if roi.shape[0] < th or roi.shape[1] < tw:
        return x, y
    res = cv2.matchTemplate(roi, tpl, cv2.TM_CCOEFF_NORMED)
    _, mv, _, ml = cv2.minMaxLoc(res)
    if mv < min_corr:
        return x, y
    new_cx = rx0 + ml[0] + tw * 0.5
    new_cy = ry0 + ml[1] + th * 0.5
    nx = int(round(new_cx - bw * 0.5))
    ny = int(round(new_cy - bh * 0.5))
    if abs(nx - x) <= max_shift and abs(ny - y) <= max_shift:
        return nx, ny
    return x, y


def _locate_likert_grid_cells(
    ink: np.ndarray,
    tpl: Dict[str, Any],
    tname: str,
    cw: int,
    ch: int,
) -> Tuple[List[int], Dict[int, List[int]]]:
    """Locate 6 vertical Likert dividers + cross-column smoothed per-column horizontal row lines."""
    ti = tpl["tables"][tname]
    ho = ti["h_lines"]
    vo = ti["likert_v_lines"]
    y0, y1 = max(0, ho[0] - 35), min(ch, ho[-1] + 40)

    # 1) Tilt-tolerant vertical opening + constrained dx preventing ±1 column (48px) jumps
    bin_ink = (ink[y0:y1, :] > 24.0).astype(np.uint8) * 255
    vl = cv2.morphologyEx(bin_ink, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (1, 22)))
    vp = vl.sum(axis=0).astype(np.float32) / 255.0
    vp_sm = cv2.GaussianBlur(vp.reshape(1, -1), (5, 1), 0).reshape(-1)

    v_rel = np.array(vo, dtype=np.float32) - vo[0]
    best_sc = -1e9
    best_cols = list(vo)
    for dx in range(-22, 25):
        for sc in (0.97, 0.985, 1.0, 1.015, 1.03, 1.045):
            xs = [int(round(vo[0] + dx + r * sc)) for r in v_rel]
            if xs[0] < 1010 or xs[-1] >= cw - 5:
                continue
            score = sum(float(vp_sm[x]) for x in xs)
            if score > best_sc:
                best_sc = score
                best_cols = xs

    sv: List[int] = []
    for x in best_cols:
        sx, val = _snap_line_1d(vp, x, search_win=5)
        sv.append(sx if val > (y1 - y0) * 0.12 else x)

    # 2) Independently per column c=0..4, comb-match horizontal row lines using 30th percentile
    h_rel = np.array(ho, dtype=np.float32) - ho[0]
    col_hps: Dict[int, np.ndarray] = {}
    col_hps_sm: Dict[int, np.ndarray] = {}
    col_dys: Dict[int, int] = {}
    col_best_ys: Dict[int, List[int]] = {}

    def _fit_col_comb(c_idx: int, dy_lo: int, dy_hi: int) -> Tuple[int, List[int]]:
        hp_sm = col_hps_sm[c_idx]
        best_hs = -1e9
        best_dy = 0
        best_ys = list(ho)
        for dy in range(dy_lo, dy_hi + 1):
            for sc in (0.975, 0.99, 1.0, 1.01, 1.025):
                ys = [int(round(ho[0] + dy + r * sc)) for r in h_rel]
                if ys[0] < 10 or ys[-1] >= ch - 10:
                    continue
                s = sum(float(hp_sm[y]) for y in ys)
                if s > best_hs:
                    best_hs = s
                    best_dy = dy
                    best_ys = ys
        return best_dy, best_ys

    for c in range(5):
        cx0, cx1 = max(0, sv[c] + 3), min(cw, sv[c + 1] - 3)
        if cx1 <= cx0:
            col_dys[c] = 0
            col_best_ys[c] = list(ho)
            col_hps[c] = np.zeros(ch, dtype=np.float32)
            col_hps_sm[c] = np.zeros(ch, dtype=np.float32)
            continue
        hp = np.percentile(ink[:, cx0:cx1], 30, axis=1).astype(np.float32)
        col_hps[c] = hp
        col_hps_sm[c] = cv2.GaussianBlur(hp.reshape(-1, 1), (1, 5), 0).reshape(-1)
        dy_c, ys_c = _fit_col_comb(c, -28, 32)
        col_dys[c] = dy_c
        col_best_ys[c] = ys_c

    # Cross-column smoothness guard prevents any single column from skipping a row
    med_dy = float(np.median([col_dys[c] for c in range(5)]))
    col_rows: Dict[int, List[int]] = {}
    for c in range(5):
        if abs(col_dys[c] - med_dy) > 10.0 and col_hps_sm[c].size > 0:
            lo = max(-28, int(round(med_dy)) - 10)
            hi = min(32, int(round(med_dy)) + 10)
            _, col_best_ys[c] = _fit_col_comb(c, lo, hi)
        hp = col_hps[c]
        sh: List[int] = []
        for y in col_best_ys[c]:
            sy, val = _snap_line_1d(hp, y, search_win=4)
            sh.append(sy if val > 18.0 else y)
        col_rows[c] = sh

    return sv, col_rows


def _localize_all_boxes(gray: np.ndarray, ink: np.ndarray, tpl: Dict[str, Any]) -> List[Dict[str, Any]]:
    cw, ch = tpl["canonical_w"], tpl["canonical_h"]

    # Table 1 horizontal row snapping (25th percentile across answer column rejects text & checkboxes!)
    t1_ho = tpl["tables"]["table1"]["h_lines"]
    hp1 = np.percentile(ink[:, 490:1280], 25, axis=1).astype(np.float32)
    t1_hs: List[int] = []
    for y in t1_ho:
        sy, val = _snap_line_1d(hp1, y, search_win=10)
        t1_hs.append(sy if val > 18.0 else y)

    # Tables 2 & 3 per-column comb grid locking
    g2_v, g2_rows = _locate_likert_grid_cells(ink, tpl, "table2", cw, ch)
    g3_v, g3_rows = _locate_likert_grid_cells(ink, tpl, "table3", cw, ch)

    localized: List[Dict[str, Any]] = []
    for b in tpl["checkboxes"]:
        bw, bh = int(b["w"]), int(b["h"])
        sec = int(b["section"])
        if sec == 1:
            qn = int(b["question_id"][1:]) - 1
            dy = int(round(0.5 * ((t1_hs[qn] - t1_ho[qn]) + (t1_hs[qn + 1] - t1_ho[qn + 1]))))
            x, y = int(b["x"]), int(b["y"]) + dy
            x, y = _micro_snap_box(gray, x, y, bw, bh, max_shift=5, min_corr=0.38)
            lcell = [int(b["cell_rect"][0]), int(t1_hs[qn]), int(b["cell_rect"][2]), int(t1_hs[qn + 1])]
        else:
            tn = "table2" if sec == 2 else "table3"
            sv, col_rows = (g2_v, g2_rows) if sec == 2 else (g3_v, g3_rows)
            qi = int(b["question_id"][1:]) - 1
            ri = tpl["tables"][tn]["item_row_indices"][qi]
            ci = int(b["option_index"])
            cx0, cx1 = sv[ci], sv[ci + 1]
            ry0, ry1 = col_rows[ci][ri], col_rows[ci][ri + 1]
            x = int(round(0.5 * (cx0 + cx1) - 0.5 * bw))
            y = int(round(0.5 * (ry0 + ry1) - 0.5 * bh))
            x, y = _micro_snap_box(gray, x, y, bw, bh, max_shift=3, min_corr=0.45)
            lcell = [int(cx0), int(ry0), int(cx1), int(ry1)]

        localized.append(
            {
                **b,
                "lx": x,
                "ly": y,
                "lw": bw,
                "lh": bh,
                "lcell": lcell,
            }
        )
    return localized


def _score_boxes(
    ink: np.ndarray,
    localized: List[Dict[str, Any]],
    page_ink_p95: float,
    dark_thr: float,
) -> List[Dict[str, Any]]:
    """Score all 134 checkboxes using a self-centering 9x9 min-window interior core + conservative outer-ring check."""
    ih, iw = ink.shape[:2]
    scored: List[Dict[str, Any]] = []
    win = 9
    half = win // 2

    for b in localized:
        x, y, w, h = int(b["lx"]), int(b["ly"]), int(b["lw"]), int(b["lh"])
        cx = int(round(x + w * 0.5))
        cy = int(round(y + h * 0.5))

        best_inner = 999.0
        best_fill = 0.0
        best_mean = 0.0
        for dy_s in range(-3, 4):
            for dx_s in range(-3, 4):
                x0 = max(0, cx + dx_s - half)
                y0 = max(0, cy + dy_s - half)
                x1 = min(iw, x0 + win)
                y1 = min(ih, y0 + win)
                patch = ink[y0:y1, x0:x1]
                if patch.size == 0:
                    continue
                fill = float(np.mean(patch > dark_thr))
                mean_n = float(np.mean(patch) / page_ink_p95)
                sc = 0.55 * fill + 0.45 * min(1.0, mean_n * 1.30)
                if sc < best_inner:
                    best_inner = sc
                    best_fill = fill
                    best_mean = mean_n

        inner_score = 0.0 if best_inner > 900.0 else best_inner
        outer_score = 0.0

        # Conservative outer-ring check for Tables 2 & 3 (catches circled checkboxes without blank false alarms)
        if b["section"] in (2, 3):
            cx0, cy0, cx1, cy1 = b["lcell"]
            ox0, oy0 = max(0, cx0 + 7), max(0, cy0 + 7)
            ox1, oy1 = min(iw, cx1 - 7), min(ih, cy1 - 7)
            if ox1 > ox0 and oy1 > oy0:
                patch = ink[oy0:oy1, ox0:ox1]
                mask = np.ones(patch.shape, dtype=bool)
                bx0_r = max(0, (x - 4) - ox0)
                by0_r = max(0, (y - 4) - oy0)
                bx1_r = min(patch.shape[1], (x + w + 4) - ox0)
                by1_r = min(patch.shape[0], (y + h + 4) - oy0)
                mask[by0_r:by1_r, bx0_r:bx1_r] = False
                ring = patch[mask]
                if ring.size > 20:
                    outer_fill = float(np.mean(ring > (dark_thr * 1.35)))
                    if outer_fill > 0.18:
                        outer_score = min(1.0, outer_fill * 1.8)

        combined = max(inner_score, 0.72 * inner_score + 0.45 * outer_score) if b["section"] in (2, 3) else inner_score
        final_score = float(np.clip(combined, 0.0, 1.0))

        scored.append(
            {
                "id": b["id"],
                "question_id": b["question_id"],
                "section": b["section"],
                "option_index": b["option_index"],
                "option_value": b["option_value"],
                "x": x,
                "y": y,
                "w": w,
                "h": h,
                "score": round(final_score, 4),
                "inner_fill": round(best_fill, 4),
                "inner_mean": round(best_mean, 4),
                "outer_score": round(outer_score, 4),
            }
        )
    return scored


def classify_answers(
    boxes: List[Dict[str, Any]],
    threshold: float = DEFAULT_THRESHOLD,
) -> Tuple[Dict[str, Any], Dict[str, Dict[str, Any]]]:
    by_q: Dict[str, List[Dict[str, Any]]] = {}
    for b in boxes:
        by_q.setdefault(b["question_id"], []).append(b)

    answers: Dict[str, Any] = {}
    status_map: Dict[str, Dict[str, Any]] = {}
    low_band_upper = threshold + 0.10

    for q in QUESTIONS:
        qid = q["id"]
        q_boxes = sorted(by_q.get(qid, []), key=lambda z: z["option_index"])
        marked = [b for b in q_boxes if b["score"] >= threshold]
        max_sc = max((b["score"] for b in q_boxes), default=0.0)

        if q["type"] == "multi":
            answers[qid] = [b["option_value"] for b in marked]
            if not marked:
                st = "empty"
            elif any(b["score"] < low_band_upper for b in marked):
                st = "low_confidence"
            else:
                st = "ok"
            status_map[qid] = {"status": st, "marked_count": len(marked), "max_score": round(max_sc, 3)}
        else:
            if len(marked) == 0:
                answers[qid] = None
                st = "empty"
            elif len(marked) == 1:
                chosen = marked[0]
                answers[qid] = chosen["option_value"]
                others = [b["score"] for b in q_boxes if b["id"] != chosen["id"]]
                second = max(others, default=0.0)
                if chosen["score"] < low_band_upper or (second >= threshold * 0.78 and chosen["score"] - second < 0.08):
                    st = "low_confidence"
                else:
                    st = "ok"
            else:
                top = sorted(marked, key=lambda z: z["score"], reverse=True)
                if top[0]["score"] >= 0.45 and top[0]["score"] - top[1]["score"] >= 0.28:
                    answers[qid] = top[0]["option_value"]
                    st = "low_confidence"
                else:
                    answers[qid] = top[0]["option_value"]
                    st = "conflict"
            status_map[qid] = {"status": st, "marked_count": len(marked), "max_score": round(max_sc, 3)}

    return answers, status_map


def process_image_bgr(
    img_bgr: np.ndarray,
    source_file: str = "upload.jpg",
    source_type: str = "optik_fotograf",
    threshold: float = DEFAULT_THRESHOLD,
    rotation_deg: int = 0,
    manual_corners: Optional[List[List[float]]] = None,
    scan_id: Optional[str] = None,
    save_artifacts: bool = True,
) -> Dict[str, Any]:
    tpl = load_template()
    cw, ch = tpl["canonical_w"], tpl["canonical_h"]
    rotated = apply_rotation(img_bgr, rotation_deg)
    warped_bgr, align_meta = align_to_canonical(rotated, manual_corners=manual_corners)

    gray = cv2.cvtColor(warped_bgr, cv2.COLOR_BGR2GRAY)
    ink, page_ink_p95, dark_thr = _compute_local_ink(gray, cw, ch)
    localized = _localize_all_boxes(gray, ink, tpl)
    scored_boxes = _score_boxes(ink, localized, page_ink_p95, dark_thr)
    answers, q_status = classify_answers(scored_boxes, threshold=threshold)

    if scan_id is None:
        scan_id = uuid.uuid4().hex[:16]

    orig_url = None
    warped_url = None
    if save_artifacts:
        SCANS_DIR.mkdir(parents=True, exist_ok=True)
        orig_path = SCANS_DIR / f"{scan_id}_orig.jpg"
        warped_path = SCANS_DIR / f"{scan_id}_warped.jpg"
        if not orig_path.exists():
            cv2.imwrite(str(orig_path), img_bgr, [cv2.IMWRITE_JPEG_QUALITY, 92])
        cv2.imwrite(str(warped_path), warped_bgr, [cv2.IMWRITE_JPEG_QUALITY, 90])
        orig_url = f"/scans/{scan_id}_orig.jpg"
        warped_url = f"/scans/{scan_id}_warped.jpg"

    n_ok = sum(1 for v in q_status.values() if v["status"] == "ok")
    n_low = sum(1 for v in q_status.values() if v["status"] == "low_confidence")
    n_conflict = sum(1 for v in q_status.values() if v["status"] == "conflict")
    n_empty = sum(1 for v in q_status.values() if v["status"] == "empty")

    return {
        "scan_id": scan_id,
        "source_file": source_file,
        "source_type": source_type,
        "rotation_deg": rotation_deg % 360,
        "threshold": round(float(threshold), 3),
        "canonical_w": cw,
        "canonical_h": ch,
        "orig_image_size": [int(img_bgr.shape[1]), int(img_bgr.shape[0])],
        "orig_image_url": orig_url,
        "warped_image_url": warped_url,
        "alignment": align_meta,
        "answers": answers,
        "question_status": q_status,
        "boxes": scored_boxes,
        "summary": {
            "total_questions": len(QUESTIONS),
            "ok": n_ok,
            "low_confidence": n_low,
            "conflict": n_conflict,
            "empty": n_empty,
            "needs_review": (n_low + n_conflict) > 0 or align_meta["quality_pct"] < 40,
            "sus_score": compute_sus_score(answers),
            "pedagogic_mean": compute_pedagogic_mean(answers),
        },
    }
