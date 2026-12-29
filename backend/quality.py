"""Psychometric data-quality & careless/random-response analyzer for Opia TÜBİTAK 2204-A surveys.

Implements reverse-item consistency checks grounded in Meade & Craig (2012), Curran (2016),
and Sauro & Lewis (2011) for the alternating-polarity Student SUS (s1..s10) and Kısım 2 (p1..p12).
"""

from __future__ import annotations

import statistics
from typing import Any, Dict, List, Optional, Tuple

from backend.schema import (
    PEDAGOGIC_IDS,
    QUESTION_MAP,
    SUS_IDS,
    coerce_likert,
    compute_pedagogic_mean,
    compute_sus_score,
)

DECLINED_CONSENT = "Hayır, katılmak istemiyorum."
APPROVED_CONSENT = "Evet, onaylıyorum."

REVERSE_ITEM_IDS: List[str] = ["s2", "s4", "s6", "s8", "s10"]
POSITIVE_SUS_IDS: List[str] = ["s1", "s3", "s5", "s7", "s9"]

# Direct semantic antonym pairs (positive_id, negative_id, Turkish description)
ANTONYM_PAIRS: List[Tuple[str, str, str]] = [
    ("s3", "s2", "S3 (kullanımı kolay) ↔ S2 (gereksiz karmaşık)"),
    ("s3", "s8", "S3 (kullanımı kolay) ↔ S8 (zahmetli ve yorucu)"),
    ("s5", "s6", "S5 (araçlar uyumlu/düzenli) ↔ S6 (tutarsız/çelişen)"),
    ("s7", "s10", "S7 (kısa sürede öğrenilir) ↔ S10 (çok kural öğrenmek gerekir)"),
    ("p1", "s2", "P1 (sade düzen kolaylaştırır) ↔ S2 (gereksiz karmaşık)"),
]

# Direct semantic synonym pair
SYNONYM_PAIR: Tuple[str, str, str] = ("p12", "s1", "P12 (tekrar kullanmak isterim) ↔ S1 (sık sık kullanmak isterim)")


def is_consent_declined(answers: Optional[Dict[str, Any]]) -> bool:
    """Return True if the respondent explicitly answered 'Hayır, katılmak istemiyorum.' on q1."""
    if not isinstance(answers, dict):
        return False
    return str(answers.get("q1") or "").strip() == DECLINED_CONSENT


def _max_longstring(values: List[Optional[int]]) -> Tuple[int, Optional[int]]:
    """Return (max_run_length, repeated_value) for consecutive identical non-null ratings."""
    best_len = 0
    best_val: Optional[int] = None
    cur_len = 0
    cur_val: Optional[int] = None
    for v in values:
        if v is None:
            cur_len = 0
            cur_val = None
            continue
        if v == cur_val:
            cur_len += 1
        else:
            cur_val = v
            cur_len = 1
        if cur_len > best_len:
            best_len = cur_len
            best_val = cur_val
    return best_len, best_val


def _has_staircase_pattern(values: List[Optional[int]]) -> bool:
    """Detect repetitive mechanical diagonal/wave patterns like 1-2-3-4-5-4-3-2-1 or 2-3-4-5-2-3-4."""
    present = [v for v in values if v is not None]
    if len(present) < 10:
        return False
    step_moves = sum(1 for i in range(1, len(present)) if abs(present[i] - present[i - 1]) == 1)
    # Mechanical +1/-1 stepping on >=82% of transitions across 10+ items (excluding flat)
    return (step_moves / (len(present) - 1)) >= 0.82


def analyze_response_quality(answers: Dict[str, Any]) -> Dict[str, Any]:
    """Evaluate a single survey response for careless, straightlined, or random responding."""
    p_vals = [coerce_likert(answers.get(qid)) for qid in PEDAGOGIC_IDS]
    s_vals = [coerce_likert(answers.get(qid)) for qid in SUS_IDS]
    s_pos = [coerce_likert(answers.get(qid)) for qid in POSITIVE_SUS_IDS]
    s_neg_raw = [coerce_likert(answers.get(qid)) for qid in REVERSE_ITEM_IDS]

    s_pos_present = [v for v in s_pos if v is not None]
    s_neg_present = [v for v in s_neg_raw if v is not None]
    s_neg_rev = [6 - v for v in s_neg_present]
    s_all_present = [v for v in s_vals if v is not None]
    p_all_present = [v for v in p_vals if v is not None]
    all_22 = p_vals + s_vals
    all_22_present = [v for v in all_22 if v is not None]

    sus_pos_mean = round(sum(s_pos_present) / len(s_pos_present), 2) if s_pos_present else None
    sus_neg_raw_mean = round(sum(s_neg_present) / len(s_neg_present), 2) if s_neg_present else None
    sus_neg_rev_mean = round(sum(s_neg_rev) / len(s_neg_rev), 2) if s_neg_rev else None
    pn_discrepancy = (
        round(abs(sus_pos_mean - sus_neg_rev_mean), 2)
        if (sus_pos_mean is not None and sus_neg_rev_mean is not None)
        else None
    )

    sus_raw_sd = round(statistics.stdev(s_all_present), 2) if len(s_all_present) >= 2 else None
    sus_raw_mean = round(sum(s_all_present) / len(s_all_present), 2) if s_all_present else None
    max_ls_all, ls_val = _max_longstring(all_22)
    max_ls_sus, ls_sus_val = _max_longstring(s_vals)

    ped_mean = compute_pedagogic_mean(answers)
    sus_score = compute_sus_score(answers)

    # Check semantic antonym contradictions
    antonym_hits: List[str] = []
    strong_antonyms = 0
    for pos_id, neg_id, desc in ANTONYM_PAIRS:
        pv = coerce_likert(answers.get(pos_id))
        nv = coerce_likert(answers.get(neg_id))
        if pv is None or nv is None:
            continue
        if (pv >= 4 and nv >= 4) or (pv <= 2 and nv <= 2):
            antonym_hits.append(f"{desc} ({pv} ve {nv})")
            if abs((pv + nv) - 6) >= 3:
                strong_antonyms += 1

    # Check semantic synonym mismatch
    syn_a = coerce_likert(answers.get(SYNONYM_PAIR[0]))
    syn_b = coerce_likert(answers.get(SYNONYM_PAIR[1]))
    synonym_mismatch = (syn_a is not None and syn_b is not None and abs(syn_a - syn_b) >= 3)

    # Within-polarity variability (catches erratic zig-zag random clicking)
    within_sd: Optional[float] = None
    if len(s_pos_present) >= 4 and len(s_neg_present) >= 4:
        within_sd = round(0.5 * (statistics.stdev(s_pos_present) + statistics.stdev(s_neg_present)), 2)

    risk = 0
    reasons: List[str] = []

    # Insufficient Likert answers
    if len(s_all_present) < 6 and len(p_all_present) < 6:
        return {
            "flag": "clean",
            "label": "Yetersiz Madde",
            "risk_score": 0,
            "pn_discrepancy": pn_discrepancy,
            "sus_pos_mean": sus_pos_mean,
            "sus_neg_raw_mean": sus_neg_raw_mean,
            "sus_neg_rev_mean": sus_neg_rev_mean,
            "sus_raw_sd": sus_raw_sd,
            "within_polarity_sd": within_sd,
            "max_longstring": max_ls_all,
            "sus_longstring": max_ls_sus,
            "antonym_contradictions": len(antonym_hits),
            "antonym_details": antonym_hits,
            "reasons": ["Likert maddelerinin çoğu boş olduğu için tutarlılık analizi sınırlı."],
        }

    # 1) Positive vs Reverse-Coded SUS Discrepancy (D_PN)
    if pn_discrepancy is not None:
        if pn_discrepancy >= 2.0:
            risk += 45
            reasons.append(
                f"Ters madde çelişkisi çok yüksek (D_PN={pn_discrepancy:.2f}): olumlu ort. {sus_pos_mean:.2f}, ters çevrilmiş olumsuz ort. {sus_neg_rev_mean:.2f}."
            )
        elif pn_discrepancy >= 1.35:
            risk += 24
            reasons.append(
                f"Olumlu ve ters kodlu SUS maddeleri arasında belirgin tutarsızlık (D_PN={pn_discrepancy:.2f})."
            )

    # 2) SUS Straightlining (near-zero raw variance across alternating +/- items)
    if len(s_all_present) >= 8 and sus_raw_sd is not None and sus_raw_mean is not None:
        if sus_raw_sd <= 0.45 and abs(sus_raw_mean - 3.0) >= 0.65:
            risk += 45
            reasons.append(
                f"Düz çizgi (straightlining): olumlu ve ters SUS maddelerine neredeyse aynı puan verilmiş (ham SS={sus_raw_sd:.2f}, ort={sus_raw_mean:.2f})."
            )
        elif len(all_22_present) >= 18 and statistics.stdev(all_22_present) <= 0.15:
            risk += 40
            reasons.append("Tüm 22 Likert maddesinde aynı seçenek işaretlenmiş (sıfır varyans).")

    # 3) Semantic Antonym & Synonym Contradictions
    if len(antonym_hits) >= 3:
        risk += 38
        reasons.append(f"{len(antonym_hits)} zıt anlamlı madde çiftinde doğrudan çelişki tespit edildi.")
    elif len(antonym_hits) == 2:
        risk += 20 if strong_antonyms >= 1 else 15
        reasons.append(f"2 zıt anlamlı madde çiftinde çelişki: {'; '.join(antonym_hits[:2])}.")
    elif len(antonym_hits) == 1 and strong_antonyms >= 1:
        risk += 10
        reasons.append(f"Zıt madde çelişkisi: {antonym_hits[0]}.")

    if synonym_mismatch:
        risk += 15
        reasons.append(f"Eş anlamlı maddelerde zıt yanıt: {SYNONYM_PAIR[2]} ({syn_a} vs {syn_b}).")

    # 4) LongString across alternating SUS items
    if max_ls_all >= 15:
        risk += 35
        reasons.append(f"Ardışık {max_ls_all} maddede hep '{ls_val}' işaretlenmiş (uzun seri).")
    elif max_ls_sus >= 6 and ls_sus_val != 3:
        risk += 28
        reasons.append(f"Ters kodlu SUS ölçeğinde ardışık {max_ls_sus} maddede hep '{ls_sus_val}' işaretlenmiş.")

    # 5) Within-polarity erratic zig-zag variability
    if within_sd is not None and within_sd >= 1.35:
        risk += 22
        reasons.append(f"Aynı yönlü SUS maddeleri içinde aşırı dağınık/rastgele puanlama (iç SS={within_sd:.2f}).")

    # 6) Cross-scale Pedagogic vs SUS contradiction
    if ped_mean is not None and sus_score is not None:
        if ped_mean >= 4.15 and sus_score < 47.5:
            risk += 25
            reasons.append(
                f"Ölçekler arası çelişki: Kısım 2 ortalaması çok yüksek ({ped_mean:.2f}/5) ancak SUS skoru çok düşük ({sus_score:.1f})."
            )
        elif ped_mean <= 2.25 and sus_score > 75.0:
            risk += 25
            reasons.append(
                f"Ölçekler arası çelişki: Kısım 2 ortalaması çok düşük ({ped_mean:.2f}/5) ancak SUS skoru çok yüksek ({sus_score:.1f})."
            )

    # 7) Mechanical diagonal staircase pattern
    if _has_staircase_pattern(p_vals) and (pn_discrepancy or 0.0) >= 0.8:
        risk += 18
        reasons.append("Kısım 2 maddelerinde mekanik merdiven/desen işaretleme eğilimi.")

    risk = min(100, risk)
    if risk >= 55:
        flag = "random"
        label = "Rastgele / Tutarsız"
    elif risk >= 28:
        flag = "suspicious"
        label = "Şüpheli"
    else:
        flag = "clean"
        label = "Tutarlı"

    return {
        "flag": flag,
        "label": label,
        "risk_score": risk,
        "pn_discrepancy": pn_discrepancy,
        "sus_pos_mean": sus_pos_mean,
        "sus_neg_raw_mean": sus_neg_raw_mean,
        "sus_neg_rev_mean": sus_neg_rev_mean,
        "sus_raw_sd": sus_raw_sd,
        "within_polarity_sd": within_sd,
        "max_longstring": max_ls_all,
        "sus_longstring": max_ls_sus,
        "antonym_contradictions": len(antonym_hits),
        "antonym_details": antonym_hits,
        "reasons": reasons,
    }


def get_reverse_items_meta() -> List[Dict[str, str]]:
    """Return metadata for all reverse-coded items in the survey."""
    out = []
    for qid in REVERSE_ITEM_IDS:
        q = QUESTION_MAP[qid]
        out.append({
            "id": qid,
            "number": q["number"],
            "short_label": q.get("short_label", qid.upper()),
            "label": q["label"],
            "section": "Kısım 3 (SUS)",
            "scoring_rule": "Ters kodlanır: 6 − ham puan (SUS katkısı: 5 − ham puan)",
        })
    return out
