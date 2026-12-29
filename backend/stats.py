"""Statistical analytics engine for Opia TÜBİTAK 2204-A student survey."""

from __future__ import annotations

import math
import statistics
from typing import Any, Dict, List, Optional

from backend.schema import (
    DIMENSIONS,
    LIKERT_LABELS,
    PEDAGOGIC_IDS,
    QUESTION_MAP,
    QUESTIONS,
    SUS_IDS,
    coerce_likert,
    compute_pedagogic_mean,
    compute_sus_score,
    sus_grade_and_label,
)


def _mean_sd_med(values: List[float]) -> Dict[str, Optional[float]]:
    if not values:
        return {"mean": None, "sd": None, "median": None, "min": None, "max": None}
    n = len(values)
    mean_v = sum(values) / n
    sd_v = statistics.stdev(values) if n >= 2 else 0.0
    med_v = statistics.median(values)
    return {
        "mean": round(mean_v, 2),
        "sd": round(sd_v, 2),
        "median": round(med_v, 2),
        "min": round(min(values), 2),
        "max": round(max(values), 2),
    }


def cronbach_alpha(matrix: List[List[float]]) -> Optional[float]:
    """Compute Cronbach's alpha over complete respondent rows (N x K). Returns None if insufficient data/variance."""
    if len(matrix) < 2:
        return None
    k = len(matrix[0])
    if k < 2:
        return None
    n = len(matrix)
    item_vars = []
    for j in range(k):
        col = [row[j] for row in matrix]
        item_vars.append(statistics.variance(col))
    totals = [sum(row) for row in matrix]
    total_var = statistics.variance(totals)
    if total_var <= 1e-12:
        return None
    alpha = (k / (k - 1.0)) * (1.0 - (sum(item_vars) / total_var))
    if not math.isfinite(alpha):
        return None
    return round(alpha, 3)


def _item_distribution(responses: List[Dict[str, Any]], qid: str) -> Dict[str, Any]:
    q = QUESTION_MAP[qid]
    counts = {1: 0, 2: 0, 3: 0, 4: 0, 5: 0}
    vals: List[float] = []
    for r in responses:
        v = coerce_likert(r["answers"].get(qid))
        if v is not None:
            counts[v] += 1
            vals.append(float(v))
    n = len(vals)
    pcts = {k: round((counts[k] / n) * 100.0, 1) if n else 0.0 for k in range(1, 6)}
    stats_v = _mean_sd_med(vals)
    agree_pct = round(((counts[4] + counts[5]) / n) * 100.0, 1) if n else 0.0
    disagree_pct = round(((counts[1] + counts[2]) / n) * 100.0, 1) if n else 0.0
    return {
        "id": qid,
        "number": q["number"],
        "label": q["label"],
        "short_label": q.get("short_label", qid),
        "dimension": q.get("dimension"),
        "polarity": q.get("polarity", "positive"),
        "n": n,
        "counts": counts,
        "percentages": pcts,
        "mean": stats_v["mean"],
        "sd": stats_v["sd"],
        "median": stats_v["median"],
        "agree_pct": agree_pct,
        "disagree_pct": disagree_pct,
    }


def _demographic_distribution(responses: List[Dict[str, Any]], qid: str) -> Dict[str, Any]:
    q = QUESTION_MAP[qid]
    counts: Dict[str, int] = {opt: 0 for opt in q["options"]}
    answered = 0
    total_selections = 0
    for r in responses:
        val = r["answers"].get(qid)
        if q["type"] == "multi":
            if isinstance(val, list) and len(val) > 0:
                answered += 1
                for opt in val:
                    if opt in counts:
                        counts[opt] += 1
                        total_selections += 1
        else:
            if val in counts:
                counts[val] += 1
                answered += 1
                total_selections += 1

    total_n = len(responses)
    denom = answered if q["type"] != "multi" else max(1, answered)
    items = []
    for opt in q["options"]:
        c = counts[opt]
        pct_ans = round((c / denom) * 100.0, 1) if answered else 0.0
        pct_all = round((c / total_n) * 100.0, 1) if total_n else 0.0
        items.append({"option": opt, "count": c, "pct": pct_ans, "pct_of_all": pct_all})

    return {
        "id": qid,
        "number": q["number"],
        "label": q["label"],
        "short_label": q.get("short_label", qid),
        "type": q["type"],
        "answered": answered,
        "missing": total_n - answered,
        "avg_selections": round(total_selections / answered, 2) if (q["type"] == "multi" and answered) else None,
        "items": items,
    }


def _crosstab_by(responses: List[Dict[str, Any]], group_fn, options_order: Optional[List[str]] = None) -> List[Dict[str, Any]]:
    groups: Dict[str, List[Dict[str, Any]]] = {}
    for r in responses:
        g = group_fn(r)
        if not g:
            g = "Belirtilmedi"
        groups.setdefault(g, []).append(r)

    keys = list(groups.keys())
    if options_order:
        keys = [k for k in options_order if k in groups] + [k for k in keys if k not in options_order]

    rows = []
    for k in keys:
        grp = groups[k]
        ped_vals = [compute_pedagogic_mean(r["answers"]) for r in grp]
        ped_vals = [v for v in ped_vals if v is not None]
        sus_vals = [compute_sus_score(r["answers"]) for r in grp]
        sus_vals = [v for v in sus_vals if v is not None]
        p_st = _mean_sd_med(ped_vals)
        s_st = _mean_sd_med(sus_vals)
        rows.append(
            {
                "group": k,
                "n": len(grp),
                "pedagogic_n": len(ped_vals),
                "pedagogic_mean": p_st["mean"],
                "pedagogic_sd": p_st["sd"],
                "sus_n": len(sus_vals),
                "sus_mean": s_st["mean"],
                "sus_sd": s_st["sd"],
                "sus_grade": sus_grade_and_label(s_st["mean"])["grade"] if s_st["mean"] is not None else "-",
            }
        )
    return rows


def compute_stats(responses: List[Dict[str, Any]]) -> Dict[str, Any]:
    """Compute comprehensive survey analytics from filtered response dicts."""
    total_n = len(responses)
    source_counts = {
        "optik_tarama": sum(1 for r in responses if r["source"] == "optik_tarama"),
        "optik_fotograf": sum(1 for r in responses if r["source"] == "optik_fotograf"),
        "google_forms": sum(1 for r in responses if r["source"] == "google_forms"),
        "manuel": sum(1 for r in responses if r["source"] == "manuel"),
    }
    optik_total = source_counts["optik_tarama"] + source_counts["optik_fotograf"]

    consent_yes = sum(1 for r in responses if r["answers"].get("q1") == "Evet, onaylıyorum.")
    consent_no = sum(1 for r in responses if r["answers"].get("q1") == "Hayır, katılmak istemiyorum.")
    consent_pct = round((consent_yes / total_n) * 100.0, 1) if total_n else 0.0

    # Kısım 2 overall & Cronbach's alpha
    ped_row_means = [compute_pedagogic_mean(r["answers"]) for r in responses]
    ped_row_means = [v for v in ped_row_means if v is not None]
    ped_overall = _mean_sd_med(ped_row_means)

    ped_complete_matrix: List[List[float]] = []
    for r in responses:
        vals = [coerce_likert(r["answers"].get(qid)) for qid in PEDAGOGIC_IDS]
        if all(v is not None for v in vals):
            ped_complete_matrix.append([float(v) for v in vals])
    ped_alpha = cronbach_alpha(ped_complete_matrix)

    # Kısım 3 SUS scores & Cronbach's alpha (reverse-score negative even items BEFORE alpha!)
    sus_scores = [compute_sus_score(r["answers"]) for r in responses]
    sus_scores = [v for v in sus_scores if v is not None]
    sus_overall = _mean_sd_med(sus_scores)
    sus_meta = sus_grade_and_label(sus_overall["mean"])

    sus_complete_matrix: List[List[float]] = []
    for r in responses:
        row_rev: List[float] = []
        ok = True
        for qid in SUS_IDS:
            v = coerce_likert(r["answers"].get(qid))
            if v is None:
                ok = False
                break
            pol = QUESTION_MAP[qid]["polarity"]
            row_rev.append(float(v if pol == "positive" else 6 - v))
        if ok:
            sus_complete_matrix.append(row_rev)
    sus_alpha = cronbach_alpha(sus_complete_matrix)

    # Demographics (Kısım 1)
    demographics = [_demographic_distribution(responses, qid) for qid in ["q1", "q2", "q3", "q4", "q5"]]

    # Kısım 2 items & sub-dimensions
    ped_items = [_item_distribution(responses, qid) for qid in PEDAGOGIC_IDS]
    dimensions_out = []
    for dim in DIMENSIONS:
        dim_vals = []
        for r in responses:
            vs = [coerce_likert(r["answers"].get(qid)) for qid in dim["items"]]
            present = [v for v in vs if v is not None]
            if present:
                dim_vals.append(sum(present) / len(present))
        st = _mean_sd_med(dim_vals)
        dimensions_out.append(
            {
                "code": dim["code"],
                "title": dim["title"],
                "short_title": dim["short_title"],
                "items": dim["items"],
                "n": len(dim_vals),
                "mean": st["mean"],
                "sd": st["sd"],
                "median": st["median"],
            }
        )

    # Kısım 3 SUS histogram (10 bins: 0-10, 10-20, ..., 90-100) & per-item breakdown
    sus_bins = []
    for b_start in range(0, 100, 10):
        b_end = b_start + 10
        if b_end == 100:
            cnt = sum(1 for s in sus_scores if b_start <= s <= 100)
        else:
            cnt = sum(1 for s in sus_scores if b_start <= s < b_end)
        sus_bins.append({"range": f"{b_start}–{b_end}", "start": b_start, "end": b_end, "count": cnt})

    sus_items = [_item_distribution(responses, qid) for qid in SUS_IDS]

    # Cross-tab comparisons
    source_labels = {
        "optik_tarama": "Optik (Taranmış)",
        "optik_fotograf": "Optik (Fotoğraf)",
        "google_forms": "Google Forms",
        "manuel": "Manuel",
    }
    crosstabs = {
        "institution": _crosstab_by(responses, lambda r: r["answers"].get("q2"), QUESTION_MAP["q2"]["options"]),
        "grade": _crosstab_by(responses, lambda r: r["answers"].get("q3"), QUESTION_MAP["q3"]["options"]),
        "module": _crosstab_by(responses, lambda r: r["answers"].get("q4"), QUESTION_MAP["q4"]["options"]),
        "source": _crosstab_by(
            responses,
            lambda r: "Optik Okuyucu" if r["source"] in ("optik_tarama", "optik_fotograf") else source_labels.get(r["source"], r["source"]),
            ["Optik Okuyucu", "Google Forms", "Manuel"],
        ),
    }

    return {
        "likert_labels": LIKERT_LABELS,
        "overview": {
            "total_responses": total_n,
            "optik_total": optik_total,
            "source_counts": source_counts,
            "consent_yes": consent_yes,
            "consent_no": consent_no,
            "consent_pct": consent_pct,
            "pedagogic": {
                **ped_overall,
                "valid_n": len(ped_row_means),
                "complete_n": len(ped_complete_matrix),
                "cronbach_alpha": ped_alpha,
            },
            "sus": {
                **sus_overall,
                "valid_n": len(sus_scores),
                "grade": sus_meta["grade"],
                "adjective": sus_meta["adjective"],
                "acceptability": sus_meta["acceptability"],
                "cronbach_alpha": sus_alpha,
            },
        },
        "demographics": demographics,
        "pedagogic": {
            "dimensions": dimensions_out,
            "items": ped_items,
        },
        "sus": {
            "histogram": sus_bins,
            "items": sus_items,
            "scores": sus_scores,
        },
        "crosstabs": crosstabs,
    }
