package com.opia.omr

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

data class SurveyDimension(
    val code: String,
    val title: String,
    val shortTitle: String,
    val items: List<String>
)

data class SurveyQuestion(
    val id: String,
    val section: Int,
    val sectionTitle: String,
    val number: String,
    val label: String,
    val shortLabel: String,
    val type: String, // "single" | "multi" | "likert"
    val options: List<Any>,
    val dimension: String? = null,
    val dimensionTitle: String? = null,
    val polarity: String = "positive"
)

data class SusMeta(
    val grade: String,
    val adjective: String,
    val acceptability: String
)

object SurveySchema {
    const val SURVEY_TITLE = "Opia TÜBİTAK 2204-A Öğrenci Anketi"
    const val SURVEY_SUBTITLE = "İnteraktif ders anlatımı ve sanal deneyler"
    const val DEFAULT_THRESHOLD = 0.12

    val LIKERT_LABELS = linkedMapOf(
        1 to "Kesinlikle Katılmıyorum",
        2 to "Katılmıyorum",
        3 to "Kararsızım",
        4 to "Katılıyorum",
        5 to "Kesinlikle Katılıyorum"
    )

    val DIMENSIONS = listOf(
        SurveyDimension("A", "Arayüz Karmaşıklığı ve Bilişsel Yük", "Arayüz & Bilişsel Yük", listOf("p1", "p2", "p3")),
        SurveyDimension("B", "Ders İçi Araç Geçiş Hızı ve Akıcılık", "Geçiş Hızı & Akıcılık", listOf("p4", "p5", "p6")),
        SurveyDimension("C", "Soyut Kavramları Görselleştirme ve Anlama Kolaylığı", "Görselleştirme & Anlama", listOf("p7", "p8", "p9")),
        SurveyDimension("D", "Derse Olan İlgi ve Motivasyon", "İlgi & Motivasyon", listOf("p10", "p11", "p12"))
    )

    private const val S1_TITLE = "Bilgilendirilmiş Onam ve Demografik Bilgiler"
    private const val S2_TITLE = "Karşılaştırmalı Pedagojik ve Arayüz Değerlendirme Ölçeği"
    private const val S3_TITLE = "Sistem Kullanılabilirlik Ölçeği (SUS) - Öğrenci Uyarlanmış Formu"

    val QUESTIONS: List<SurveyQuestion> = listOf(
        // KISIM 1 (5 questions, 24 checkboxes)
        SurveyQuestion("q1", 1, S1_TITLE, "1", "Araştırmaya gönüllü olarak katılmayı onaylıyorum.", "Onam", "single",
            listOf("Evet, onaylıyorum.", "Hayır, katılmak istemiyorum.")),
        SurveyQuestion("q2", 1, S1_TITLE, "2", "Öğrenim gördüğün kurum türü nedir?", "Kurum Türü", "single",
            listOf("Devlet Fen Lisesi", "Özel Ortaokul", "Özel Lise", "Özel Öğretim Kursu")),
        SurveyQuestion("q3", 1, S1_TITLE, "3", "Sınıf düzeyin nedir?", "Sınıf Düzeyi", "single",
            listOf("5.", "6.", "7.", "8.", "9.", "10.", "11.", "12.", "Mezun (Özel Öğretim Kursu)")),
        SurveyQuestion("q4", 1, S1_TITLE, "4", "Opia platformunda en sık kullanacağın ders modülü hangisidir?", "Ders Modülü", "single",
            listOf("Fizik", "Kimya", "Biyoloji", "Matematik / Geometri")),
        SurveyQuestion("q5", 1, S1_TITLE, "5", "Opia'dan önce kullandığın dijital araçlar (Birden fazla seçilebilir):", "Önceki Dijital Araçlar", "multi",
            listOf("PhET", "GeoGebra", "Desmos", "EBA / OGM Materyal", "Daha önce kullanmadım")),
        // KISIM 2 (12 Likert items, 60 checkboxes)
        SurveyQuestion("p1", 2, S2_TITLE, "1", "Opia'nın sadeleştirilmiş ekran düzeni (katlanabilir sağ araç kataloğu ve üst mod seçici), karmaşık simülasyon veya çizim programlarına göre aradığım aracı bulmamı kolaylaştırır.", "P1 (A)", "likert",
            listOf(1, 2, 3, 4, 5), "A", "Arayüz Karmaşıklığı ve Bilişsel Yük"),
        SurveyQuestion("p2", 2, S2_TITLE, "2", "Çalışma alanının (tuvalin) geniş olması ve ekranda gereksiz menü kalabalığı bulunmaması, deney veya çizim sırasında dikkatimin dağılmasını önler.", "P2 (A)", "likert",
            listOf(1, 2, 3, 4, 5), "A", "Arayüz Karmaşıklığı ve Bilişsel Yük"),
        SurveyQuestion("p3", 2, S2_TITLE, "3", "Matematik/Geometri modülündeki kutu bloklu matematik klavyesi (kesir, karekök, üs kutucukları) veya sayısal değer giriş penceresi (dokunmatik tuş takımı), klavyeden karmaşık formül/kod yazmaya göre çok daha anlaşılırdır.", "P3 (A)", "likert",
            listOf(1, 2, 3, 4, 5), "A", "Arayüz Karmaşıklığı ve Bilişsel Yük"),
        SurveyQuestion("p4", 2, S2_TITLE, "4", "Fizik, Kimya, Biyoloji ve Geometri araçlarına farklı web siteleri veya programlar arasında geçiş yapmadan tek bir çatı altında ulaşabilmek ders takibimi hızlandırır.", "P4 (B)", "likert",
            listOf(1, 2, 3, 4, 5), "B", "Ders İçi Araç Geçiş Hızı ve Akıcılık"),
        SurveyQuestion("p5", 2, S2_TITLE, "5", "Aynı ders modülü içindeki farklı çalışma alanları arasında (örneğin Geometri'de 2B şekillerden 3B cisim açınımlarına veya Biyoloji'de Diseksiyon Tezgâhı'ndan Mikroskop & Analiz ekranına) tek tıkla geçebilmek zaman kazandırır.", "P5 (B)", "likert",
            listOf(1, 2, 3, 4, 5), "B", "Ders İçi Araç Geçiş Hızı ve Akıcılık"),
        SurveyQuestion("p6", 2, S2_TITLE, "6", "Hazır deney/çalışma kurulumları (örneğin Fizik'te seri/paralel devre şablonları veya Kimya'da arama kutusuyla cam kap ve kimyasal ekleme) deneye başlama süremi kısaltır.", "P6 (B)", "likert",
            listOf(1, 2, 3, 4, 5), "B", "Ders İçi Araç Geçiş Hızı ve Akıcılık"),
        SurveyQuestion("p7", 2, S2_TITLE, "7", "Fizik'te canlı kuvvet vektörlerini ve yavaş çekim hareketini görmek ya da Kimya'da Canlı Tepkime Gözlemi ekranından renk değişimi, çökelme ve pH değişimini anlık izlemek soyut konuları kafamda canlandırmamı kolaylaştırır.", "P7 (C)", "likert",
            listOf(1, 2, 3, 4, 5), "C", "Soyut Kavramları Görselleştirme ve Anlama Kolaylığı"),
        SurveyQuestion("p8", 2, S2_TITLE, "8", "Geometri'de 3 boyutlu cisimlerin açınımını kaydırıcıyla adım adım açıp kapatmak ve kesit/alan/hacim değerlerini eş zamanlı görmek, kitaptaki düz çizimlere kıyasla konuyu daha net anlamamı sağlar.", "P8 (C)", "likert",
            listOf(1, 2, 3, 4, 5), "C", "Soyut Kavramları Görselleştirme ve Anlama Kolaylığı"),
        SurveyQuestion("p9", 2, S2_TITLE, "9", "Biyoloji'de neşter ve pensle organları incelemek, 40x-1000x optik mikroskopta preparat görmek veya enzim kinetiği/kan grubu testlerini uygulamak, sadece okuyarak veya video izleyerek öğrenmeye göre daha kalıcı olur.", "P9 (C)", "likert",
            listOf(1, 2, 3, 4, 5), "C", "Soyut Kavramları Görselleştirme ve Anlama Kolaylığı"),
        SurveyQuestion("p10", 2, S2_TITLE, "10", "Okul laboratuvarında tehlikeli veya malzeme yetersizliği nedeniyle yapamadığımız deneyleri (asit-baz tepkimeleri, elektrik devreleri, canlı diseksiyonu vb.) kendi başıma güvenle deneyebilmek derse olan merakımı artırır.", "P10 (D)", "likert",
            listOf(1, 2, 3, 4, 5), "D", "Derse Olan İlgi ve Motivasyon"),
        SurveyQuestion("p11", 2, S2_TITLE, "11", "Kendi değerlerimi değiştirerek (örneğin eğik düzlem açısı, çözelti miktarı, fonksiyon parametreleri) sonucu anında gözlemleyebilmek dersi daha eğlenceli ve ilgi çekici hâle getirir.", "P11 (D)", "likert",
            listOf(1, 2, 3, 4, 5), "D", "Derse Olan İlgi ve Motivasyon"),
        SurveyQuestion("p12", 2, S2_TITLE, "12", "Ders çalışırken veya ödev yaparken Opia platformunu tekrar kullanmak isterim.", "P12 (D)", "likert",
            listOf(1, 2, 3, 4, 5), "D", "Derse Olan İlgi ve Motivasyon"),
        // KISIM 3 (10 SUS items, 50 checkboxes)
        SurveyQuestion("s1", 3, S3_TITLE, "1", "Opia platformunu derslerimde ve bireysel çalışmalarımda sık sık kullanmak isterim.", "SUS 1 (+)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "positive"),
        SurveyQuestion("s2", 3, S3_TITLE, "2", "Opia'yı gereksiz yere karmaşık ve kafa karıştırıcı bulurum.", "SUS 2 (−)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "negative"),
        SurveyQuestion("s3", 3, S3_TITLE, "3", "Opia'nın kullanımının oldukça kolay olduğunu düşünürüm.", "SUS 3 (+)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "positive"),
        SurveyQuestion("s4", 3, S3_TITLE, "4", "Opia'yı kullanabilmek için teknik bilgisi yüksek birinin (öğretmenimin veya bir uzmanın) yardımına sürekli ihtiyaç duyacağımı hissederim.", "SUS 4 (−)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "negative"),
        SurveyQuestion("s5", 3, S3_TITLE, "5", "Opia içindeki farklı araçların ve ekranların (katalog, simülasyon alanı, ölçüm göstergeleri) birbiriyle uyumlu ve düzenli çalıştığını görürüm.", "SUS 5 (+)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "positive"),
        SurveyQuestion("s6", 3, S3_TITLE, "6", "Opia'nın ekran tasarımında ve araçlarında birbiriyle çelişen, tutarsız çok fazla şey olduğunu düşünürüm.", "SUS 6 (−)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "negative"),
        SurveyQuestion("s7", 3, S3_TITLE, "7", "Çoğu öğrencinin Opia'yı kullanmayı çok kısa sürede öğrenebileceğini düşünürüm.", "SUS 7 (+)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "positive"),
        SurveyQuestion("s8", 3, S3_TITLE, "8", "Opia'yı kullanmayı oldukça zahmetli ve yorucu bulurum.", "SUS 8 (−)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "negative"),
        SurveyQuestion("s9", 3, S3_TITLE, "9", "Opia üzerinde deney veya çizim yaparken kendimi güvende ve kontrol sahibi hissederim (hata yapmaktan çekinmem).", "SUS 9 (+)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "positive"),
        SurveyQuestion("s10", 3, S3_TITLE, "10", "Opia'yı rahatça kullanmaya başlamadan önce pek çok karmaşık kural ve menü öğrenmem gerekir.", "SUS 10 (−)", "likert",
            listOf(1, 2, 3, 4, 5), polarity = "negative")
    )

    val QUESTION_MAP: Map<String, SurveyQuestion> = QUESTIONS.associateBy { it.id }
    val DEMOGRAPHIC_IDS = listOf("q1", "q2", "q3", "q4", "q5")
    val PEDAGOGIC_IDS = (1..12).map { "p$it" }
    val SUS_IDS = (1..10).map { "s$it" }
    val ALL_QUESTION_IDS = DEMOGRAPHIC_IDS + PEDAGOGIC_IDS + SUS_IDS

    fun trLower(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        return text.replace('İ', 'i').replace('I', 'ı').lowercase(Locale.ROOT)
    }

    fun trFold(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        val s = trLower(text)
            .replace('ı', 'i')
            .replace('ğ', 'g')
            .replace('ü', 'u')
            .replace('ş', 's')
            .replace('ö', 'o')
            .replace('ç', 'c')
            .replace('â', 'a')
            .replace('î', 'i')
            .replace('û', 'u')
        val norm = Normalizer.normalize(s, Normalizer.Form.NFKD)
        return buildString(norm.length) {
            for (ch in norm) {
                if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                    append(ch)
                }
            }
        }
    }

    fun coerceLikert(value: Any?): Int? {
        if (value == null || value === JSONObject.NULL) return null
        if (value is Boolean) return null
        if (value is Number) {
            val d = value.toDouble()
            val v = d.roundToInt()
            return if (v in 1..5 && abs(d - v) < 1e-6) v else null
        }
        val s = value.toString().trim()
        if (s.isEmpty()) return null
        if (s in setOf("1", "2", "3", "4", "5")) return s.toInt()
        val fv = s.replace(',', '.').toDoubleOrNull() ?: return null
        val v = fv.roundToInt()
        return if (v in 1..5 && abs(fv - v) < 1e-6) v else null
    }

    fun computeSusScore(answers: JSONObject): Double? {
        var total = 0.0
        for (qid in SUS_IDS) {
            val v = coerceLikert(answers.opt(qid)) ?: return null
            val q = QUESTION_MAP[qid]!!
            total += if (q.polarity == "positive") (v - 1) else (5 - v)
        }
        return (total * 2.5 * 100.0).roundToInt() / 100.0
    }

    fun computePedagogicMean(answers: JSONObject): Double? {
        val vals = PEDAGOGIC_IDS.mapNotNull { coerceLikert(answers.opt(it)) }
        if (vals.isEmpty()) return null
        return (vals.average() * 1000.0).roundToInt() / 1000.0
    }

    fun susGradeAndLabel(score: Double?): SusMeta {
        if (score == null) return SusMeta("-", "Yetersiz Veri", "-")
        return when {
            score >= 84.1 -> SusMeta("A+", "Mükemmel (En İyi)", "Kabul Edilebilir")
            score >= 80.8 -> SusMeta("A", "Mükemmel", "Kabul Edilebilir")
            score >= 78.9 -> SusMeta("A-", "Çok İyi", "Kabul Edilebilir")
            score >= 77.2 -> SusMeta("B+", "İyi", "Kabul Edilebilir")
            score >= 74.1 -> SusMeta("B", "İyi", "Kabul Edilebilir")
            score >= 72.6 -> SusMeta("B-", "İyi", "Kabul Edilebilir")
            score >= 71.1 -> SusMeta("C+", "Orta Üstü", "Kabul Edilebilir")
            score >= 65.0 -> SusMeta("C", "Orta", "Sınırda")
            score >= 62.7 -> SusMeta("C-", "Orta Altı", "Sınırda")
            score >= 51.7 -> SusMeta("D", "Zayıf", "Sınırda / Düşük")
            else -> SusMeta("F", "Kabul Edilemez", "Kabul Edilemez")
        }
    }

    fun sanitizeAnswers(raw: JSONObject): JSONObject {
        val out = JSONObject()
        for (q in QUESTIONS) {
            val v = raw.opt(q.id)
            when (q.type) {
                "multi" -> {
                    val validOpts = q.options.map { it.toString() }.toSet()
                    val seen = linkedSetOf<String>()
                    when (v) {
                        is JSONArray -> {
                            for (i in 0 until v.length()) {
                                val s = v.optString(i, "")
                                if (s in validOpts) seen.add(s)
                            }
                        }
                        is String -> if (v in validOpts) seen.add(v)
                    }
                    val arr = JSONArray()
                    seen.forEach { arr.put(it) }
                    out.put(q.id, arr)
                }
                "single" -> {
                    val validOpts = q.options.map { it.toString() }.toSet()
                    val s = if (v == null || v === JSONObject.NULL) "" else v.toString()
                    if (s in validOpts) out.put(q.id, s) else out.put(q.id, JSONObject.NULL)
                }
                else -> {
                    val lv = coerceLikert(v)
                    if (lv != null) out.put(q.id, lv) else out.put(q.id, JSONObject.NULL)
                }
            }
        }
        return out
    }

    fun getSchemaPayload(canonicalW: Int, canonicalH: Int): JSONObject {
        val labelsObj = JSONObject()
        LIKERT_LABELS.forEach { (k, v) -> labelsObj.put(k.toString(), v) }

        val dimsArr = JSONArray()
        for (d in DIMENSIONS) {
            dimsArr.put(
                JSONObject()
                    .put("code", d.code)
                    .put("title", d.title)
                    .put("short_title", d.shortTitle)
                    .put("items", JSONArray(d.items))
            )
        }

        val qsArr = JSONArray()
        var totalBoxes = 0
        for (q in QUESTIONS) {
            totalBoxes += q.options.size
            val qObj = JSONObject()
                .put("id", q.id)
                .put("section", q.section)
                .put("section_title", q.sectionTitle)
                .put("number", q.number)
                .put("label", q.label)
                .put("short_label", q.shortLabel)
                .put("type", q.type)
                .put("options", JSONArray(q.options))
            if (q.dimension != null) qObj.put("dimension", q.dimension)
            if (q.dimensionTitle != null) qObj.put("dimension_title", q.dimensionTitle)
            if (q.section == 3) qObj.put("polarity", q.polarity)
            qsArr.put(qObj)
        }

        return JSONObject()
            .put("title", SURVEY_TITLE)
            .put("subtitle", SURVEY_SUBTITLE)
            .put("likert_labels", labelsObj)
            .put("dimensions", dimsArr)
            .put("questions", qsArr)
            .put("reverse_items", JSONArray(QualityAnalyzer.REVERSE_ITEM_IDS))
            .put("positive_sus_items", JSONArray(QualityAnalyzer.POSITIVE_SUS_IDS))
            .put("total_questions", QUESTIONS.size)
            .put("total_checkboxes", totalBoxes)
            .put("canonical_w", canonicalW)
            .put("canonical_h", canonicalH)
            .put("default_threshold", DEFAULT_THRESHOLD)
    }
}
