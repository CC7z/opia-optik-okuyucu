package com.opia.omr

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

object QualityAnalyzer {
    const val DECLINED_CONSENT = "Hayır, katılmak istemiyorum."
    const val APPROVED_CONSENT = "Evet, onaylıyorum."

    val REVERSE_ITEM_IDS = listOf("s2", "s4", "s6", "s8", "s10")
    val POSITIVE_SUS_IDS = listOf("s1", "s3", "s5", "s7", "s9")

    private val ANTONYM_PAIRS = listOf(
        Triple("s3", "s2", "S3 (kullanımı kolay) ↔ S2 (gereksiz karmaşık)"),
        Triple("s3", "s8", "S3 (kullanımı kolay) ↔ S8 (zahmetli ve yorucu)"),
        Triple("s5", "s6", "S5 (araçlar uyumlu/düzenli) ↔ S6 (tutarsız/çelişen)"),
        Triple("s7", "s10", "S7 (kısa sürede öğrenilir) ↔ S10 (çok kural öğrenmek gerekir)"),
        Triple("p1", "s2", "P1 (sade düzen kolaylaştırır) ↔ S2 (gereksiz karmaşık)")
    )

    fun isConsentDeclined(answers: JSONObject?): Boolean {
        if (answers == null) return false
        return answers.optString("q1", "").trim() == DECLINED_CONSENT
    }

    private fun stdev(vals: List<Double>): Double {
        if (vals.size < 2) return 0.0
        val m = vals.average()
        val ss = vals.sumOf { (it - m) * (it - m) }
        return sqrt(ss / (vals.size - 1))
    }

    private fun r2(v: Double): Double = (v * 100.0).roundToInt() / 100.0

    private fun maxLongString(values: List<Int?>): Pair<Int, Int?> {
        var bestLen = 0
        var bestVal: Int? = null
        var curLen = 0
        var curVal: Int? = null
        for (v in values) {
            if (v == null) {
                curLen = 0; curVal = null; continue
            }
            if (v == curVal) curLen++ else { curVal = v; curLen = 1 }
            if (curLen > bestLen) { bestLen = curLen; bestVal = curVal }
        }
        return bestLen to bestVal
    }

    private fun hasStaircasePattern(values: List<Int?>): Boolean {
        val present = values.filterNotNull()
        if (present.size < 10) return false
        var steps = 0
        for (i in 1 until present.size) {
            if (abs(present[i] - present[i - 1]) == 1) steps++
        }
        return (steps.toDouble() / (present.size - 1)) >= 0.82
    }

    fun analyze(answers: JSONObject): JSONObject {
        val pVals = SurveySchema.PEDAGOGIC_IDS.map { SurveySchema.coerceLikert(answers.opt(it)) }
        val sVals = SurveySchema.SUS_IDS.map { SurveySchema.coerceLikert(answers.opt(it)) }
        val sPosPresent = POSITIVE_SUS_IDS.mapNotNull { SurveySchema.coerceLikert(answers.opt(it)) }
        val sNegPresent = REVERSE_ITEM_IDS.mapNotNull { SurveySchema.coerceLikert(answers.opt(it)) }
        val sNegRev = sNegPresent.map { 6 - it }
        val sAllPresent = sVals.filterNotNull()
        val pAllPresent = pVals.filterNotNull()
        val all22 = pVals + sVals
        val all22Present = all22.filterNotNull()

        val susPosMean = if (sPosPresent.isNotEmpty()) r2(sPosPresent.average()) else null
        val susNegRawMean = if (sNegPresent.isNotEmpty()) r2(sNegPresent.average()) else null
        val susNegRevMean = if (sNegRev.isNotEmpty()) r2(sNegRev.average()) else null
        val pnDisc = if (susPosMean != null && susNegRevMean != null) r2(abs(susPosMean - susNegRevMean)) else null

        val susRawSd = if (sAllPresent.size >= 2) r2(stdev(sAllPresent.map { it.toDouble() })) else null
        val susRawMean = if (sAllPresent.isNotEmpty()) r2(sAllPresent.average()) else null
        val (maxLsAll, lsVal) = maxLongString(all22)
        val (maxLsSus, lsSusVal) = maxLongString(sVals)

        val pedMean = SurveySchema.computePedagogicMean(answers)
        val susScore = SurveySchema.computeSusScore(answers)

        val antonymHits = mutableListOf<String>()
        var strongAntonyms = 0
        for ((posId, negId, desc) in ANTONYM_PAIRS) {
            val pv = SurveySchema.coerceLikert(answers.opt(posId)) ?: continue
            val nv = SurveySchema.coerceLikert(answers.opt(negId)) ?: continue
            if ((pv >= 4 && nv >= 4) || (pv <= 2 && nv <= 2)) {
                antonymHits.add("$desc ($pv ve $nv)")
                if (abs((pv + nv) - 6) >= 3) strongAntonyms++
            }
        }

        val synA = SurveySchema.coerceLikert(answers.opt("p12"))
        val synB = SurveySchema.coerceLikert(answers.opt("s1"))
        val synMismatch = synA != null && synB != null && abs(synA - synB) >= 3

        val withinSd = if (sPosPresent.size >= 4 && sNegPresent.size >= 4) {
            r2(0.5 * (stdev(sPosPresent.map { it.toDouble() }) + stdev(sNegPresent.map { it.toDouble() })))
        } else null

        if (sAllPresent.size < 6 && pAllPresent.size < 6) {
            return JSONObject()
                .put("flag", "clean")
                .put("label", "Yetersiz Madde")
                .put("risk_score", 0)
                .put("pn_discrepancy", pnDisc ?: JSONObject.NULL)
                .put("sus_pos_mean", susPosMean ?: JSONObject.NULL)
                .put("sus_neg_raw_mean", susNegRawMean ?: JSONObject.NULL)
                .put("sus_neg_rev_mean", susNegRevMean ?: JSONObject.NULL)
                .put("sus_raw_sd", susRawSd ?: JSONObject.NULL)
                .put("within_polarity_sd", withinSd ?: JSONObject.NULL)
                .put("max_longstring", maxLsAll)
                .put("sus_longstring", maxLsSus)
                .put("antonym_contradictions", antonymHits.size)
                .put("antonym_details", JSONArray(antonymHits))
                .put("reasons", JSONArray(listOf("Likert maddelerinin çoğu boş olduğu için tutarlılık analizi sınırlı.")))
        }

        var risk = 0
        val reasons = mutableListOf<String>()

        if (pnDisc != null) {
            if (pnDisc >= 2.0) {
                risk += 45
                reasons.add("Ters madde çelişkisi çok yüksek (D_PN=${"%.2f".format(pnDisc)}): olumlu ort. ${"%.2f".format(susPosMean)}, ters çevrilmiş olumsuz ort. ${"%.2f".format(susNegRevMean)}.")
            } else if (pnDisc >= 1.35) {
                risk += 24
                reasons.add("Olumlu ve ters kodlu SUS maddeleri arasında belirgin tutarsızlık (D_PN=${"%.2f".format(pnDisc)}).")
            }
        }

        if (sAllPresent.size >= 8 && susRawSd != null && susRawMean != null) {
            if (susRawSd <= 0.45 && abs(susRawMean - 3.0) >= 0.65) {
                risk += 45
                reasons.add("Düz çizgi (straightlining): olumlu ve ters SUS maddelerine neredeyse aynı puan verilmiş (ham SS=${"%.2f".format(susRawSd)}, ort=${"%.2f".format(susRawMean)}).")
            } else if (all22Present.size >= 18 && stdev(all22Present.map { it.toDouble() }) <= 0.15) {
                risk += 40
                reasons.add("Tüm 22 Likert maddesinde aynı seçenek işaretlenmiş (sıfır varyans).")
            }
        }

        when {
            antonymHits.size >= 3 -> {
                risk += 38
                reasons.add("${antonymHits.size} zıt anlamlı madde çiftinde doğrudan çelişki tespit edildi.")
            }
            antonymHits.size == 2 -> {
                risk += if (strongAntonyms >= 1) 20 else 15
                reasons.add("2 zıt anlamlı madde çiftinde çelişki: ${antonymHits.take(2).joinToString("; ")}.")
            }
            antonymHits.size == 1 && strongAntonyms >= 1 -> {
                risk += 10
                reasons.add("Zıt madde çelişkisi: ${antonymHits[0]}.")
            }
        }

        if (synMismatch) {
            risk += 15
            reasons.add("Eş anlamlı maddelerde zıt yanıt: P12 (tekrar kullanmak isterim) ↔ S1 (sık sık kullanmak isterim) ($synA vs $synB).")
        }

        if (maxLsAll >= 15) {
            risk += 35
            reasons.add("Ardışık $maxLsAll maddede hep '$lsVal' işaretlenmiş (uzun seri).")
        } else if (maxLsSus >= 6 && lsSusVal != 3) {
            risk += 28
            reasons.add("Ters kodlu SUS ölçeğinde ardışık $maxLsSus maddede hep '$lsSusVal' işaretlenmiş.")
        }

        if (withinSd != null && withinSd >= 1.35) {
            risk += 22
            reasons.add("Aynı yönlü SUS maddeleri içinde aşırı dağınık/rastgele puanlama (iç SS=${"%.2f".format(withinSd)}).")
        }

        if (pedMean != null && susScore != null) {
            if (pedMean >= 4.15 && susScore < 47.5) {
                risk += 25
                reasons.add("Ölçekler arası çelişki: Kısım 2 ortalaması çok yüksek (${"%.2f".format(pedMean)}/5) ancak SUS skoru çok düşük (${"%.1f".format(susScore)}).")
            } else if (pedMean <= 2.25 && susScore > 75.0) {
                risk += 25
                reasons.add("Ölçekler arası çelişki: Kısım 2 ortalaması çok düşük (${"%.2f".format(pedMean)}/5) ancak SUS skoru çok yüksek (${"%.1f".format(susScore)}).")
            }
        }

        if (hasStaircasePattern(pVals) && (pnDisc ?: 0.0) >= 0.8) {
            risk += 18
            reasons.add("Kısım 2 maddelerinde mekanik merdiven/desen işaretleme eğilimi.")
        }

        risk = min(100, risk)
        val flag = when {
            risk >= 55 -> "random"
            risk >= 28 -> "suspicious"
            else -> "clean"
        }
        val label = when (flag) {
            "random" -> "Rastgele / Tutarsız"
            "suspicious" -> "Şüpheli"
            else -> "Tutarlı"
        }

        return JSONObject()
            .put("flag", flag)
            .put("label", label)
            .put("risk_score", risk)
            .put("pn_discrepancy", pnDisc ?: JSONObject.NULL)
            .put("sus_pos_mean", susPosMean ?: JSONObject.NULL)
            .put("sus_neg_raw_mean", susNegRawMean ?: JSONObject.NULL)
            .put("sus_neg_rev_mean", susNegRevMean ?: JSONObject.NULL)
            .put("sus_raw_sd", susRawSd ?: JSONObject.NULL)
            .put("within_polarity_sd", withinSd ?: JSONObject.NULL)
            .put("max_longstring", maxLsAll)
            .put("sus_longstring", maxLsSus)
            .put("antonym_contradictions", antonymHits.size)
            .put("antonym_details", JSONArray(antonymHits))
            .put("reasons", JSONArray(reasons))
    }

    fun getReverseItemsMeta(): List<JSONObject> = REVERSE_ITEM_IDS.map { qid ->
        val q = SurveySchema.QUESTION_MAP[qid]!!
        JSONObject()
            .put("id", qid)
            .put("number", q.number)
            .put("short_label", q.shortLabel)
            .put("label", q.label)
            .put("section", "Kısım 3 (SUS)")
            .put("scoring_rule", "Ters kodlanır: 6 − ham puan (SUS katkısı: 5 − ham puan)")
    }
}
