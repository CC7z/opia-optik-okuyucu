"""Exact survey schema for the Opia TÜBİTAK 2204-A Öğrenci Anketi (27 questions, 134 checkboxes)."""

from __future__ import annotations

import unicodedata
from typing import Any, Dict, List, Optional

SURVEY_TITLE = "Opia TÜBİTAK 2204-A Öğrenci Anketi"
SURVEY_SUBTITLE = "İnteraktif ders anlatımı ve sanal deneyler"

LIKERT_LABELS: Dict[int, str] = {
    1: "Kesinlikle Katılmıyorum",
    2: "Katılmıyorum",
    3: "Kararsızım",
    4: "Katılıyorum",
    5: "Kesinlikle Katılıyorum",
}

DIMENSIONS: List[Dict[str, Any]] = [
    {
        "code": "A",
        "title": "Arayüz Karmaşıklığı ve Bilişsel Yük",
        "short_title": "Arayüz & Bilişsel Yük",
        "items": ["p1", "p2", "p3"],
    },
    {
        "code": "B",
        "title": "Ders İçi Araç Geçiş Hızı ve Akıcılık",
        "short_title": "Geçiş Hızı & Akıcılık",
        "items": ["p4", "p5", "p6"],
    },
    {
        "code": "C",
        "title": "Soyut Kavramları Görselleştirme ve Anlama Kolaylığı",
        "short_title": "Görselleştirme & Anlama",
        "items": ["p7", "p8", "p9"],
    },
    {
        "code": "D",
        "title": "Derse Olan İlgi ve Motivasyon",
        "short_title": "İlgi & Motivasyon",
        "items": ["p10", "p11", "p12"],
    },
]

QUESTIONS: List[Dict[str, Any]] = [
    # KISIM 1: Bilgilendirilmiş Onam ve Demografik Bilgiler (5 questions, 24 checkboxes)
    {
        "id": "q1",
        "section": 1,
        "section_title": "Bilgilendirilmiş Onam ve Demografik Bilgiler",
        "number": "1",
        "label": "Araştırmaya gönüllü olarak katılmayı onaylıyorum.",
        "short_label": "Onam",
        "type": "single",
        "options": ["Evet, onaylıyorum.", "Hayır, katılmak istemiyorum."],
    },
    {
        "id": "q2",
        "section": 1,
        "section_title": "Bilgilendirilmiş Onam ve Demografik Bilgiler",
        "number": "2",
        "label": "Öğrenim gördüğün kurum türü nedir?",
        "short_label": "Kurum Türü",
        "type": "single",
        "options": [
            "Devlet Fen Lisesi",
            "Özel Ortaokul",
            "Özel Lise",
            "Özel Öğretim Kursu",
        ],
    },
    {
        "id": "q3",
        "section": 1,
        "section_title": "Bilgilendirilmiş Onam ve Demografik Bilgiler",
        "number": "3",
        "label": "Sınıf düzeyin nedir?",
        "short_label": "Sınıf Düzeyi",
        "type": "single",
        "options": [
            "5.",
            "6.",
            "7.",
            "8.",
            "9.",
            "10.",
            "11.",
            "12.",
            "Mezun (Özel Öğretim Kursu)",
        ],
    },
    {
        "id": "q4",
        "section": 1,
        "section_title": "Bilgilendirilmiş Onam ve Demografik Bilgiler",
        "number": "4",
        "label": "Opia platformunda en sık kullanacağın ders modülü hangisidir?",
        "short_label": "Ders Modülü",
        "type": "single",
        "options": ["Fizik", "Kimya", "Biyoloji", "Matematik / Geometri"],
    },
    {
        "id": "q5",
        "section": 1,
        "section_title": "Bilgilendirilmiş Onam ve Demografik Bilgiler",
        "number": "5",
        "label": "Opia'dan önce kullandığın dijital araçlar (Birden fazla seçilebilir):",
        "short_label": "Önceki Dijital Araçlar",
        "type": "multi",
        "options": [
            "PhET",
            "GeoGebra",
            "Desmos",
            "EBA / OGM Materyal",
            "Daha önce kullanmadım",
        ],
    },
    # KISIM 2: Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği (12 Likert items, 60 checkboxes)
    {
        "id": "p1",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "A",
        "dimension_title": "Arayüz Karmaşıklığı ve Bilişsel Yük",
        "number": "1",
        "label": "Opia'nın sadeleştirilmiş ekran düzeni (katlanabilir sağ araç kataloğu ve üst mod seçici), karmaşık simülasyon veya çizim programlarına göre aradığım aracı bulmamı kolaylaştırır.",
        "short_label": "P1 (A)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p2",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "A",
        "dimension_title": "Arayüz Karmaşıklığı ve Bilişsel Yük",
        "number": "2",
        "label": "Çalışma alanının (tuvalin) geniş olması ve ekranda gereksiz menü kalabalığı bulunmaması, deney veya çizim sırasında dikkatimin dağılmasını önler.",
        "short_label": "P2 (A)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p3",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "A",
        "dimension_title": "Arayüz Karmaşıklığı ve Bilişsel Yük",
        "number": "3",
        "label": "Matematik/Geometri modülündeki kutu bloklu matematik klavyesi (kesir, karekök, üs kutucukları) veya sayısal değer giriş penceresi (dokunmatik tuş takımı), klavyeden karmaşık formül/kod yazmaya göre çok daha anlaşılırdır.",
        "short_label": "P3 (A)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p4",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "B",
        "dimension_title": "Ders İçi Araç Geçiş Hızı ve Akıcılık",
        "number": "4",
        "label": "Fizik, Kimya, Biyoloji ve Geometri araçlarına farklı web siteleri veya programlar arasında geçiş yapmadan tek bir çatı altında ulaşabilmek ders takibimi hızlandırır.",
        "short_label": "P4 (B)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p5",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "B",
        "dimension_title": "Ders İçi Araç Geçiş Hızı ve Akıcılık",
        "number": "5",
        "label": "Aynı ders modülü içindeki farklı çalışma alanları arasında (örneğin Geometri'de 2B şekillerden 3B cisim açınımlarına veya Biyoloji'de Diseksiyon Tezgâhı'ndan Mikroskop & Analiz ekranına) tek tıkla geçebilmek zaman kazandırır.",
        "short_label": "P5 (B)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p6",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "B",
        "dimension_title": "Ders İçi Araç Geçiş Hızı ve Akıcılık",
        "number": "6",
        "label": "Hazır deney/çalışma kurulumları (örneğin Fizik'te seri/paralel devre şablonları veya Kimya'da arama kutusuyla cam kap ve kimyasal ekleme) deneye başlama süremi kısaltır.",
        "short_label": "P6 (B)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p7",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "C",
        "dimension_title": "Soyut Kavramları Görselleştirme ve Anlama Kolaylığı",
        "number": "7",
        "label": "Fizik'te canlı kuvvet vektörlerini ve yavaş çekim hareketini görmek ya da Kimya'da Canlı Tepkime Gözlemi ekranından renk değişimi, çökelme ve pH değişimini anlık izlemek soyut konuları kafamda canlandırmamı kolaylaştırır.",
        "short_label": "P7 (C)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p8",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "C",
        "dimension_title": "Soyut Kavramları Görselleştirme ve Anlama Kolaylığı",
        "number": "8",
        "label": "Geometri'de 3 boyutlu cisimlerin açınımını kaydırıcıyla adım adım açıp kapatmak ve kesit/alan/hacim değerlerini eş zamanlı görmek, kitaptaki düz çizimlere kıyasla konuyu daha net anlamamı sağlar.",
        "short_label": "P8 (C)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p9",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "C",
        "dimension_title": "Soyut Kavramları Görselleştirme ve Anlama Kolaylığı",
        "number": "9",
        "label": "Biyoloji'de neşter ve pensle organları incelemek, 40x-1000x optik mikroskopta preparat görmek veya enzim kinetiği/kan grubu testlerini uygulamak, sadece okuyarak veya video izleyerek öğrenmeye göre daha kalıcı olur.",
        "short_label": "P9 (C)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p10",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "D",
        "dimension_title": "Derse Olan İlgi ve Motivasyon",
        "number": "10",
        "label": "Okul laboratuvarında tehlikeli veya malzeme yetersizliği nedeniyle yapamadığımız deneyleri (asit-baz tepkimeleri, elektrik devreleri, canlı diseksiyonu vb.) kendi başıma güvenle deneyebilmek derse olan merakımı artırır.",
        "short_label": "P10 (D)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p11",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "D",
        "dimension_title": "Derse Olan İlgi ve Motivasyon",
        "number": "11",
        "label": "Kendi değerlerimi değiştirerek (örneğin eğik düzlem açısı, çözelti miktarı, fonksiyon parametreleri) sonucu anında gözlemleyebilmek dersi daha eğlenceli ve ilgi çekici hâle getirir.",
        "short_label": "P11 (D)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "p12",
        "section": 2,
        "section_title": "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği",
        "dimension": "D",
        "dimension_title": "Derse Olan İlgi ve Motivasyon",
        "number": "12",
        "label": "Ders çalışırken veya ödev yaparken Opia platformunu tekrar kullanmak isterim.",
        "short_label": "P12 (D)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    # KISIM 3: Sistem Kullanılabilirlik Ölçeği (SUS) (10 Likert items, 50 checkboxes)
    {
        "id": "s1",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "positive",
        "number": "1",
        "label": "Opia platformunu derslerimde ve bireysel çalışmalarımda sık sık kullanmak isterim.",
        "short_label": "SUS 1 (+)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s2",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "negative",
        "number": "2",
        "label": "Opia'yı gereksiz yere karmaşık ve kafa karıştırıcı bulurum.",
        "short_label": "SUS 2 (−)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s3",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "positive",
        "number": "3",
        "label": "Opia'nın kullanımının oldukça kolay olduğunu düşünürüm.",
        "short_label": "SUS 3 (+)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s4",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "negative",
        "number": "4",
        "label": "Opia'yı kullanabilmek için teknik bilgisi yüksek birinin (öğretmenimin veya bir uzmanın) yardımına sürekli ihtiyaç duyacağımı hissederim.",
        "short_label": "SUS 4 (−)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s5",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "positive",
        "number": "5",
        "label": "Opia içindeki farklı araçların ve ekranların (katalog, simülasyon alanı, ölçüm göstergeleri) birbiriyle uyumlu ve düzenli çalıştığını görürüm.",
        "short_label": "SUS 5 (+)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s6",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "negative",
        "number": "6",
        "label": "Opia'nın ekran tasarımında ve araçlarında birbiriyle çelişen, tutarsız çok fazla şey olduğunu düşünürüm.",
        "short_label": "SUS 6 (−)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s7",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "positive",
        "number": "7",
        "label": "Çoğu öğrencinin Opia'yı kullanmayı çok kısa sürede öğrenebileceğini düşünürüm.",
        "short_label": "SUS 7 (+)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s8",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "negative",
        "number": "8",
        "label": "Opia'yı kullanmayı oldukça zahmetli ve yorucu bulurum.",
        "short_label": "SUS 8 (−)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s9",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "positive",
        "number": "9",
        "label": "Opia üzerinde deney veya çizim yaparken kendimi güvende ve kontrol sahibi hissederim (hata yapmaktan çekinmem).",
        "short_label": "SUS 9 (+)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
    {
        "id": "s10",
        "section": 3,
        "section_title": "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu",
        "polarity": "negative",
        "number": "10",
        "label": "Opia'yı rahatça kullanmaya başlamadan önce pek çok karmaşık kural ve menü öğrenmem gerekir.",
        "short_label": "SUS 10 (−)",
        "type": "likert",
        "options": [1, 2, 3, 4, 5],
    },
]

QUESTION_MAP: Dict[str, Dict[str, Any]] = {q["id"]: q for q in QUESTIONS}
DEMOGRAPHIC_IDS: List[str] = ["q1", "q2", "q3", "q4", "q5"]
PEDAGOGIC_IDS: List[str] = [f"p{i}" for i in range(1, 13)]
SUS_IDS: List[str] = [f"s{i}" for i in range(1, 11)]
ALL_QUESTION_IDS: List[str] = DEMOGRAPHIC_IDS + PEDAGOGIC_IDS + SUS_IDS


def tr_lower(text: str) -> str:
    """Turkish-safe lowercase conversion (handles dotted İ and dotless I)."""
    if not text:
        return ""
    return text.replace("İ", "i").replace("I", "ı").lower()


def tr_fold(text: str) -> str:
    """ASCII-folded Turkish normalization for fuzzy matching."""
    s = tr_lower(text)
    s = (
        s.replace("ı", "i")
        .replace("ğ", "g")
        .replace("ü", "u")
        .replace("ş", "s")
        .replace("ö", "o")
        .replace("ç", "c")
        .replace("â", "a")
        .replace("î", "i")
        .replace("û", "u")
    )
    s = unicodedata.normalize("NFKD", s)
    return "".join(ch for ch in s if not unicodedata.combining(ch))


def coerce_likert(value: Any) -> Optional[int]:
    """Convert raw Likert value to int 1..5 or None."""
    if value is None or value == "":
        return None
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        v = int(round(value))
        return v if 1 <= v <= 5 else None
    s = str(value).strip()
    if s in {"1", "2", "3", "4", "5"}:
        return int(s)
    try:
        fv = float(s.replace(",", "."))
        v = int(round(fv))
        return v if 1 <= v <= 5 and abs(fv - v) < 1e-6 else None
    except ValueError:
        return None


def compute_sus_score(answers: Dict[str, Any]) -> Optional[float]:
    """Compute standard SUS score (0-100). Returns None unless all 10 items are present."""
    total = 0.0
    for qid in SUS_IDS:
        val = coerce_likert(answers.get(qid))
        if val is None:
            return None
        q = QUESTION_MAP[qid]
        if q["polarity"] == "positive":
            total += val - 1
        else:
            total += 5 - val
    return round(total * 2.5, 2)


def compute_pedagogic_mean(answers: Dict[str, Any]) -> Optional[float]:
    """Compute mean of available Kısım 2 Likert items (1..5)."""
    vals = [coerce_likert(answers.get(qid)) for qid in PEDAGOGIC_IDS]
    present = [v for v in vals if v is not None]
    if not present:
        return None
    return round(sum(present) / len(present), 3)


def sus_grade_and_label(score: Optional[float]) -> Dict[str, str]:
    """Bangor et al. (2008/2009) adjective rating and grade scale for SUS."""
    if score is None:
        return {"grade": "-", "adjective": "Yetersiz Veri", "acceptability": "-"}
    if score >= 84.1:
        return {"grade": "A+", "adjective": "Mükemmel (En İyi)", "acceptability": "Kabul Edilebilir"}
    if score >= 80.8:
        return {"grade": "A", "adjective": "Mükemmel", "acceptability": "Kabul Edilebilir"}
    if score >= 78.9:
        return {"grade": "A-", "adjective": "Çok İyi", "acceptability": "Kabul Edilebilir"}
    if score >= 77.2:
        return {"grade": "B+", "adjective": "İyi", "acceptability": "Kabul Edilebilir"}
    if score >= 74.1:
        return {"grade": "B", "adjective": "İyi", "acceptability": "Kabul Edilebilir"}
    if score >= 72.6:
        return {"grade": "B-", "adjective": "İyi", "acceptability": "Kabul Edilebilir"}
    if score >= 71.1:
        return {"grade": "C+", "adjective": "Orta Üstü", "acceptability": "Kabul Edilebilir"}
    if score >= 65.0:
        return {"grade": "C", "adjective": "Orta", "acceptability": "Sınırda"}
    if score >= 62.7:
        return {"grade": "C-", "adjective": "Orta Altı", "acceptability": "Sınırda"}
    if score >= 51.7:
        return {"grade": "D", "adjective": "Zayıf", "acceptability": "Sınırda / Düşük"}
    return {"grade": "F", "adjective": "Kabul Edilemez", "acceptability": "Kabul Edilemez"}


def sanitize_answers(raw: Dict[str, Any]) -> Dict[str, Any]:
    """Normalize and validate an answers dict against the Opia schema."""
    cleaned: Dict[str, Any] = {}
    for q in QUESTIONS:
        qid = q["id"]
        val = raw.get(qid)
        if q["type"] == "multi":
            if val is None or val == "":
                cleaned[qid] = []
            elif isinstance(val, list):
                valid = [str(x) for x in val if str(x) in q["options"]]
                # Deduplicate preserving order
                cleaned[qid] = list(dict.fromkeys(valid))
            else:
                s = str(val)
                cleaned[qid] = [s] if s in q["options"] else []
        elif q["type"] == "single":
            if val is None or val == "":
                cleaned[qid] = None
            else:
                s = str(val)
                cleaned[qid] = s if s in q["options"] else None
        else:  # likert
            cleaned[qid] = coerce_likert(val)
    return cleaned


def get_schema_payload() -> Dict[str, Any]:
    """Return serializable schema payload for API clients."""
    total_boxes = sum(len(q["options"]) for q in QUESTIONS)
    return {
        "title": SURVEY_TITLE,
        "subtitle": SURVEY_SUBTITLE,
        "likert_labels": LIKERT_LABELS,
        "dimensions": DIMENSIONS,
        "questions": QUESTIONS,
        "reverse_items": [q["id"] for q in QUESTIONS if q.get("polarity") == "negative"],
        "positive_sus_items": [q["id"] for q in QUESTIONS if q["section"] == 3 and q.get("polarity") == "positive"],
        "total_questions": len(QUESTIONS),
        "total_checkboxes": total_boxes,
    }
