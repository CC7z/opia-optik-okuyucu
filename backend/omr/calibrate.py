"""Calibrate Opia TÜBİTAK 2204-A canonical form template from the attached blank photo.

Produces:
  - backend/omr/reference_canonical.png  (1400x1980 flat rectified reference image)
  - backend/omr/template_data.json       (exact table rects, grid lines, and 134 checkboxes)
  - assets/sample_filled_demo.jpg        (realistic filled photo projected back onto real blank photo)
  - verification overlays in SCRATCH_DIR (calibration_verify.png + zoomed crops of Tables 1/2/3)
"""

from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Dict, List, Optional, Tuple

import cv2
import numpy as np

from backend.schema import QUESTIONS

BASE_DIR = Path(__file__).resolve().parent.parent.parent
OMR_DIR = Path(__file__).resolve().parent
ASSETS_DIR = BASE_DIR / "assets"
BLANK_PHOTO_PATH = ASSETS_DIR / "sample_blank_photo.jpg"
CANON_REF_PATH = OMR_DIR / "reference_canonical.png"
TEMPLATE_JSON_PATH = OMR_DIR / "template_data.json"
DEMO_FILLED_PATH = ASSETS_DIR / "sample_filled_demo.jpg"

CANONICAL_W = 1400
CANONICAL_H = 1980

# Target orthogonal outer rectangle for the 3 stacked tables on the 1400x1980 canvas
DST_LEFT = 90.0
DST_RIGHT = 1310.0
DST_T1_TOP = 420.0
DST_T3_BOT = 1810.0


def _trace_horizontal_curve(
    hl_mask: np.ndarray,
    y_center: float,
    y_pad: int,
    x_start: int = 80,
    x_end: int = 655,
    step: int = 20,
    half_win: int = 10,
    deg: int = 2,
    fallback_curve: Optional[np.ndarray] = None,
) -> Tuple[np.ndarray, List[Tuple[float, float]]]:
    """Trace a gently curved horizontal table line and fit a polynomial y(x)."""
    h, w = hl_mask.shape[:2]
    xs: List[float] = []
    ys: List[float] = []
    for x in range(x_start, x_end, step):
        x0 = max(0, x - half_win)
        x1 = min(w, x + half_win)
        yc = float(np.polyval(fallback_curve, x)) if fallback_curve is not None else y_center
        y0 = max(0, int(round(yc)) - y_pad)
        y1 = min(h, int(round(yc)) + y_pad + 1)
        if y1 <= y0:
            continue
        prof = hl_mask[y0:y1, x0:x1].sum(axis=1) / 255.0
        mx = float(prof.max())
        if mx >= max(6.0, (x1 - x0) * 0.4):
            # Sub-pixel centroid around maximum
            idx = int(np.argmax(prof))
            lo = max(0, idx - 2)
            hi = min(len(prof), idx + 3)
            weights = prof[lo:hi]
            wy = float(np.sum(np.arange(lo, hi) * weights) / (np.sum(weights) + 1e-6))
            xs.append(float(x))
            ys.append(float(y0 + wy))

    if len(xs) < deg + 2:
        raise RuntimeError(f"Could not trace enough points around y={y_center}: found {len(xs)}")

    # Iterative outlier rejection
    x_arr = np.array(xs, dtype=np.float64)
    y_arr = np.array(ys, dtype=np.float64)
    inliers = np.ones(len(x_arr), dtype=bool)
    coeffs = np.polyfit(x_arr, y_arr, deg)
    for _ in range(3):
        pred = np.polyval(coeffs, x_arr)
        resid = np.abs(y_arr - pred)
        med = float(np.median(resid))
        thr = max(2.2, 2.5 * med)
        new_inliers = resid <= thr
        if new_inliers.sum() >= deg + 2:
            inliers = new_inliers
            coeffs = np.polyfit(x_arr[inliers], y_arr[inliers], deg)

    pts = list(zip(x_arr[inliers].tolist(), y_arr[inliers].tolist()))
    return coeffs, pts


def _trace_vertical_line(
    vl_mask: np.ndarray,
    x_approx: int,
    x_pad: int,
    y_start: int = 250,
    y_end: int = 900,
    step: int = 25,
    half_win: int = 12,
) -> np.ndarray:
    """Trace an outer vertical table border line and fit x(y) linear polynomial."""
    h, w = vl_mask.shape[:2]
    ys: List[float] = []
    xs: List[float] = []
    for y in range(y_start, y_end, step):
        y0 = max(0, y - half_win)
        y1 = min(h, y + half_win)
        x0 = max(0, x_approx - x_pad)
        x1 = min(w, x_approx + x_pad + 1)
        prof = vl_mask[y0:y1, x0:x1].sum(axis=0) / 255.0
        mx = float(prof.max())
        if mx >= (y1 - y0) * 0.4:
            idx = int(np.argmax(prof))
            lo = max(0, idx - 2)
            hi = min(len(prof), idx + 3)
            weights = prof[lo:hi]
            wx = float(np.sum(np.arange(lo, hi) * weights) / (np.sum(weights) + 1e-6))
            ys.append(float(y))
            xs.append(float(x0 + wx))

    y_arr = np.array(ys, dtype=np.float64)
    x_arr = np.array(xs, dtype=np.float64)
    coeffs = np.polyfit(y_arr, x_arr, 1)
    # Outlier rejection
    for _ in range(3):
        resid = np.abs(x_arr - np.polyval(coeffs, y_arr))
        thr = max(1.8, 2.5 * float(np.median(resid)))
        inl = resid <= thr
        if inl.sum() >= 5:
            coeffs = np.polyfit(y_arr[inl], x_arr[inl], 1)
    return coeffs


def _find_line_peaks(profile: np.ndarray, min_val: float, min_dist: int = 12) -> List[int]:
    """Find weighted peak centers along a 1D projection profile."""
    peaks: List[Tuple[int, float]] = []
    in_seg = False
    start = 0
    for i, v in enumerate(profile):
        if v >= min_val and not in_seg:
            in_seg = True
            start = i
        elif v < min_val and in_seg:
            in_seg = False
            seg = profile[start:i]
            rel = int(np.argmax(seg))
            p = start + rel
            # Weighted center inside segment
            lo = max(0, rel - 2)
            hi = min(len(seg), rel + 3)
            w = seg[lo:hi]
            pc = start + int(round(float(np.sum(np.arange(lo, hi) * w) / (np.sum(w) + 1e-6))))
            val = float(seg[rel])
            if not peaks or pc - peaks[-1][0] >= min_dist:
                peaks.append((pc, val))
            elif val > peaks[-1][1]:
                peaks[-1] = (pc, val)
    if in_seg:
        seg = profile[start:]
        rel = int(np.argmax(seg))
        val = float(seg[rel])
        pc = start + rel
        if not peaks or pc - peaks[-1][0] >= min_dist:
            peaks.append((pc, val))
        elif val > peaks[-1][1]:
            peaks[-1] = (pc, val)
    return [p[0] for p in peaks]


def rectify_blank_photo(img_bgr: np.ndarray) -> Tuple[np.ndarray, np.ndarray, np.ndarray, Dict[str, List[float]]]:
    """Smoothly uncurl the blank photo into a dead-flat 1400x1980 canonical reference image.

    Returns (canonical_bgr, map_x, map_y, info).
    """
    h, w = img_bgr.shape[:2]
    gray = cv2.cvtColor(img_bgr, cv2.COLOR_BGR2GRAY)
    adap = cv2.adaptiveThreshold(gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY_INV, 25, 9)
    hl = cv2.morphologyEx(adap, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (25, 1)))
    vl = cv2.morphologyEx(adap, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (1, 25)))

    # Locate outer vertical table borders (x_left(y) and x_right(y))
    # Table left border is near x=53..70, right border is near x=670..678 (avoiding paper edge at ~704 and inner col line at ~650)
    left_poly = _trace_vertical_line(vl, x_approx=62, x_pad=18, y_start=250, y_end=900, step=25)
    right_poly = _trace_vertical_line(vl, x_approx=674, x_pad=10, y_start=260, y_end=900, step=25)

    # Trace horizontal table outer boundary lines with initial mid-page estimates
    # Find the exact table outer top/bottom curves across the full width
    c_t1_top, pts_t1_top = _trace_horizontal_curve(hl, y_center=243, y_pad=14, x_start=80, x_end=655)
    c_t1_bot, pts_t1_bot = _trace_horizontal_curve(hl, y_center=348, y_pad=10, x_start=80, x_end=655)
    c_t2_top, pts_t2_top = _trace_horizontal_curve(hl, y_center=383, y_pad=8, x_start=80, x_end=655)
    c_t2_bot, pts_t2_bot = _trace_horizontal_curve(hl, y_center=711, y_pad=10, x_start=80, x_end=655)
    c_t3_top, pts_t3_top = _trace_horizontal_curve(hl, y_center=729, y_pad=8, x_start=80, x_end=655)
    c_t3_bot, pts_t3_bot = _trace_horizontal_curve(hl, y_center=915, y_pad=16, x_start=110, x_end=655)

    # Also trace strong internal lines (T2 header / section lines) to constrain y-spacing accurately
    curves = [c_t1_top, c_t1_bot, c_t2_top, c_t2_bot, c_t3_top, c_t3_bot]

    # Measure mean vertical positions at center (x=365) to set natural orthogonal canonical heights
    x_mid = 365.0
    y_mids = [float(np.polyval(c, x_mid)) for c in curves]
    # Scale factor from photo table width to canonical table width
    y_ref_mid = 0.5 * (y_mids[0] + y_mids[-1])
    w_mid = float(np.polyval(right_poly, y_ref_mid) - np.polyval(left_poly, y_ref_mid))
    scale_x = (DST_RIGHT - DST_LEFT) / w_mid
    # Maintain natural aspect ratio (table total height in canonical coords)
    raw_span_y = y_mids[-1] - y_mids[0]
    dst_span_y = min(DST_T3_BOT - DST_T1_TOP, raw_span_y * scale_x * 1.03)
    dst_t1_top = DST_T1_TOP
    dst_ys = [dst_t1_top + (ym - y_mids[0]) / raw_span_y * dst_span_y for ym in y_mids]

    # Piecewise-linear-in-y mapping of canonical row `yc` back to source photo curve interpolation parameter
    # Extrapolate header above T1_top using curve c_t1_top & footer below T3_bot using c_t3_bot
    def eval_source_y(yc: np.ndarray, xs_src: np.ndarray) -> np.ndarray:
        vals = np.stack([np.polyval(c, xs_src) for c in curves], axis=0)  # (6, W)
        out = np.empty_like(xs_src, dtype=np.float32)
        for col_i in range(len(yc)):
            pass
        # Vectorized: yc is (H, 1) -> broadcast to (H, W)
        return out

    # Build grid of canonical coordinates
    u = (np.arange(CANONICAL_W, dtype=np.float64) - DST_LEFT) / (DST_RIGHT - DST_LEFT)  # 0..1 inside table width
    # First compute approximate source x at each canonical y using linear vertical reference
    y_src_grid = np.empty((CANONICAL_H, CANONICAL_W), dtype=np.float32)
    x_src_grid = np.empty((CANONICAL_H, CANONICAL_W), dtype=np.float32)

    # First pass estimates source x via straight vertical lines interpolated by canonical y
    y_lin_mid = dst_ys[0] + (np.arange(CANONICAL_H, dtype=np.float64) - dst_ys[0]) * (
        (y_mids[-1] - y_mids[0]) / (dst_ys[-1] - dst_ys[0])
    )
    # Better: map each canonical row `yc` directly by interpolating curve coeffs!
    dst_ys_arr = np.array(dst_ys, dtype=np.float64)
    curve_arr = np.array(curves, dtype=np.float64)  # (6, 3)

    # Compute source curve coefficients for every canonical y row (piecewise linear between table boundaries)
    yc_vec = np.arange(CANONICAL_H, dtype=np.float64)
    # Linear slopes for top header and bottom footer extrapolation (preserve natural spacing)
    slope_top = (y_mids[1] - y_mids[0]) / (dst_ys[1] - dst_ys[0])
    slope_bot = (y_mids[5] - y_mids[4]) / (dst_ys[5] - dst_ys[4])

    for i, yc in enumerate(yc_vec):
        if yc <= dst_ys_arr[0]:
            # Extrapolate upward parallel to T1_top curve (mildly damping quadratic bow outside sheet)
            dy_src = (yc - dst_ys_arr[0]) * slope_top
            c_row = curve_arr[0].copy()
            c_row[2] += dy_src
        elif yc >= dst_ys_arr[-1]:
            dy_src = (yc - dst_ys_arr[-1]) * slope_bot
            c_row = curve_arr[-1].copy()
            c_row[2] += dy_src
        else:
            seg = int(np.searchsorted(dst_ys_arr, yc, side="right") - 1)
            seg = max(0, min(len(dst_ys_arr) - 2, seg))
            t = (yc - dst_ys_arr[seg]) / (dst_ys_arr[seg + 1] - dst_ys_arr[seg])
            c_row = (1.0 - t) * curve_arr[seg] + t * curve_arr[seg + 1]

        # Estimate y at mid to compute left/right x, then refine once using exact curve y
        y_est = float(np.polyval(c_row, x_mid))
        xl = float(np.polyval(left_poly, y_est))
        xr = float(np.polyval(right_poly, y_est))
        xs = xl + u * (xr - xl)
        ys = np.polyval(c_row, xs)
        # Refine x with exact ys
        xls = np.polyval(left_poly, ys)
        xrs = np.polyval(right_poly, ys)
        xs = xls + u * (xrs - xls)
        ys = np.polyval(c_row, xs)
        x_src_grid[i, :] = xs.astype(np.float32)
        y_src_grid[i, :] = ys.astype(np.float32)

    canonical = cv2.remap(
        img_bgr,
        x_src_grid,
        y_src_grid,
        interpolation=cv2.INTER_CUBIC,
        borderMode=cv2.BORDER_CONSTANT,
        borderValue=(248, 248, 248),
    )

    info = {
        "dst_ys": [round(float(v), 2) for v in dst_ys],
        "left_poly": [float(v) for v in left_poly],
        "right_poly": [float(v) for v in right_poly],
        "curves": [[float(v) for v in c] for c in curves],
        "raw_curve_points": {
            "t1_top": pts_t1_top,
            "t1_bot": pts_t1_bot,
            "t2_top": pts_t2_top,
            "t2_bot": pts_t2_bot,
            "t3_top": pts_t3_top,
            "t3_bot": pts_t3_bot,
        },
    }
    return canonical, x_src_grid, y_src_grid, info


def _build_hollow_square_template(side: int) -> np.ndarray:
    """Create a synthetic hollow square template (dark border, bright interior) for matching ☐."""
    tpl = np.full((side + 6, side + 6), 255, dtype=np.uint8)
    cv2.rectangle(tpl, (3, 3), (3 + side - 1, 3 + side - 1), 35, thickness=2)
    return tpl


def _estimate_checkbox_size(gray: np.ndarray, t3_col_lines: List[int], t3_row_lines: List[int]) -> int:
    """Estimate exact printed checkbox side length from Table 3 isolated cells."""
    sizes: List[int] = []
    for r in range(1, len(t3_row_lines) - 1):
        y0, y1 = t3_row_lines[r] + 3, t3_row_lines[r + 1] - 3
        for c in range(5):
            x0, x1 = t3_col_lines[c] + 3, t3_col_lines[c + 1] - 3
            roi = gray[y0:y1, x0:x1]
            if roi.size == 0:
                continue
            bw = cv2.adaptiveThreshold(roi, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY_INV, 15, 6)
            cnts, _ = cv2.findContours(bw, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
            for cnt in cnts:
                bx, by, bw_c, bh_c = cv2.boundingRect(cnt)
                if 11 <= bw_c <= 28 and 11 <= bh_c <= 28 and 0.75 <= bw_c / bh_c <= 1.33:
                    sizes.append(int(round(0.5 * (bw_c + bh_c))))
    if sizes:
        return int(round(float(np.median(sizes))))
    return 18


def _refine_checkbox_in_roi(
    gray: np.ndarray,
    x0: int,
    y0: int,
    x1: int,
    y1: int,
    tpl: np.ndarray,
    tpl_side: int,
) -> Tuple[int, int, int, int, float]:
    """Find best hollow-square checkbox inside [x0:x1, y0:y1] via NCC + contour snapping."""
    roi = gray[y0:y1, x0:x1]
    th, tw = tpl.shape[:2]
    if roi.shape[0] < th or roi.shape[1] < tw:
        cx = (x0 + x1 - tpl_side) // 2
        cy = (y0 + y1 - tpl_side) // 2
        return cx, cy, tpl_side, tpl_side, 0.0
    res = cv2.matchTemplate(roi, tpl, cv2.TM_CCOEFF_NORMED)
    _, max_val, _, max_loc = cv2.minMaxLoc(res)
    bx = x0 + max_loc[0] + 3
    by = y0 + max_loc[1] + 3

    # Fine-snap box bounds using connected component inside small neighborhood if clean
    sx0, sy0 = max(x0, bx - 4), max(y0, by - 4)
    sx1, sy1 = min(x1, bx + tpl_side + 4), min(y1, by + tpl_side + 4)
    sub = gray[sy0:sy1, sx0:sx1]
    if sub.size > 0:
        bw = cv2.adaptiveThreshold(sub, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY_INV, 15, 6)
        cnts, _ = cv2.findContours(bw, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
        best = None
        best_dist = 999.0
        for cnt in cnts:
            cx, cy, cw, ch = cv2.boundingRect(cnt)
            if tpl_side - 5 <= cw <= tpl_side + 6 and tpl_side - 5 <= ch <= tpl_side + 6 and 0.72 <= cw / ch <= 1.38:
                dist = abs((sx0 + cx) - bx) + abs((sy0 + cy) - by)
                if dist < best_dist:
                    best_dist = dist
                    best = (sx0 + cx, sy0 + cy, cw, ch)
        if best is not None:
            bx, by, w_c, h_c = best
            return int(bx), int(by), int(w_c), int(h_c), float(max_val)

    return int(bx), int(by), int(tpl_side), int(tpl_side), float(max_val)


def _find_table1_row_checkboxes(
    gray: np.ndarray,
    x0: int,
    x1: int,
    y0: int,
    y1: int,
    expected_count: int,
    tpl: np.ndarray,
    tpl_side: int,
) -> List[Tuple[int, int, int, int, float]]:
    """Detect exactly `expected_count` hollow checkboxes left-to-right in a Table 1 answer row."""
    # Restrict template match slightly away from horizontal table borders
    ry0 = y0 + 2
    ry1 = y1 - 2
    rx0 = x0 + 2
    rx1 = x1 - 4
    roi = gray[ry0:ry1, rx0:rx1]
    # Also test slight scale variation (Table 1 boxes are sometimes 1-2px smaller/same)
    best_map = None
    best_s = tpl_side
    best_score_sum = -1.0
    for s in [tpl_side - 2, tpl_side - 1, tpl_side, tpl_side + 1]:
        if s < 12:
            continue
        t = _build_hollow_square_template(s)
        if roi.shape[0] < t.shape[0] or roi.shape[1] < t.shape[1]:
            continue
        res = cv2.matchTemplate(roi, t, cv2.TM_CCOEFF_NORMED)
        # Collapse along y inside row keeping max response at each x
        max_per_x = res.max(axis=0)
        # Pick top expected_count peaks with NMS
        top = _nms_1d_peaks(max_per_x, expected_count, min_dist=max(24, s + 8))
        sc = sum(v for _, v in top)
        if len(top) == expected_count and sc > best_score_sum:
            best_score_sum = sc
            best_map = (res, t, s, top)
            best_s = s

    if best_map is None:
        # Fallback with lower min_dist
        t = _build_hollow_square_template(tpl_side)
        res = cv2.matchTemplate(roi, t, cv2.TM_CCOEFF_NORMED)
        max_per_x = res.max(axis=0)
        top = _nms_1d_peaks(max_per_x, expected_count, min_dist=20)
        best_map = (res, t, tpl_side, top)

    res, t, s, top_x_peaks = best_map
    boxes: List[Tuple[int, int, int, int, float]] = []
    # Sort peaks left-to-right
    for px, score in sorted(top_x_peaks, key=lambda kv: kv[0]):
        py = int(np.argmax(res[:, px]))
        bx = rx0 + px + 3
        by = ry0 + py + 3
        # Snap gently with connected component
        sx0, sy0 = max(rx0, bx - 4), max(ry0, by - 4)
        sx1, sy1 = min(rx1, bx + s + 4), min(ry1, by + s + 4)
        sub = gray[sy0:sy1, sx0:sx1]
        snapped = (int(bx), int(by), int(s), int(s))
        if sub.size > 0:
            bw = cv2.adaptiveThreshold(sub, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY_INV, 15, 6)
            cnts, _ = cv2.findContours(bw, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_SIMPLE)
            best_d = 999.0
            for cnt in cnts:
                cx, cy, cw, ch = cv2.boundingRect(cnt)
                if s - 5 <= cw <= s + 5 and s - 5 <= ch <= s + 5 and 0.72 <= cw / ch <= 1.38:
                    d = abs((sx0 + cx) - bx) + abs((sy0 + cy) - by)
                    if d < best_d:
                        best_d = d
                        snapped = (int(sx0 + cx), int(sy0 + cy), int(cw), int(ch))
        boxes.append((*snapped, float(score)))
    return boxes


def _nms_1d_peaks(arr: np.ndarray, k: int, min_dist: int = 24) -> List[Tuple[int, float]]:
    """Greedy non-maximum suppression to select top-k peaks from 1D array."""
    work = arr.copy().astype(np.float64)
    peaks: List[Tuple[int, float]] = []
    for _ in range(k):
        idx = int(np.argmax(work))
        val = float(work[idx])
        if val <= 0.12:
            break
        peaks.append((idx, val))
        lo = max(0, idx - min_dist)
        hi = min(len(work), idx + min_dist + 1)
        work[lo:hi] = -1.0
    return peaks


def _detect_grid_lines(
    gray: np.ndarray,
    x0: int,
    y0: int,
    x1: int,
    y1: int,
    expected_h: Optional[int] = None,
    min_h_ratio: float = 0.55,
    min_v_ratio: float = 0.55,
    h_kernel_len: int = 70,
    v_kernel_len: int = 40,
    min_h_dist: int = 20,
    min_v_dist: int = 25,
) -> Tuple[List[int], List[int]]:
    """Detect clean horizontal and vertical grid lines inside a table rectangle."""
    pad = 12
    rx0, ry0 = max(0, x0 - pad), max(0, y0 - pad)
    rx1, ry1 = min(gray.shape[1], x1 + pad), min(gray.shape[0], y1 + pad)
    roi = gray[ry0:ry1, rx0:rx1]
    adap = cv2.adaptiveThreshold(roi, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY_INV, 29, 6)
    hl = cv2.morphologyEx(adap, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (h_kernel_len, 1)))
    vl = cv2.morphologyEx(adap, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (1, v_kernel_len)))

    # Project horizontal lines strictly inside table width (exclude outer margins)
    hp = hl[:, pad:-pad].sum(axis=1) / 255.0
    h_thr = (x1 - x0) * min_h_ratio
    h_lines = [ry0 + p for p in _find_line_peaks(hp, h_thr, min_h_dist)]
    if expected_h and len(h_lines) != expected_h:
        # Gently adjust threshold to hit exact expected count
        for ratio in [0.45, 0.40, 0.35, 0.30, 0.25, 0.22, 0.18, 0.15, 0.65, 0.72]:
            cand = [ry0 + p for p in _find_line_peaks(hp, (x1 - x0) * ratio, min_h_dist)]
            if len(cand) == expected_h:
                h_lines = cand
                break

    vp = vl[pad:-pad, :].sum(axis=0) / 255.0
    v_thr = (y1 - y0) * min_v_ratio
    v_lines = [rx0 + p for p in _find_line_peaks(vp, v_thr, min_v_dist)]
    return h_lines, v_lines


def build_template(scratch_dir: Optional[Path] = None) -> Dict:
    """Run full calibration pipeline and save reference image, JSON template, and verification overlays."""
    blank_bgr = cv2.imread(str(BLANK_PHOTO_PATH))
    if blank_bgr is None:
        raise FileNotFoundError(f"Blank photo not found at {BLANK_PHOTO_PATH}")

    canonical_bgr, map_x, map_y, rect_info = rectify_blank_photo(blank_bgr)
    cv2.imwrite(str(CANON_REF_PATH), canonical_bgr)

    gray = cv2.cvtColor(canonical_bgr, cv2.COLOR_BGR2GRAY)
    dst_ys = rect_info["dst_ys"]
    x_left = int(round(DST_LEFT))
    x_right = int(round(DST_RIGHT))

    # Table vertical extents from rectified dst_ys
    t1_y0, t1_y1 = int(round(dst_ys[0])), int(round(dst_ys[1]))
    t2_y0, t2_y1 = int(round(dst_ys[2])), int(round(dst_ys[3]))
    t3_y0, t3_y1 = int(round(dst_ys[4])), int(round(dst_ys[5]))

    # Detect exact internal grid lines for all 3 tables
    t1_h, t1_v = _detect_grid_lines(
        gray, x_left, t1_y0, x_right, t1_y1, expected_h=6, min_h_ratio=0.50, min_v_ratio=0.50, v_kernel_len=35
    )
    t2_h, t2_v = _detect_grid_lines(
        gray, x_left, t2_y0, x_right, t2_y1, expected_h=18, min_h_ratio=0.50, min_v_ratio=0.50, v_kernel_len=80
    )
    t3_h, t3_v = _detect_grid_lines(
        gray,
        x_left,
        t3_y0,
        x_right,
        min(CANONICAL_H - 15, t3_y1 + 50),
        expected_h=12,
        min_h_ratio=0.25,
        min_v_ratio=0.45,
        h_kernel_len=45,
        v_kernel_len=60,
    )
    # If the KISIM 3 section underline (<=10px above Table 3 top border) was picked instead of table top, snap to true top
    if len(t3_h) == 12 and (t3_h[1] - t3_h[0]) > 31:
        sub = gray[t3_h[0] + 4 : t3_h[1] - 4, 150:1250].mean(axis=1)
        t3_h[0] = t3_h[0] + 4 + int(np.argmin(sub))

    print(f"T1 H ({len(t1_h)}): {t1_h}")
    print(f"T1 V ({len(t1_v)}): {t1_v}")
    print(f"T2 H ({len(t2_h)}): {t2_h}")
    print(f"T2 V ({len(t2_v)}): {t2_v}")
    print(f"T3 H ({len(t3_h)}): {t3_h}")
    print(f"T3 V ({len(t3_v)}): {t3_v}")

    # Guarantee 6 rightmost vertical lines for Likert columns 1..5 in T2 & T3
    def extract_likert_cols(v_lines: List[int], table_name: str) -> List[int]:
        if len(v_lines) >= 6:
            cols = v_lines[-6:]
            # Sanity check even spacing (~46-52 px)
            diffs = [cols[i + 1] - cols[i] for i in range(5)]
            if all(35 <= d <= 65 for d in diffs):
                return cols
        # Fallback: detect using lower threshold strictly inside right column zone [1020:1325]
        y_a, y_b = (t2_h[0], t2_h[-1]) if table_name == "T2" else (t3_h[0], t3_h[-1])
        roi = gray[y_a:y_b, 1020:1325]
        adap = cv2.adaptiveThreshold(roi, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY_INV, 25, 9)
        vl = cv2.morphologyEx(adap, cv2.MORPH_OPEN, cv2.getStructuringElement(cv2.MORPH_RECT, (1, 60)))
        vp = vl.sum(axis=0) / 255.0
        peaks = [1020 + p for p in _find_line_peaks(vp, (y_b - y_a) * 0.35, 30)]
        if len(peaks) >= 6:
            return peaks[-6:]
        # Final fallback: evenly divide rightmost interval [prev, right] into 5 columns
        right_edge = v_lines[-1] if v_lines else x_right
        left_edge = right_edge - 245
        return [int(round(left_edge + i * (right_edge - left_edge) / 5.0)) for i in range(6)]

    t2_likert_v = extract_likert_cols(t2_v, "T2")
    t3_likert_v = extract_likert_cols(t3_v, "T3")
    print(f"T2 Likert cols (6): {t2_likert_v}")
    print(f"T3 Likert cols (6): {t3_likert_v}")

    # Guarantee Table 1 inner vertical divider (between question text and answer options)
    if len(t1_v) >= 3:
        t1_left_x, t1_div_x, t1_right_x = t1_v[0], t1_v[1], t1_v[-1]
    else:
        t1_left_x, t1_div_x, t1_right_x = x_left, 467, x_right

    # Guarantee Table 1 has 6 horizontal lines
    if len(t1_h) != 6:
        raise RuntimeError(f"Expected 6 horizontal lines for Table 1, got {len(t1_h)}: {t1_h}")
    if len(t2_h) != 18:
        raise RuntimeError(f"Expected 18 horizontal lines for Table 2, got {len(t2_h)}: {t2_h}")
    if len(t3_h) != 12:
        raise RuntimeError(f"Expected 12 horizontal lines for Table 3, got {len(t3_h)}: {t3_h}")

    # Learn checkbox size from Table 3 cells and construct hollow square template
    cb_side = _estimate_checkbox_size(gray, t3_likert_v, t3_h)
    tpl = _build_hollow_square_template(cb_side)
    print(f"Estimated checkbox side: {cb_side}px")

    checkboxes: List[Dict] = []

    # 1) Table 1 checkboxes: 5 rows -> counts [2, 4, 9, 4, 5] = 24 checkboxes
    t1_questions = [q for q in QUESTIONS if q["section"] == 1]
    for row_idx, q in enumerate(t1_questions):
        ry0, ry1 = t1_h[row_idx], t1_h[row_idx + 1]
        expected_n = len(q["options"])
        found = _find_table1_row_checkboxes(gray, t1_div_x, t1_right_x, ry0, ry1, expected_n, tpl, cb_side)
        if len(found) != expected_n:
            raise RuntimeError(f"Table 1 row {row_idx+1} ({q['id']}): expected {expected_n} boxes, found {len(found)}")
        for opt_idx, (bx, by, bw, bh, score) in enumerate(found):
            checkboxes.append(
                {
                    "id": f"{q['id']}_{opt_idx}",
                    "question_id": q["id"],
                    "section": 1,
                    "option_index": opt_idx,
                    "option_value": q["options"][opt_idx],
                    "x": bx,
                    "y": by,
                    "w": bw,
                    "h": bh,
                    "cell_rect": [t1_div_x, ry0, t1_right_x, ry1],
                    "match_score": round(score, 3),
                }
            )

    # 2) Table 2 checkboxes: 12 item rows (skip header & section rows A, B, C, D)
    # Row indices between t2_h lines:
    # 0: table header ("No | Değerlendirme Maddesi | 1..5")
    # 1: section A header
    # 2..4: p1, p2, p3
    # 5: section B header
    # 6..8: p4, p5, p6
    # 9: section C header
    # 10..12: p7, p8, p9
    # 13: section D header
    # 14..16: p10, p11, p12
    t2_row_map = [2, 3, 4, 6, 7, 8, 10, 11, 12, 14, 15, 16]
    t2_questions = [q for q in QUESTIONS if q["section"] == 2]
    for q_idx, q in enumerate(t2_questions):
        r_idx = t2_row_map[q_idx]
        ry0, ry1 = t2_h[r_idx], t2_h[r_idx + 1]
        for c_idx in range(5):
            cx0, cx1 = t2_likert_v[c_idx], t2_likert_v[c_idx + 1]
            bx, by, bw, bh, score = _refine_checkbox_in_roi(
                gray, cx0 + 2, ry0 + 2, cx1 - 2, ry1 - 2, tpl, cb_side
            )
            checkboxes.append(
                {
                    "id": f"{q['id']}_{c_idx}",
                    "question_id": q["id"],
                    "section": 2,
                    "option_index": c_idx,
                    "option_value": c_idx + 1,
                    "x": bx,
                    "y": by,
                    "w": bw,
                    "h": bh,
                    "cell_rect": [cx0, ry0, cx1, ry1],
                    "match_score": round(score, 3),
                }
            )

    # 3) Table 3 checkboxes: 10 item rows (skip row 0 header)
    t3_questions = [q for q in QUESTIONS if q["section"] == 3]
    for q_idx, q in enumerate(t3_questions):
        r_idx = q_idx + 1
        ry0, ry1 = t3_h[r_idx], t3_h[r_idx + 1]
        for c_idx in range(5):
            cx0, cx1 = t3_likert_v[c_idx], t3_likert_v[c_idx + 1]
            bx, by, bw, bh, score = _refine_checkbox_in_roi(
                gray, cx0 + 2, ry0 + 2, cx1 - 2, ry1 - 2, tpl, cb_side
            )
            checkboxes.append(
                {
                    "id": f"{q['id']}_{c_idx}",
                    "question_id": q["id"],
                    "section": 3,
                    "option_index": c_idx,
                    "option_value": c_idx + 1,
                    "x": bx,
                    "y": by,
                    "w": bw,
                    "h": bh,
                    "cell_rect": [cx0, ry0, cx1, ry1],
                    "match_score": round(score, 3),
                }
            )

    assert len(checkboxes) == 134, f"Expected 134 checkboxes, got {len(checkboxes)}"

    # Report lowest template match scores so we spot any misalignments immediately
    low_matches = sorted(checkboxes, key=lambda b: b["match_score"])[:10]
    print("Lowest 10 match scores:")
    for b in low_matches:
        print(f"  {b['id']:8s} ({b['x']},{b['y']},{b['w']}x{b['h']}) score={b['match_score']}")

    template_data = {
        "canonical_w": CANONICAL_W,
        "canonical_h": CANONICAL_H,
        "checkbox_side_est": cb_side,
        "tables": {
            "table1": {
                "rect": [t1_left_x, t1_h[0], t1_right_x, t1_h[-1]],
                "h_lines": t1_h,
                "v_lines": [t1_left_x, t1_div_x, t1_right_x],
            },
            "table2": {
                "rect": [t2_v[0] if t2_v else x_left, t2_h[0], t2_likert_v[-1], t2_h[-1]],
                "h_lines": t2_h,
                "likert_v_lines": t2_likert_v,
                "item_row_indices": t2_row_map,
            },
            "table3": {
                "rect": [t3_v[0] if t3_v else x_left, t3_h[0], t3_likert_v[-1], t3_h[-1]],
                "h_lines": t3_h,
                "likert_v_lines": t3_likert_v,
                "item_row_indices": list(range(1, 11)),
            },
        },
        "checkboxes": checkboxes,
    }

    with open(TEMPLATE_JSON_PATH, "w", encoding="utf-8") as f:
        json.dump(template_data, f, ensure_ascii=False, indent=2)

    # Generate verification overlays
    if scratch_dir is not None:
        scratch_dir.mkdir(parents=True, exist_ok=True)
        _save_verification_overlays(canonical_bgr, blank_bgr, rect_info, template_data, scratch_dir)

    # Also build realistic filled demo photo mapped back onto the real blank photo
    _generate_demo_filled_photo(canonical_bgr, blank_bgr, map_x, map_y, template_data)

    return template_data


def _save_verification_overlays(
    canonical_bgr: np.ndarray,
    blank_bgr: np.ndarray,
    rect_info: Dict,
    template_data: Dict,
    scratch_dir: Path,
) -> None:
    # 1) Full canonical overlay
    vis = canonical_bgr.copy()
    for tname, tinfo in template_data["tables"].items():
        x0, y0, x1, y1 = tinfo["rect"]
        for y in tinfo["h_lines"]:
            cv2.line(vis, (x0, y), (x1, y), (220, 120, 20), 1)
        v_list = tinfo.get("likert_v_lines") or tinfo.get("v_lines") or []
        for x in v_list:
            cv2.line(vis, (x, y0), (x, y1), (220, 120, 20), 1)

    for b in template_data["checkboxes"]:
        x, y, w, h = b["x"], b["y"], b["w"], b["h"]
        cv2.rectangle(vis, (x, y), (x + w, y + h), (20, 180, 40), 2)
        # Draw inner scoring ROI (23% inset)
        pad = max(3, int(round(0.23 * min(w, h))))
        cv2.rectangle(vis, (x + pad, y + pad), (x + w - pad, y + h - pad), (0, 0, 255), 1)

    cv2.imwrite(str(scratch_dir / "calibration_verify.png"), vis)

    # 2) Zoomed crops for visual inspection
    t1_r = template_data["tables"]["table1"]["rect"]
    t2_r = template_data["tables"]["table2"]["rect"]
    t3_r = template_data["tables"]["table3"]["rect"]
    cv2.imwrite(
        str(scratch_dir / "calib_zoom_t1.png"),
        vis[max(0, t1_r[1] - 25) : t1_r[3] + 25, max(0, t1_r[0] - 20) : t1_r[2] + 20],
    )
    cv2.imwrite(
        str(scratch_dir / "calib_zoom_t2.png"),
        vis[max(0, t2_r[1] - 20) : t2_r[3] + 20, max(0, 990) : t2_r[2] + 25],
    )
    cv2.imwrite(
        str(scratch_dir / "calib_zoom_t3.png"),
        vis[max(0, t3_r[1] - 20) : t3_r[3] + 20, max(0, 990) : t3_r[2] + 25],
    )

    # 3) Traced border curves on raw blank photo
    raw_vis = blank_bgr.copy()
    for name, pts in rect_info["raw_curve_points"].items():
        for px, py in pts:
            cv2.circle(raw_vis, (int(round(px)), int(round(py))), 2, (0, 200, 0), -1)
    cv2.imwrite(str(scratch_dir / "calib_raw_curves.png"), raw_vis)


def draw_pen_mark(canvas_alpha: np.ndarray, box: Dict, style: str, rng: np.random.Generator, color=(35, 38, 95)):
    """Draw a realistic pen mark (check, cross, or filled) onto an ink mask & BGR overlay."""
    x, y, w, h = box["x"], box["y"], box["w"], box["h"]
    cx, cy = x + w * 0.5, y + h * 0.5
    jx = rng.uniform(-1.0, 1.0)
    jy = rng.uniform(-1.0, 1.0)
    thick = int(rng.choice([2, 3]))

    if style == "check":
        p1 = (int(round(x + w * 0.16 + jx)), int(round(y + h * 0.50 + jy)))
        p2 = (int(round(x + w * 0.43 + jx)), int(round(y + h * 0.80 + jy)))
        p3 = (int(round(x + w * 1.02 + jx)), int(round(y + h * 0.10 + jy)))
        cv2.line(canvas_alpha, p1, p2, 255, thick, cv2.LINE_AA)
        cv2.line(canvas_alpha, p2, p3, 255, thick, cv2.LINE_AA)
    elif style == "cross":
        pad = w * 0.14
        cv2.line(
            canvas_alpha,
            (int(round(x + pad + jx)), int(round(y + pad + jy))),
            (int(round(x + w - pad + jx)), int(round(y + h - pad + jy))),
            255,
            thick,
            cv2.LINE_AA,
        )
        cv2.line(
            canvas_alpha,
            (int(round(x + w - pad + jx)), int(round(y + pad + jy))),
            (int(round(x + pad + jx)), int(round(y + h - pad + jy))),
            255,
            thick,
            cv2.LINE_AA,
        )
    else:  # fill / scribble
        pad = max(2, int(round(w * 0.18)))
        cv2.rectangle(canvas_alpha, (x + pad, y + pad), (x + w - pad, y + h - pad), 255, -1)


DEMO_ANSWERS = {
    "q1": "Evet, onaylıyorum.",
    "q2": "Devlet Fen Lisesi",
    "q3": "10.",
    "q4": "Fizik",
    "q5": ["GeoGebra", "EBA / OGM Materyal"],
    "p1": 5, "p2": 4, "p3": 5,
    "p4": 5, "p5": 4, "p6": 4,
    "p7": 5, "p8": 5, "p9": 4,
    "p10": 5, "p11": 5, "p12": 4,
    "s1": 5, "s2": 1, "s3": 4, "s4": 2, "s5": 5,
    "s6": 1, "s7": 5, "s8": 2, "s9": 4, "s10": 1,
}


def _generate_demo_filled_photo(
    canonical_bgr: np.ndarray,
    blank_bgr: np.ndarray,
    map_x: np.ndarray,
    map_y: np.ndarray,
    template_data: Dict,
) -> None:
    """Project realistic blue-ink checkmarks onto the original blank photo for 1-click demo testing."""
    rng = np.random.default_rng(2204)
    ink_mask = np.zeros((CANONICAL_H, CANONICAL_W), dtype=np.uint8)
    for b in template_data["checkboxes"]:
        qid = b["question_id"]
        target = DEMO_ANSWERS.get(qid)
        selected = False
        if isinstance(target, list):
            selected = b["option_value"] in target
        else:
            selected = b["option_value"] == target
        if selected:
            style = str(rng.choice(["check", "cross", "check"]))
            draw_pen_mark(ink_mask, b, style, rng)

    # Splat canonical ink mask onto original blank photo coords using exact inverse lookup via forward map
    bh, bw = blank_bgr.shape[:2]
    photo_ink = np.zeros((bh, bw), dtype=np.float32)
    photo_wt = np.zeros((bh, bw), dtype=np.float32)

    ys, xs = np.nonzero(ink_mask > 0)
    vals = ink_mask[ys, xs].astype(np.float32) / 255.0
    dst_x = np.round(map_x[ys, xs]).astype(np.int32)
    dst_y = np.round(map_y[ys, xs]).astype(np.int32)
    valid = (dst_x >= 0) & (dst_x < bw) & (dst_y >= 0) & (dst_y < bh)
    np.add.at(photo_ink, (dst_y[valid], dst_x[valid]), vals[valid])
    np.add.at(photo_wt, (dst_y[valid], dst_x[valid]), 1.0)
    # Normalize overlapping canonical samples
    alpha = np.where(photo_wt > 0, np.clip(photo_ink / np.maximum(photo_wt, 1.0) * 1.15, 0.0, 0.92), 0.0)
    alpha = cv2.GaussianBlur(alpha, (3, 3), 0.5)

    # Dark blue ballpoint ink color modulated by local paper brightness (realistic lighting)
    out = blank_bgr.astype(np.float32)
    lum = (out.mean(axis=2, keepdims=True) / 220.0).clip(0.55, 1.15)
    pen_bgr = np.array([105.0, 42.0, 28.0], dtype=np.float32).reshape(1, 1, 3) * lum
    out = out * (1.0 - alpha[:, :, None]) + pen_bgr * alpha[:, :, None]
    out_u8 = np.clip(out, 0, 255).astype(np.uint8)
    cv2.imwrite(str(DEMO_FILLED_PATH), out_u8, [cv2.IMWRITE_JPEG_QUALITY, 94])


if __name__ == "__main__":
    import sys
    scratch = Path(
        "/home/antigravity/.gemini/jetski/brain/v1/default/jetski_remote_agents_3p_devbox/8b04a5c3-36ec-4ccf-a2e5-197a9a889f94/scratch"
    )
    if len(sys.argv) > 1:
        scratch = Path(sys.argv[1])
    build_template(scratch_dir=scratch)
    print("Calibration complete!")
