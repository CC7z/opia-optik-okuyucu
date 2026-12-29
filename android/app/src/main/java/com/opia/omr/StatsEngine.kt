package com.opia.omr

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt
import kotlin.math.sqrt

object StatsEngine {

    private fun round1(v: Double): Double = (v * 10.0).roundToInt() / 10.0
    private fun round2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
    private fun round3(v: Double): Double = (v * 1000.0).roundToInt() / 1000.0

    private fun sampleVariance(vals: List<Double>): Double {
        if (vals.size < 2) return 0.0
        val mean = vals.average()
        var sumSq = 0.0
        for (x in vals) sumSq += (x - mean) * (x - mean)
        return sumSq / (vals.size - 1)
    }

    private fun median(vals: List<Double>): Double {
        val sorted = vals.sorted()
        val n = sorted.size
        return if (n % 2 == 1) sorted[n / 2] else 0.5 * (sorted[n / 2 - 1] + sorted[n / 2])
    }

    private fun meanSdMed(vals: List<Double>): JSONObject {
        val o = JSONObject()
        if (vals.isEmpty()) {
            o.put("mean", JSONObject.NULL)
            o.put("sd", JSONObject.NULL)
            o.put("median", JSONObject.NULL)
            o.put("min", JSONObject.NULL)
            o.put("max", JSONObject.NULL)
            return o
        }
        val sd = if (vals.size >= 2) sqrt(sampleVariance(vals)) else 0.0
        o.put("mean", round2(vals.average()))
        o.put("sd", round2(sd))
        o.put("median", round2(median(vals)))
        o.put("min", round2(vals.min()))
        o.put("max", round2(vals.max()))
        return o
    }

    fun cronbachAlpha(matrix: List<DoubleArray>): Double? {
        if (matrix.size < 2) return null
        val k = matrix[0].size
        if (k < 2) return null
        var sumItemVar = 0.0
        for (j in 0 until k) {
            sumItemVar += sampleVariance(matrix.map { it[j] })
        }
        val totals = matrix.map { it.sum() }
        val totalVar = sampleVariance(totals)
        if (totalVar <= 1e-12) return null
        val alpha = (k / (k - 1.0)) * (1.0 - (sumItemVar / totalVar))
        return if (alpha.isFinite()) round3(alpha) else null
    }

    private fun itemDistribution(responses: List<JSONObject>, qid: String): JSONObject {
        val q = SurveySchema.QUESTION_MAP[qid]!!
        val counts = IntArray(6)
        val vals = mutableListOf<Double>()
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: continue
            val v = SurveySchema.coerceLikert(ans.opt(qid))
            if (v != null) {
                counts[v]++
                vals.add(v.toDouble())
            }
        }
        val n = vals.size
        val cObj = JSONObject()
        val pObj = JSONObject()
        for (k in 1..5) {
            cObj.put(k.toString(), counts[k])
            pObj.put(k.toString(), if (n > 0) round1(counts[k] * 100.0 / n) else 0.0)
        }
        val st = meanSdMed(vals)
        val agreePct = if (n > 0) round1((counts[4] + counts[5]) * 100.0 / n) else 0.0
        val disagreePct = if (n > 0) round1((counts[1] + counts[2]) * 100.0 / n) else 0.0
        return JSONObject()
            .put("id", qid)
            .put("number", q.number)
            .put("label", q.label)
            .put("short_label", q.shortLabel)
            .put("dimension", q.dimension ?: JSONObject.NULL)
            .put("polarity", q.polarity)
            .put("n", n)
            .put("counts", cObj)
            .put("percentages", pObj)
            .put("mean", st.get("mean"))
            .put("sd", st.get("sd"))
            .put("median", st.get("median"))
            .put("agree_pct", agreePct)
            .put("disagree_pct", disagreePct)
    }

    private fun demographicDistribution(responses: List<JSONObject>, qid: String): JSONObject {
        val q = SurveySchema.QUESTION_MAP[qid]!!
        val opts = q.options.map { it.toString() }
        val counts = linkedMapOf<String, Int>()
        opts.forEach { counts[it] = 0 }
        var answered = 0
        var totalSel = 0

        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: continue
            if (q.type == "multi") {
                val arr = ans.optJSONArray(qid)
                if (arr != null && arr.length() > 0) {
                    answered++
                    for (i in 0 until arr.length()) {
                        val s = arr.optString(i)
                        if (counts.containsKey(s)) {
                            counts[s] = (counts[s] ?: 0) + 1
                            totalSel++
                        }
                    }
                }
            } else {
                val s = if (ans.isNull(qid)) "" else ans.optString(qid, "")
                if (counts.containsKey(s)) {
                    counts[s] = (counts[s] ?: 0) + 1
                    answered++
                    totalSel++
                }
            }
        }

        val totalN = responses.size
        val denom = answered.coerceAtLeast(1)
        val itemsArr = JSONArray()
        for (opt in opts) {
            val c = counts[opt] ?: 0
            itemsArr.put(
                JSONObject()
                    .put("option", opt)
                    .put("count", c)
                    .put("pct", if (answered > 0) round1(c * 100.0 / denom) else 0.0)
                    .put("pct_of_all", if (totalN > 0) round1(c * 100.0 / totalN) else 0.0)
            )
        }
        return JSONObject()
            .put("id", qid)
            .put("number", q.number)
            .put("label", q.label)
            .put("short_label", q.shortLabel)
            .put("type", q.type)
            .put("answered", answered)
            .put("missing", totalN - answered)
            .put("avg_selections", if (q.type == "multi" && answered > 0) round2(totalSel.toDouble() / answered) else JSONObject.NULL)
            .put("items", itemsArr)
    }

    private fun crosstabBy(
        responses: List<JSONObject>,
        optionsOrder: List<String>,
        groupFn: (JSONObject) -> String
    ): JSONArray {
        val groups = linkedMapOf<String, MutableList<JSONObject>>()
        for (r in responses) {
            val g = groupFn(r).ifBlank { "Belirtilmedi" }
            groups.getOrPut(g) { mutableListOf() }.add(r)
        }
        val keys = optionsOrder.filter { groups.containsKey(it) } + groups.keys.filter { it !in optionsOrder }
        val arr = JSONArray()
        for (k in keys) {
            val grp = groups[k]!!
            val pedVals = grp.mapNotNull { SurveySchema.computePedagogicMean(it.optJSONObject("answers") ?: JSONObject()) }
            val susVals = grp.mapNotNull { SurveySchema.computeSusScore(it.optJSONObject("answers") ?: JSONObject()) }
            val pSt = meanSdMed(pedVals)
            val sSt = meanSdMed(susVals)
            val susMean = if (sSt.isNull("mean")) null else sSt.getDouble("mean")
            arr.put(
                JSONObject()
                    .put("group", k)
                    .put("n", grp.size)
                    .put("pedagogic_n", pedVals.size)
                    .put("pedagogic_mean", pSt.get("mean"))
                    .put("pedagogic_sd", pSt.get("sd"))
                    .put("sus_n", susVals.size)
                    .put("sus_mean", sSt.get("mean"))
                    .put("sus_sd", sSt.get("sd"))
                    .put("sus_grade", SurveySchema.susGradeAndLabel(susMean).grade)
            )
        }
        return arr
    }

    fun computeStats(responses: List<JSONObject>): JSONObject {
        val totalN = responses.size
        val srcScan = responses.count { it.optString("source") == "optik_tarama" }
        val srcPhoto = responses.count { it.optString("source") == "optik_fotograf" }
        val srcForms = responses.count { it.optString("source") == "google_forms" }
        val srcManual = responses.count { it.optString("source") == "manuel" }
        val optikTotal = srcScan + srcPhoto

        val consentYes = responses.count { it.optJSONObject("answers")?.optString("q1") == "Evet, onaylıyorum." }
        val consentNo = responses.count { it.optJSONObject("answers")?.optString("q1") == "Hayır, katılmak istemiyorum." }
        val consentPct = if (totalN > 0) round1(consentYes * 100.0 / totalN) else 0.0

        val pedMeans = responses.mapNotNull { SurveySchema.computePedagogicMean(it.optJSONObject("answers") ?: JSONObject()) }
        val pedOverall = meanSdMed(pedMeans)

        val pedMatrix = mutableListOf<DoubleArray>()
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: continue
            val row = DoubleArray(SurveySchema.PEDAGOGIC_IDS.size)
            var ok = true
            for ((i, qid) in SurveySchema.PEDAGOGIC_IDS.withIndex()) {
                val v = SurveySchema.coerceLikert(ans.opt(qid))
                if (v == null) { ok = false; break }
                row[i] = v.toDouble()
            }
            if (ok) pedMatrix.add(row)
        }
        val pedAlpha = cronbachAlpha(pedMatrix)

        val susScores = responses.mapNotNull { SurveySchema.computeSusScore(it.optJSONObject("answers") ?: JSONObject()) }
        val susOverall = meanSdMed(susScores)
        val susMeanVal = if (susOverall.isNull("mean")) null else susOverall.getDouble("mean")
        val susMeta = SurveySchema.susGradeAndLabel(susMeanVal)

        val susMatrix = mutableListOf<DoubleArray>()
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: continue
            val row = DoubleArray(SurveySchema.SUS_IDS.size)
            var ok = true
            for ((i, qid) in SurveySchema.SUS_IDS.withIndex()) {
                val v = SurveySchema.coerceLikert(ans.opt(qid))
                if (v == null) { ok = false; break }
                val pol = SurveySchema.QUESTION_MAP[qid]!!.polarity
                row[i] = if (pol == "positive") v.toDouble() else (6 - v).toDouble()
            }
            if (ok) susMatrix.add(row)
        }
        val susAlpha = cronbachAlpha(susMatrix)

        val labelsObj = JSONObject()
        SurveySchema.LIKERT_LABELS.forEach { (k, v) -> labelsObj.put(k.toString(), v) }

        val srcCounts = JSONObject()
            .put("optik_tarama", srcScan)
            .put("optik_fotograf", srcPhoto)
            .put("google_forms", srcForms)
            .put("manuel", srcManual)

        pedOverall.put("valid_n", pedMeans.size)
            .put("complete_n", pedMatrix.size)
            .put("cronbach_alpha", pedAlpha ?: JSONObject.NULL)

        susOverall.put("valid_n", susScores.size)
            .put("grade", susMeta.grade)
            .put("adjective", susMeta.adjective)
            .put("acceptability", susMeta.acceptability)
            .put("cronbach_alpha", susAlpha ?: JSONObject.NULL)

        val demoArr = JSONArray()
        SurveySchema.DEMOGRAPHIC_IDS.forEach { demoArr.put(demographicDistribution(responses, it)) }

        val dimsArr = JSONArray()
        for (dim in SurveySchema.DIMENSIONS) {
            val vals = mutableListOf<Double>()
            for (r in responses) {
                val ans = r.optJSONObject("answers") ?: continue
                val present = dim.items.mapNotNull { SurveySchema.coerceLikert(ans.opt(it)) }
                if (present.isNotEmpty()) vals.add(present.average())
            }
            val st = meanSdMed(vals)
            dimsArr.put(
                JSONObject()
                    .put("code", dim.code)
                    .put("title", dim.title)
                    .put("short_title", dim.shortTitle)
                    .put("items", JSONArray(dim.items))
                    .put("n", vals.size)
                    .put("mean", st.get("mean"))
                    .put("sd", st.get("sd"))
                    .put("median", st.get("median"))
            )
        }

        val pedItemsArr = JSONArray()
        SurveySchema.PEDAGOGIC_IDS.forEach { pedItemsArr.put(itemDistribution(responses, it)) }

        val histArr = JSONArray()
        for (bStart in 0 until 100 step 10) {
            val bEnd = bStart + 10
            val cnt = susScores.count { if (bEnd == 100) it in bStart.toDouble()..100.0 else it >= bStart && it < bEnd }
            histArr.put(JSONObject().put("range", "$bStart–$bEnd").put("start", bStart).put("end", bEnd).put("count", cnt))
        }

        val susItemsArr = JSONArray()
        SurveySchema.SUS_IDS.forEach { susItemsArr.put(itemDistribution(responses, it)) }

        val crosstabs = JSONObject()
            .put("institution", crosstabBy(responses, SurveySchema.QUESTION_MAP["q2"]!!.options.map { it.toString() }) {
                it.optJSONObject("answers")?.optString("q2", "") ?: ""
            })
            .put("grade", crosstabBy(responses, SurveySchema.QUESTION_MAP["q3"]!!.options.map { it.toString() }) {
                it.optJSONObject("answers")?.optString("q3", "") ?: ""
            })
            .put("module", crosstabBy(responses, SurveySchema.QUESTION_MAP["q4"]!!.options.map { it.toString() }) {
                it.optJSONObject("answers")?.optString("q4", "") ?: ""
            })
            .put("source", crosstabBy(responses, listOf("Optik Okuyucu", "Google Forms", "Manuel")) {
                when (val s = it.optString("source")) {
                    "optik_tarama", "optik_fotograf" -> "Optik Okuyucu"
                    "google_forms" -> "Google Forms"
                    "manuel" -> "Manuel"
                    else -> s
                }
            })

        return JSONObject()
            .put("likert_labels", labelsObj)
            .put(
                "overview",
                JSONObject()
                    .put("total_responses", totalN)
                    .put("optik_total", optikTotal)
                    .put("source_counts", srcCounts)
                    .put("consent_yes", consentYes)
                    .put("consent_no", consentNo)
                    .put("consent_pct", consentPct)
                    .put("pedagogic", pedOverall)
                    .put("sus", susOverall)
            )
            .put("demographics", demoArr)
            .put("pedagogic", JSONObject().put("dimensions", dimsArr).put("items", pedItemsArr))
            .put("sus", JSONObject().put("histogram", histArr).put("items", susItemsArr).put("scores", JSONArray(susScores)))
            .put("crosstabs", crosstabs)
    }
}
