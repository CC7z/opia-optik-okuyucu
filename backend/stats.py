"""Comprehensive statistical & psychometric analytics engine for Opia TÜBİTAK 2204-A student survey.

Pure-stdlib math (zero SciPy dependency) so Python and Android Kotlin produce identical results:
  - Descriptive stats with 95% CI, skewness, excess kurtosis, quartiles & Tukey box-plot fences
  - Psychometrics: Cronbach's alpha (+ George & Mallery label), alpha-if-deleted, item-total r,
    SUS Usability vs Learnability subscales (Lewis & Sauro 2009)
  - Reverse-item & careless/random-response analysis (before vs after reliability)
  - Inferential tests: One-sample t-test (vs SUS=68 & Likert=3), Spearman/Pearson correlation matrix,
    Kruskal-Wallis H test across groups, Mann-Whitney U test (Optik vs Google Forms), OLS regression
"""

from __future__ import annotations

import math
import statistics
from typing import Any, Callable, Dict, List, Optional, Tuple

from backend.quality import (
    POSITIVE_SUS_IDS,
    REVERSE_ITEM_IDS,
    analyze_response_quality,
    get_reverse_items_meta,
)
from backend.schema import (
    DIMENSIONS,
    LIKERT_LABELS,
    PEDAGOGIC_IDS,
    QUESTION_MAP,
    SUS_IDS,
    coerce_likert,
    compute_pedagogic_mean,
    compute_sus_score,
    sus_grade_and_label,
)

# Two-tailed t critical values for 95% CI (alpha = 0.05) for df = 1..30
_T_CRIT_95 = [
    12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228,
    2.201, 2.179, 2.160, 2.145, 2.131, 2.120, 2.110, 2.101, 2.093, 2.086,
    2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042,
]


def _t_crit_95(df: int) -> float:
    if df <= 0:
        return 1.96
    if df <= 30:
        return _T_CRIT_95[df - 1]
    # Cornish-Fisher approximation for df > 30
    z = 1.959964
    return z + (z**3 + z) / (4.0 * df) + (5 * z**5 + 16 * z**3 + 3 * z) / (96.0 * df * df)


def _betacf(a: float, b: float, x: float) -> float:
    """Continued fraction for incomplete beta function I_x(a, b) (Lentz's method)."""
    max_iter = 200
    eps = 3e-12
    fpmin = 1e-30
    qab = a + b
    qap = a + 1.0
    qam = a - 1.0
    c = 1.0
    d = 1.0 - qab * x / qap
    if abs(d) < fpmin:
        d = fpmin
    d = 1.0 / d
    h = d
    for m in range(1, max_iter + 1):
        m2 = 2 * m
        aa = m * (b - m) * x / ((qam + m2) * (a + m2))
        d = 1.0 + aa * d
        if abs(d) < fpmin:
            d = fpmin
        c = 1.0 + aa / c
        if abs(c) < fpmin:
            c = fpmin
        d = 1.0 / d
        h *= d * c
        aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
        d = 1.0 + aa * d
        if abs(d) < fpmin:
            d = fpmin
        c = 1.0 + aa / c
        if abs(c) < fpmin:
            c = fpmin
        d = 1.0 / d
        delta = d * c
        h *= delta
        if abs(delta - 1.0) < eps:
            break
    return h


def _reg_inc_beta(a: float, b: float, x: float) -> float:
    if x <= 0.0:
        return 0.0
    if x >= 1.0:
        return 1.0
    bt = math.exp(
        math.lgamma(a + b) - math.lgamma(a) - math.lgamma(b) + a * math.log(x) + b * math.log(1.0 - x)
    )
    if x < (a + 1.0) / (a + b + 2.0):
        return bt * _betacf(a, b, x) / a
    return 1.0 - bt * _betacf(b, a, 1.0 - x) / b


def _t_two_tailed_p(t_val: float, df: int) -> float:
    if df <= 0 or not math.isfinite(t_val):
        return 1.0
    x = df / (df + t_val * t_val)
    p = _reg_inc_beta(df / 2.0, 0.5, x)
    return max(0.0, min(1.0, p))


def _chi2_upper_p(chi2: float, df: int) -> float:
    """Regularized upper incomplete gamma Q(df/2, chi2/2) for chi-square p-value."""
    if df <= 0 or chi2 <= 0.0 or not math.isfinite(chi2):
        return 1.0
    a = df / 2.0
    x = chi2 / 2.0
    gln = math.lgamma(a)
    if x < a + 1.0:
        # Series representation for P(a, x), then Q = 1 - P
        ap = a
        s = 1.0 / a
        delta = s
        for _ in range(200):
            ap += 1.0
            delta *= x / ap
            s += delta
            if abs(delta) < abs(s) * 1e-12:
                break
        p_low = s * math.exp(-x + a * math.log(x) - gln)
        return max(0.0, min(1.0, 1.0 - p_low))
    # Continued fraction for Q(a, x)
    b = x + 1.0 - a
    c = 1.0 / 1e-30
    d = 1.0 / b
    h = d
    for i in range(1, 200):
        an = -i * (i - a)
        b += 2.0
        d = an * d + b
        if abs(d) < 1e-30:
            d = 1e-30
        c = b + an / c
        if abs(c) < 1e-30:
            c = 1e-30
        d = 1.0 / d
        delta = d * c
        h *= delta
        if abs(delta - 1.0) < 1e-12:
            break
    q = math.exp(-x + a * math.log(x) - gln) * h
    return max(0.0, min(1.0, q))


def _z_two_tailed_p(z: float) -> float:
    if not math.isfinite(z):
        return 1.0
    return max(0.0, min(1.0, math.erfc(abs(z) / math.sqrt(2.0))))


def _quantile(sorted_vals: List[float], q: float) -> float:
    n = len(sorted_vals)
    if n == 0:
        return 0.0
    if n == 1:
        return sorted_vals[0]
    pos = q * (n - 1)
    lo = int(math.floor(pos))
    hi = min(n - 1, lo + 1)
    frac = pos - lo
    return sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac


def _full_desc(values: List[float]) -> Dict[str, Any]:
    if not values:
        return {
            "n": 0, "mean": None, "sd": None, "se": None, "median": None,
            "min": None, "max": None, "q1": None, "q3": None, "iqr": None,
            "ci95_low": None, "ci95_high": None, "skewness": None, "kurtosis": None,
            "whisker_low": None, "whisker_high": None, "outliers": [],
        }
    n = len(values)
    sv = sorted(values)
    mean_v = sum(sv) / n
    sd_v = statistics.stdev(sv) if n >= 2 else 0.0
    se_v = sd_v / math.sqrt(n) if n >= 2 else 0.0
    med_v = _quantile(sv, 0.5)
    q1 = _quantile(sv, 0.25)
    q3 = _quantile(sv, 0.75)
    iqr = q3 - q1

    if n >= 2:
        margin = _t_crit_95(n - 1) * se_v
        ci_lo, ci_hi = round(mean_v - margin, 2), round(mean_v + margin, 2)
    else:
        ci_lo = ci_hi = round(mean_v, 2)

    # Adjusted Fisher-Pearson skewness G1 and excess kurtosis G2
    skew: Optional[float] = None
    kurt: Optional[float] = None
    if n >= 3 and sd_v > 1e-12:
        m3 = sum(((x - mean_v) / sd_v) ** 3 for x in sv)
        skew = round((n / ((n - 1.0) * (n - 2.0))) * m3, 3)
    if n >= 4 and sd_v > 1e-12:
        m4 = sum(((x - mean_v) / sd_v) ** 4 for x in sv)
        g2 = ((n * (n + 1.0)) / ((n - 1.0) * (n - 2.0) * (n - 3.0))) * m4 - (
            3.0 * (n - 1.0) ** 2
        ) / ((n - 2.0) * (n - 3.0))
        kurt = round(g2, 3)

    low_fence = q1 - 1.5 * iqr
    high_fence = q3 + 1.5 * iqr
    inliers = [x for x in sv if low_fence <= x <= high_fence]
    outliers = [round(x, 2) for x in sv if x < low_fence or x > high_fence]
    w_lo = inliers[0] if inliers else sv[0]
    w_hi = inliers[-1] if inliers else sv[-1]

    return {
        "n": n,
        "mean": round(mean_v, 2),
        "sd": round(sd_v, 2),
        "se": round(se_v, 3),
        "median": round(med_v, 2),
        "min": round(sv[0], 2),
        "max": round(sv[-1], 2),
        "q1": round(q1, 2),
        "q3": round(q3, 2),
        "iqr": round(iqr, 2),
        "ci95_low": ci_lo,
        "ci95_high": ci_hi,
        "skewness": skew,
        "kurtosis": kurt,
        "whisker_low": round(w_lo, 2),
        "whisker_high": round(w_hi, 2),
        "outliers": outliers,
    }


def _mean_sd_med(values: List[float]) -> Dict[str, Optional[float]]:
    d = _full_desc(values)
    return {
        "mean": d["mean"],
        "sd": d["sd"],
        "median": d["median"],
        "min": d["min"],
        "max": d["max"],
    }


def alpha_interpretation(alpha: Optional[float]) -> str:
    """George & Mallery (2003) Cronbach's alpha rule-of-thumb labels."""
    if alpha is None:
        return "Yetersiz Veri"
    if alpha >= 0.90:
        return "Mükemmel"
    if alpha >= 0.80:
        return "İyi"
    if alpha >= 0.70:
        return "Kabul Edilebilir"
    if alpha >= 0.60:
        return "Sorgulanabilir"
    if alpha >= 0.50:
        return "Zayıf"
    return "Kabul Edilemez"


def cronbach_alpha(matrix: List[List[float]]) -> Optional[float]:
    """Compute Cronbach's alpha over complete respondent rows (N x K)."""
    if len(matrix) < 2:
        return None
    k = len(matrix[0])
    if k < 2:
        return None
    item_vars = [statistics.variance([row[j] for row in matrix]) for j in range(k)]
    totals = [sum(row) for row in matrix]
    total_var = statistics.variance(totals)
    if total_var <= 1e-12:
        return None
    alpha = (k / (k - 1.0)) * (1.0 - (sum(item_vars) / total_var))
    if not math.isfinite(alpha):
        return None
    return round(alpha, 3)


def _pearson_r(xs: List[float], ys: List[float]) -> Tuple[Optional[float], Optional[float]]:
    n = len(xs)
    if n < 3 or len(ys) != n:
        return None, None
    mx = sum(xs) / n
    my = sum(ys) / n
    sxx = sum((x - mx) ** 2 for x in xs)
    syy = sum((y - my) ** 2 for y in ys)
    if sxx <= 1e-12 or syy <= 1e-12:
        return None, None
    sxy = sum((x - mx) * (y - my) for x, y in zip(xs, ys))
    r = max(-1.0, min(1.0, sxy / math.sqrt(sxx * syy)))
    if abs(r) >= 0.999999:
        p = 0.0
    else:
        t_val = r * math.sqrt((n - 2.0) / max(1e-12, 1.0 - r * r))
        p = _t_two_tailed_p(t_val, n - 2)
    return round(r, 3), round(p, 4)


def _average_ranks(values: List[float]) -> List[float]:
    n = len(values)
    indexed = sorted(enumerate(values), key=lambda z: z[1])
    ranks = [0.0] * n
    i = 0
    while i < n:
        j = i
        while j + 1 < n and indexed[j + 1][1] == indexed[i][1]:
            j += 1
        avg_rank = 0.5 * (i + j) + 1.0
        for k in range(i, j + 1):
            ranks[indexed[k][0]] = avg_rank
        i = j + 1
    return ranks


def _spearman_rho(xs: List[float], ys: List[float]) -> Tuple[Optional[float], Optional[float]]:
    if len(xs) < 3 or len(ys) != len(xs):
        return None, None
    return _pearson_r(_average_ranks(xs), _average_ranks(ys))


def _item_total_diagnostics(matrix: List[List[float]], item_ids: List[str]) -> List[Dict[str, Any]]:
    """Compute Corrected Item-Total Correlation and Cronbach's alpha-if-deleted for each item."""
    if len(matrix) < 3 or not item_ids:
        return []
    k = len(item_ids)
    out = []
    for j, qid in enumerate(item_ids):
        col = [row[j] for row in matrix]
        rest = [sum(row) - row[j] for row in matrix]
        r_it, _ = _pearson_r(col, rest)
        sub_mat = [[row[c] for c in range(k) if c != j] for row in matrix]
        a_del = cronbach_alpha(sub_mat) if k >= 3 else None
        out.append({
            "id": qid,
            "corrected_r": r_it,
            "alpha_if_deleted": a_del,
            "weak": (r_it is not None and r_it < 0.30),
        })
    return out


def _one_sample_t_test(values: List[float], mu0: float, label: str) -> Dict[str, Any]:
    n = len(values)
    if n < 2:
        return {
            "label": label, "benchmark": mu0, "n": n, "mean": values[0] if n == 1 else None,
            "sd": None, "t": None, "df": 0, "p": None, "cohens_d": None,
            "effect_label": "Yetersiz Veri", "significant": False,
        }
    mean_v = sum(values) / n
    sd_v = statistics.stdev(values)
    df = n - 1
    if sd_v <= 1e-12:
        t_val = 0.0 if abs(mean_v - mu0) <= 1e-12 else (999.0 if mean_v > mu0 else -999.0)
        p_val = 1.0 if abs(mean_v - mu0) <= 1e-12 else 0.0
        d_val = 0.0
    else:
        t_val = (mean_v - mu0) / (sd_v / math.sqrt(n))
        p_val = _t_two_tailed_p(t_val, df)
        d_val = (mean_v - mu0) / sd_v
    ad = abs(d_val)
    eff = "Çok Büyük" if ad >= 1.2 else ("Büyük" if ad >= 0.8 else ("Orta" if ad >= 0.5 else ("Küçük" if ad >= 0.2 else "İhmal Edilebilir")))
    return {
        "label": label,
        "benchmark": mu0,
        "n": n,
        "mean": round(mean_v, 2),
        "sd": round(sd_v, 2),
        "t": round(t_val, 3),
        "df": df,
        "p": round(p_val, 4),
        "cohens_d": round(d_val, 3),
        "effect_label": eff,
        "significant": p_val < 0.05,
    }


def _kruskal_wallis(groups: Dict[str, List[float]], label: str) -> Dict[str, Any]:
    non_empty = {k: v for k, v in groups.items() if len(v) >= 1}
    k = len(non_empty)
    all_vals: List[float] = []
    grp_slices: List[Tuple[str, int, int]] = []
    for gk, gv in non_empty.items():
        s = len(all_vals)
        all_vals.extend(gv)
        grp_slices.append((gk, s, len(all_vals)))
    n = len(all_vals)
    if k < 2 or n < 4:
        return {
            "label": label, "k": k, "n": n, "H": None, "df": max(0, k - 1),
            "p": None, "epsilon_sq": None, "significant": False,
            "note": "Karşılaştırma için en az 2 grup ve 4 gözlem gereklidir.",
        }
    ranks = _average_ranks(all_vals)
    sum_r2_over_n = 0.0
    for _, s, e in grp_slices:
        ni = e - s
        ri = sum(ranks[s:e])
        sum_r2_over_n += (ri * ri) / ni
    h_raw = (12.0 / (n * (n + 1.0))) * sum_r2_over_n - 3.0 * (n + 1.0)
    # Tie correction
    freq: Dict[float, int] = {}
    for v in all_vals:
        freq[v] = freq.get(v, 0) + 1
    tie_sum = sum(t**3 - t for t in freq.values() if t > 1)
    denom_tie = 1.0 - tie_sum / float(n**3 - n) if n > 1 else 1.0
    h_val = max(0.0, h_raw / denom_tie) if denom_tie > 1e-12 else 0.0
    df = k - 1
    p_val = _chi2_upper_p(h_val, df)
    eps_sq = max(0.0, (h_val - k + 1.0) / max(1.0, float(n - k))) if n > k else 0.0
    return {
        "label": label,
        "k": k,
        "n": n,
        "H": round(h_val, 3),
        "df": df,
        "p": round(p_val, 4),
        "epsilon_sq": round(eps_sq, 3),
        "significant": p_val < 0.05,
        "note": "Gruplar arasında istatistiksel olarak anlamlı fark var (p < 0.05)." if p_val < 0.05 else "Gruplar arasında anlamlı fark bulunmadı (p ≥ 0.05).",
    }


def _mann_whitney_u(a: List[float], b: List[float], label_a: str, label_b: str, title: str) -> Dict[str, Any]:
    n1, n2 = len(a), len(b)
    if n1 < 2 or n2 < 2:
        return {
            "label": title, "group_a": label_a, "group_b": label_b,
            "n_a": n1, "n_b": n2, "median_a": round(statistics.median(a), 2) if n1 else None,
            "median_b": round(statistics.median(b), 2) if n2 else None,
            "U": None, "z": None, "p": None, "r_effect": None, "significant": False,
            "note": "Karşılaştırma için her iki kaynakta en az 2 kayıt gereklidir.",
        }
    combined = a + b
    ranks = _average_ranks(combined)
    r1 = sum(ranks[:n1])
    u1 = r1 - n1 * (n1 + 1.0) / 2.0
    u2 = n1 * n2 - u1
    u_stat = min(u1, u2)
    mu = n1 * n2 / 2.0
    n = n1 + n2
    freq: Dict[float, int] = {}
    for v in combined:
        freq[v] = freq.get(v, 0) + 1
    tie_corr = sum(t**3 - t for t in freq.values() if t > 1) / float(n * (n - 1.0)) if n > 1 else 0.0
    sigma = math.sqrt(max(1e-12, (n1 * n2 / 12.0) * ((n + 1.0) - tie_corr)))
    z = (abs(u_stat - mu) - 0.5) / sigma if sigma > 1e-12 else 0.0
    z = max(0.0, z)
    p_val = _z_two_tailed_p(z)
    r_eff = z / math.sqrt(n)
    return {
        "label": title,
        "group_a": label_a,
        "group_b": label_b,
        "n_a": n1,
        "n_b": n2,
        "median_a": round(statistics.median(a), 2),
        "median_b": round(statistics.median(b), 2),
        "U": round(u_stat, 1),
        "z": round(z, 3),
        "p": round(p_val, 4),
        "r_effect": round(r_eff, 3),
        "significant": p_val < 0.05,
        "note": (
            "Optik ve Google Forms puanları arasında anlamlı fark var (p < 0.05)."
            if p_val < 0.05
            else "Optik ve Google Forms ölçümleri istatistiksel olarak tutarlı (p ≥ 0.05)."
        ),
    }


def _sus_subscales(answers: Dict[str, Any]) -> Tuple[Optional[float], Optional[float]]:
    """Lewis & Sauro (2009) 2-factor SUS breakdown: Usability (8 items) & Learnability (s4, s10)."""
    us_ids = ["s1", "s2", "s3", "s5", "s6", "s7", "s8", "s9"]
    lr_ids = ["s4", "s10"]
    us_sum = 0.0
    for qid in us_ids:
        v = coerce_likert(answers.get(qid))
        if v is None:
            return None, None
        us_sum += (v - 1) if QUESTION_MAP[qid]["polarity"] == "positive" else (5 - v)
    lr_sum = 0.0
    for qid in lr_ids:
        v = coerce_likert(answers.get(qid))
        if v is None:
            return None, None
        lr_sum += 5 - v
    return round(us_sum * 3.125, 2), round(lr_sum * 12.5, 2)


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
    pol = q.get("polarity", "positive")
    rev_mean = round(6.0 - stats_v["mean"], 2) if (pol == "negative" and stats_v["mean"] is not None) else stats_v["mean"]
    return {
        "id": qid,
        "number": q["number"],
        "label": q["label"],
        "short_label": q.get("short_label", qid),
        "dimension": q.get("dimension"),
        "polarity": pol,
        "is_reverse": pol == "negative",
        "n": n,
        "counts": counts,
        "percentages": pcts,
        "mean": stats_v["mean"],
        "reversed_mean": rev_mean,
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


def _crosstab_by(responses: List[Dict[str, Any]], group_fn: Callable, options_order: Optional[List[str]] = None) -> List[Dict[str, Any]]:
    groups: Dict[str, List[Dict[str, Any]]] = {}
    for r in responses:
        g = group_fn(r) or "Belirtilmedi"
        groups.setdefault(g, []).append(r)

    keys = list(groups.keys())
    if options_order:
        keys = [k for k in options_order if k in groups] + [k for k in keys if k not in options_order]

    rows = []
    for k in keys:
        grp = groups[k]
        ped_vals = [v for v in (compute_pedagogic_mean(r["answers"]) for r in grp) if v is not None]
        sus_vals = [v for v in (compute_sus_score(r["answers"]) for r in grp) if v is not None]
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


def _extract_scale_matrices(responses: List[Dict[str, Any]]) -> Tuple[List[List[float]], List[List[float]]]:
    ped_mat: List[List[float]] = []
    sus_mat: List[List[float]] = []
    for r in responses:
        pvals = [coerce_likert(r["answers"].get(qid)) for qid in PEDAGOGIC_IDS]
        if all(v is not None for v in pvals):
            ped_mat.append([float(v) for v in pvals])
        srow: List[float] = []
        ok = True
        for qid in SUS_IDS:
            v = coerce_likert(r["answers"].get(qid))
            if v is None:
                ok = False
                break
            pol = QUESTION_MAP[qid]["polarity"]
            srow.append(float(v if pol == "positive" else 6 - v))
        if ok:
            sus_mat.append(srow)
    return ped_mat, sus_mat


def _dim_mean_for_row(answers: Dict[str, Any], dim_items: List[str]) -> Optional[float]:
    vs = [coerce_likert(answers.get(qid)) for qid in dim_items]
    present = [v for v in vs if v is not None]
    return (sum(present) / len(present)) if present else None


def compute_stats(
    all_responses: List[Dict[str, Any]],
    quality_mode: str = "exclude_random",
) -> Dict[str, Any]:
    """Compute comprehensive survey analytics, data-quality report, and inferential tests."""
    # Ensure every row has quality metadata
    pool = []
    for r in all_responses:
        qinfo = r.get("quality") or analyze_response_quality(r["answers"])
        pool.append({**r, "quality": qinfo})

    q_counts = {
        "clean": sum(1 for r in pool if r["quality"]["flag"] == "clean"),
        "suspicious": sum(1 for r in pool if r["quality"]["flag"] == "suspicious"),
        "random": sum(1 for r in pool if r["quality"]["flag"] == "random"),
    }

    if quality_mode == "clean_only":
        responses = [r for r in pool if r["quality"]["flag"] == "clean"]
    elif quality_mode == "exclude_random":
        responses = [r for r in pool if r["quality"]["flag"] != "random"]
    else:
        quality_mode = "all"
        responses = list(pool)

    # Raw vs active Cronbach's alpha comparison
    ped_mat_raw, sus_mat_raw = _extract_scale_matrices(pool)
    ped_mat, sus_mat = _extract_scale_matrices(responses)
    ped_alpha_raw = cronbach_alpha(ped_mat_raw)
    sus_alpha_raw = cronbach_alpha(sus_mat_raw)
    ped_alpha = cronbach_alpha(ped_mat)
    sus_alpha = cronbach_alpha(sus_mat)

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

    # Kısım 2 overall descriptive + normality
    ped_row_means = [v for v in (compute_pedagogic_mean(r["answers"]) for r in responses) if v is not None]
    ped_desc = _full_desc(ped_row_means)

    # Kısım 3 SUS overall + subscales (Usability vs Learnability)
    sus_scores = [v for v in (compute_sus_score(r["answers"]) for r in responses) if v is not None]
    sus_desc = _full_desc(sus_scores)
    sus_meta = sus_grade_and_label(sus_desc["mean"])
    usability_scores: List[float] = []
    learnability_scores: List[float] = []
    for r in responses:
        us, lr = _sus_subscales(r["answers"])
        if us is not None and lr is not None:
            usability_scores.append(us)
            learnability_scores.append(lr)
    us_desc = _full_desc(usability_scores)
    lr_desc = _full_desc(learnability_scores)

    # Demographics (Kısım 1)
    demographics = [_demographic_distribution(responses, qid) for qid in ["q1", "q2", "q3", "q4", "q5"]]

    # Kısım 2 items & sub-dimensions (with full quartiles for box plot!)
    ped_items = [_item_distribution(responses, qid) for qid in PEDAGOGIC_IDS]
    ped_it_diag = {d["id"]: d for d in _item_total_diagnostics(ped_mat, PEDAGOGIC_IDS)}
    for it in ped_items:
        diag = ped_it_diag.get(it["id"], {})
        it["corrected_r"] = diag.get("corrected_r")
        it["alpha_if_deleted"] = diag.get("alpha_if_deleted")

    dimensions_out = []
    for dim in DIMENSIONS:
        dim_vals = [v for v in (_dim_mean_for_row(r["answers"], dim["items"]) for r in responses) if v is not None]
        d_desc = _full_desc(dim_vals)
        dimensions_out.append(
            {
                "code": dim["code"],
                "title": dim["title"],
                "short_title": dim["short_title"],
                "items": dim["items"],
                **d_desc,
            }
        )

    # Kısım 3 SUS histogram & items
    sus_bins = []
    for b_start in range(0, 100, 10):
        b_end = b_start + 10
        cnt = sum(1 for s in sus_scores if (b_start <= s <= 100 if b_end == 100 else b_start <= s < b_end))
        sus_bins.append({"range": f"{b_start}–{b_end}", "start": b_start, "end": b_end, "count": cnt})

    sus_items = [_item_distribution(responses, qid) for qid in SUS_IDS]
    sus_it_diag = {d["id"]: d for d in _item_total_diagnostics(sus_mat, SUS_IDS)}
    for it in sus_items:
        diag = sus_it_diag.get(it["id"], {})
        it["corrected_r"] = diag.get("corrected_r")
        it["alpha_if_deleted"] = diag.get("alpha_if_deleted")

    # Cross-tabs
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

    # ---------- Inferential Statistical Tests ----------
    t_tests = {
        "sus_vs_68": _one_sample_t_test(sus_scores, 68.0, "SUS Skoru vs. Endüstri Referansı (68.0)"),
        "ped_vs_3": _one_sample_t_test(ped_row_means, 3.0, "Pedagojik Ölçek vs. Nötr Orta Nokta (3.0)"),
    }

    # Spearman & Pearson Correlation Matrix across [A, B, C, D, Pedagojik, SUS]
    corr_vars = [
        ("A", "Boyut A", lambda r: _dim_mean_for_row(r["answers"], DIMENSIONS[0]["items"])),
        ("B", "Boyut B", lambda r: _dim_mean_for_row(r["answers"], DIMENSIONS[1]["items"])),
        ("C", "Boyut C", lambda r: _dim_mean_for_row(r["answers"], DIMENSIONS[2]["items"])),
        ("D", "Boyut D", lambda r: _dim_mean_for_row(r["answers"], DIMENSIONS[3]["items"])),
        ("PED", "Kısım 2 Ort.", lambda r: compute_pedagogic_mean(r["answers"])),
        ("SUS", "SUS Skoru", lambda r: compute_sus_score(r["answers"])),
    ]
    var_series = [[fn(r) for r in responses] for _, _, fn in corr_vars]
    corr_matrix: List[List[Dict[str, Any]]] = []
    for i in range(len(corr_vars)):
        row_cells = []
        for j in range(len(corr_vars)):
            if i == j:
                valid_n = sum(1 for v in var_series[i] if v is not None)
                row_cells.append({"rho": 1.0, "r": 1.0, "p": 0.0, "n": valid_n})
            else:
                pairs = [
                    (a, b) for a, b in zip(var_series[i], var_series[j]) if a is not None and b is not None
                ]
                xs = [p[0] for p in pairs]
                ys = [p[1] for p in pairs]
                rho, p_rho = _spearman_rho(xs, ys)
                pr, p_r = _pearson_r(xs, ys)
                row_cells.append({"rho": rho, "r": pr, "p": p_rho, "p_pearson": p_r, "n": len(pairs)})
        corr_matrix.append(row_cells)

    # Kruskal-Wallis H tests by institution (q2), grade (q3), module (q4) on SUS & Pedagojik
    def _group_values(qid: str, metric_fn: Callable) -> Dict[str, List[float]]:
        grps: Dict[str, List[float]] = {}
        for r in responses:
            g = r["answers"].get(qid)
            v = metric_fn(r["answers"])
            if g and v is not None:
                grps.setdefault(str(g), []).append(float(v))
        return grps

    kruskal_tests = {
        "sus_by_institution": _kruskal_wallis(_group_values("q2", compute_sus_score), "Kurum Türüne Göre SUS"),
        "sus_by_grade": _kruskal_wallis(_group_values("q3", compute_sus_score), "Sınıf Düzeyine Göre SUS"),
        "sus_by_module": _kruskal_wallis(_group_values("q4", compute_sus_score), "Ders Modülüne Göre SUS"),
        "ped_by_module": _kruskal_wallis(_group_values("q4", compute_pedagogic_mean), "Ders Modülüne Göre Pedagojik Ort."),
    }

    # Mann-Whitney U: Optik vs Google Forms
    optik_sus = [v for r in responses if r["source"] in ("optik_tarama", "optik_fotograf") for v in [compute_sus_score(r["answers"])] if v is not None]
    gforms_sus = [v for r in responses if r["source"] == "google_forms" for v in [compute_sus_score(r["answers"])] if v is not None]
    optik_ped = [v for r in responses if r["source"] in ("optik_tarama", "optik_fotograf") for v in [compute_pedagogic_mean(r["answers"])] if v is not None]
    gforms_ped = [v for r in responses if r["source"] == "google_forms" for v in [compute_pedagogic_mean(r["answers"])] if v is not None]
    mann_whitney = {
        "sus_optik_vs_gforms": _mann_whitney_u(optik_sus, gforms_sus, "Optik Okuyucu", "Google Forms", "SUS: Optik vs. Google Forms"),
        "ped_optik_vs_gforms": _mann_whitney_u(optik_ped, gforms_ped, "Optik Okuyucu", "Google Forms", "Pedagojik Ort.: Optik vs. Google Forms"),
    }

    # Scatter plot (Pedagojik vs SUS) — show ALL pool points color-coded by quality flag, fit OLS on active responses!
    scatter_points = []
    for r in pool:
        pm = compute_pedagogic_mean(r["answers"])
        sc = compute_sus_score(r["answers"])
        if pm is not None and sc is not None:
            scatter_points.append({
                "id": r["id"],
                "label": r.get("source_file") or r["id"][:6],
                "ped_mean": round(pm, 2),
                "sus_score": round(sc, 1),
                "quality_flag": r["quality"]["flag"],
                "risk_score": r["quality"]["risk_score"],
                "source": r["source"],
            })

    reg_xs = [p["ped_mean"] for p in scatter_points if (quality_mode == "all" or (quality_mode == "exclude_random" and p["quality_flag"] != "random") or (quality_mode == "clean_only" and p["quality_flag"] == "clean"))]
    reg_ys = [p["sus_score"] for p in scatter_points if (quality_mode == "all" or (quality_mode == "exclude_random" and p["quality_flag"] != "random") or (quality_mode == "clean_only" and p["quality_flag"] == "clean"))]
    regression: Dict[str, Any] = {"slope": None, "intercept": None, "r": None, "r2": None, "p": None, "n": len(reg_xs)}
    if len(reg_xs) >= 3:
        mx = sum(reg_xs) / len(reg_xs)
        my = sum(reg_ys) / len(reg_ys)
        sxx = sum((x - mx) ** 2 for x in reg_xs)
        if sxx > 1e-12:
            sxy = sum((x - mx) * (y - my) for x, y in zip(reg_xs, reg_ys))
            slope = sxy / sxx
            intercept = my - slope * mx
            pr, pp = _pearson_r(reg_xs, reg_ys)
            regression = {
                "slope": round(slope, 3),
                "intercept": round(intercept, 2),
                "r": pr,
                "r2": round(pr * pr, 3) if pr is not None else None,
                "p": pp,
                "n": len(reg_xs),
            }

    # Reverse-item summary enriched with observed raw & reversed means
    rev_meta = get_reverse_items_meta()
    sus_item_by_id = {it["id"]: it for it in sus_items}
    for rm in rev_meta:
        it = sus_item_by_id.get(rm["id"])
        rm["raw_mean"] = it["mean"] if it else None
        rm["reversed_mean"] = it["reversed_mean"] if it else None
        rm["n"] = it["n"] if it else 0

    flagged_rows = sorted(
        [
            {
                "id": r["id"],
                "source": r["source"],
                "source_file": r.get("source_file") or "—",
                "batch_name": r.get("batch_name") or "",
                "flag": r["quality"]["flag"],
                "label": r["quality"]["label"],
                "risk_score": r["quality"]["risk_score"],
                "pn_discrepancy": r["quality"]["pn_discrepancy"],
                "sus_pos_mean": r["quality"]["sus_pos_mean"],
                "sus_neg_raw_mean": r["quality"]["sus_neg_raw_mean"],
                "antonym_contradictions": r["quality"]["antonym_contradictions"],
                "sus_score": r.get("sus_score"),
                "pedagogic_mean": r.get("pedagogic_mean"),
                "reasons": r["quality"]["reasons"],
            }
            for r in pool
            if r["quality"]["flag"] in ("random", "suspicious")
        ],
        key=lambda z: z["risk_score"],
        reverse=True,
    )

    return {
        "likert_labels": LIKERT_LABELS,
        "overview": {
            "total_responses": total_n,
            "pool_total": len(pool),
            "excluded_by_quality": len(pool) - total_n,
            "optik_total": optik_total,
            "source_counts": source_counts,
            "consent_yes": consent_yes,
            "consent_no": consent_no,
            "consent_pct": consent_pct,
            "pedagogic": {
                **ped_desc,
                "valid_n": len(ped_row_means),
                "complete_n": len(ped_mat),
                "cronbach_alpha": ped_alpha,
                "alpha_label": alpha_interpretation(ped_alpha),
            },
            "sus": {
                **sus_desc,
                "valid_n": len(sus_scores),
                "grade": sus_meta["grade"],
                "adjective": sus_meta["adjective"],
                "acceptability": sus_meta["acceptability"],
                "cronbach_alpha": sus_alpha,
                "alpha_label": alpha_interpretation(sus_alpha),
                "usability_mean": us_desc["mean"],
                "usability_sd": us_desc["sd"],
                "learnability_mean": lr_desc["mean"],
                "learnability_sd": lr_desc["sd"],
            },
        },
        "data_quality": {
            "quality_mode": quality_mode,
            "total_pool": len(pool),
            "active_n": total_n,
            "excluded_n": len(pool) - total_n,
            "counts": q_counts,
            "reverse_item_ids": REVERSE_ITEM_IDS,
            "positive_sus_ids": POSITIVE_SUS_IDS,
            "reverse_items": rev_meta,
            "alpha_comparison": {
                "ped_raw": ped_alpha_raw,
                "ped_active": ped_alpha,
                "sus_raw": sus_alpha_raw,
                "sus_active": sus_alpha,
            },
            "flagged_responses": flagged_rows,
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
            "usability": us_desc,
            "learnability": lr_desc,
        },
        "inferential": {
            "t_tests": t_tests,
            "correlation": {
                "variables": [{"code": c, "label": lbl} for c, lbl, _ in corr_vars],
                "matrix": corr_matrix,
            },
            "kruskal_wallis": kruskal_tests,
            "mann_whitney": mann_whitney,
            "scatter": {
                "points": scatter_points,
                "regression": regression,
            },
        },
        "crosstabs": crosstabs,
    }
