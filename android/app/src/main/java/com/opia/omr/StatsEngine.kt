package com.opia.omr

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

object StatsEngine {

    private val T_CRIT_95 = doubleArrayOf(
        12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228,
        2.201, 2.179, 2.160, 2.145, 2.131, 2.120, 2.110, 2.101, 2.093, 2.086,
        2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042
    )

    private fun r2(v: Double): Double = (v * 100.0).roundToInt() / 100.0
    private fun r3(v: Double): Double = (v * 1000.0).roundToInt() / 1000.0
    private fun r4(v: Double): Double = (v * 10000.0).roundToInt() / 10000.0
    private fun r1(v: Double): Double = (v * 10.0).roundToInt() / 10.0

    private fun tCrit95(df: Int): Double {
        if (df <= 0) return 1.96
        if (df <= 30) return T_CRIT_95[df - 1]
        val z = 1.959964
        return z + (z.pow(3) + z) / (4.0 * df) + (5.0 * z.pow(5) + 16.0 * z.pow(3) + 3.0 * z) / (96.0 * df * df)
    }

    // Lanczos approximation for ln(Gamma(z)) accurate to < 1e-12
    private fun lgamma(z: Double): Double {
        val cof = doubleArrayOf(
            76.18009172947146, -86.50532032941677, 24.01409824083091,
            -1.231739572450155, 0.1208650973866179e-2, -0.5395239384953e-5
        )
        var x = z
        var y = z
        var tmp = x + 5.5
        tmp -= (x + 0.5) * ln(tmp)
        var ser = 1.000000000190015
        for (c in cof) {
            y += 1.0
            ser += c / y
        }
        return -tmp + ln(2.5066282746310005 * ser / x)
    }

    private fun erfcApprox(xIn: Double): Double {
        val z = abs(xIn)
        val t = 1.0 / (1.0 + 0.5 * z)
        val ans = t * exp(
            -z * z - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418 +
                t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 +
                    t * (-0.82215223 + t * 0.17087277))))))))
        )
        return if (xIn >= 0.0) ans else 2.0 - ans
    }

    private fun betacf(a: Double, b: Double, x: Double): Double {
        val fpmin = 1e-30
        val qab = a + b; val qap = a + 1.0; val qam = a - 1.0
        var c = 1.0
        var d = 1.0 - qab * x / qap
        if (abs(d) < fpmin) d = fpmin
        d = 1.0 / d
        var h = d
        for (m in 1..200) {
            val m2 = 2 * m
            var aa = m * (b - m) * x / ((qam + m2) * (a + m2))
            d = 1.0 + aa * d; if (abs(d) < fpmin) d = fpmin
            c = 1.0 + aa / c; if (abs(c) < fpmin) c = fpmin
            d = 1.0 / d; h *= d * c
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
            d = 1.0 + aa * d; if (abs(d) < fpmin) d = fpmin
            c = 1.0 + aa / c; if (abs(c) < fpmin) c = fpmin
            d = 1.0 / d
            val delta = d * c
            h *= delta
            if (abs(delta - 1.0) < 3e-12) break
        }
        return h
    }

    private fun regIncBeta(a: Double, b: Double, x: Double): Double {
        if (x <= 0.0) return 0.0
        if (x >= 1.0) return 1.0
        val bt = exp(lgamma(a + b) - lgamma(a) - lgamma(b) + a * ln(x) + b * ln(1.0 - x))
        return if (x < (a + 1.0) / (a + b + 2.0)) bt * betacf(a, b, x) / a else 1.0 - bt * betacf(b, a, 1.0 - x) / b
    }

    private fun tTwoTailedP(tVal: Double, df: Int): Double {
        if (df <= 0 || !tVal.isFinite()) return 1.0
        val x = df.toDouble() / (df + tVal * tVal)
        return regIncBeta(df / 2.0, 0.5, x).coerceIn(0.0, 1.0)
    }

    private fun chi2UpperP(chi2: Double, df: Int): Double {
        if (df <= 0 || chi2 <= 0.0 || !chi2.isFinite()) return 1.0
        val a = df / 2.0
        val x = chi2 / 2.0
        val gln = lgamma(a)
        if (x < a + 1.0) {
            var ap = a; var s = 1.0 / a; var delta = s
            for (i in 1..200) {
                ap += 1.0
                delta *= x / ap
                s += delta
                if (abs(delta) < abs(s) * 1e-12) break
            }
            val pLow = s * exp(-x + a * ln(x) - gln)
            return (1.0 - pLow).coerceIn(0.0, 1.0)
        }
        var b = x + 1.0 - a
        var c = 1.0 / 1e-30
        var d = 1.0 / b
        var h = d
        for (i in 1..200) {
            val an = -i * (i - a)
            b += 2.0
            d = an * d + b; if (abs(d) < 1e-30) d = 1e-30
            c = b + an / c; if (abs(c) < 1e-30) c = 1e-30
            d = 1.0 / d
            val delta = d * c
            h *= delta
            if (abs(delta - 1.0) < 1e-12) break
        }
        return (exp(-x + a * ln(x) - gln) * h).coerceIn(0.0, 1.0)
    }

    private fun zTwoTailedP(z: Double): Double =
        if (!z.isFinite()) 1.0 else erfcApprox(abs(z) / sqrt(2.0)).coerceIn(0.0, 1.0)

    private fun quantile(sorted: List<Double>, q: Double): Double {
        val n = sorted.size
        if (n == 0) return 0.0
        if (n == 1) return sorted[0]
        val pos = q * (n - 1)
        val lo = floor(pos).toInt()
        val hi = min(n - 1, lo + 1)
        val frac = pos - lo
        return sorted[lo] * (1.0 - frac) + sorted[hi] * frac
    }

    private fun sampleVariance(vals: List<Double>): Double {
        if (vals.size < 2) return 0.0
        val m = vals.average()
        return vals.sumOf { (it - m) * (it - m) } / (vals.size - 1)
    }

    private fun fullDesc(values: List<Double>): JSONObject {
        val o = JSONObject()
        if (values.isEmpty()) {
            return o.put("n", 0)
                .put("mean", JSONObject.NULL).put("sd", JSONObject.NULL).put("se", JSONObject.NULL)
                .put("median", JSONObject.NULL).put("min", JSONObject.NULL).put("max", JSONObject.NULL)
                .put("q1", JSONObject.NULL).put("q3", JSONObject.NULL).put("iqr", JSONObject.NULL)
                .put("ci95_low", JSONObject.NULL).put("ci95_high", JSONObject.NULL)
                .put("skewness", JSONObject.NULL).put("kurtosis", JSONObject.NULL)
                .put("whisker_low", JSONObject.NULL).put("whisker_high", JSONObject.NULL)
                .put("outliers", JSONArray())
        }
        val n = values.size
        val sv = values.sorted()
        val meanV = sv.average()
        val sdV = if (n >= 2) sqrt(sampleVariance(sv)) else 0.0
        val seV = if (n >= 2) sdV / sqrt(n.toDouble()) else 0.0
        val medV = quantile(sv, 0.5)
        val q1 = quantile(sv, 0.25)
        val q3 = quantile(sv, 0.75)
        val iqr = q3 - q1

        val ciLo: Double
        val ciHi: Double
        if (n >= 2) {
            val margin = tCrit95(n - 1) * seV
            ciLo = r2(meanV - margin)
            ciHi = r2(meanV + margin)
        } else {
            ciLo = r2(meanV); ciHi = r2(meanV)
        }

        val skew: Double? = if (n >= 3 && sdV > 1e-12) {
            val m3 = sv.sumOf { ((it - meanV) / sdV).pow(3) }
            r3((n.toDouble() / ((n - 1.0) * (n - 2.0))) * m3)
        } else null
        val kurt: Double? = if (n >= 4 && sdV > 1e-12) {
            val m4 = sv.sumOf { ((it - meanV) / sdV).pow(4) }
            val g2 = ((n * (n + 1.0)) / ((n - 1.0) * (n - 2.0) * (n - 3.0))) * m4 -
                (3.0 * (n - 1.0) * (n - 1.0)) / ((n - 2.0) * (n - 3.0))
            r3(g2)
        } else null

        val lowFence = q1 - 1.5 * iqr
        val highFence = q3 + 1.5 * iqr
        val inliers = sv.filter { it in lowFence..highFence }
        val outliers = sv.filter { it < lowFence || it > highFence }.map { r2(it) }
        val wLo = if (inliers.isNotEmpty()) inliers.first() else sv.first()
        val wHi = if (inliers.isNotEmpty()) inliers.last() else sv.last()

        return o.put("n", n)
            .put("mean", r2(meanV)).put("sd", r2(sdV)).put("se", r3(seV))
            .put("median", r2(medV)).put("min", r2(sv.first())).put("max", r2(sv.last()))
            .put("q1", r2(q1)).put("q3", r2(q3)).put("iqr", r2(iqr))
            .put("ci95_low", ciLo).put("ci95_high", ciHi)
            .put("skewness", skew ?: JSONObject.NULL).put("kurtosis", kurt ?: JSONObject.NULL)
            .put("whisker_low", r2(wLo)).put("whisker_high", r2(wHi))
            .put("outliers", JSONArray(outliers))
    }

    private fun alphaLabel(a: Double?): String = when {
        a == null -> "Yetersiz Veri"
        a >= 0.90 -> "Mükemmel"
        a >= 0.80 -> "İyi"
        a >= 0.70 -> "Kabul Edilebilir"
        a >= 0.60 -> "Sorgulanabilir"
        a >= 0.50 -> "Zayıf"
        else -> "Kabul Edilemez"
    }

    fun cronbachAlpha(matrix: List<DoubleArray>): Double? {
        if (matrix.size < 2) return null
        val k = matrix[0].size
        if (k < 2) return null
        var sumItemVars = 0.0
        for (j in 0 until k) {
            sumItemVars += sampleVariance(matrix.map { it[j] })
        }
        val totalVar = sampleVariance(matrix.map { it.sum() })
        if (totalVar <= 1e-12) return null
        val a = (k.toDouble() / (k - 1.0)) * (1.0 - sumItemVars / totalVar)
        return if (a.isFinite()) r3(a) else null
    }

    private fun pearsonR(xs: List<Double>, ys: List<Double>): Pair<Double?, Double?> {
        val n = xs.size
        if (n < 3 || ys.size != n) return null to null
        val mx = xs.average(); val my = ys.average()
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (i in 0 until n) {
            val dx = xs[i] - mx; val dy = ys[i] - my
            sxx += dx * dx; syy += dy * dy; sxy += dx * dy
        }
        if (sxx <= 1e-12 || syy <= 1e-12) return null to null
        val r = (sxy / sqrt(sxx * syy)).coerceIn(-1.0, 1.0)
        val p = if (abs(r) >= 0.999999) 0.0 else tTwoTailedP(r * sqrt((n - 2.0) / max(1e-12, 1.0 - r * r)), n - 2)
        return r3(r) to r4(p)
    }

    private fun averageRanks(vals: List<Double>): List<Double> {
        val n = vals.size
        val indexed = vals.mapIndexed { idx, v -> idx to v }.sortedBy { it.second }
        val ranks = DoubleArray(n)
        var i = 0
        while (i < n) {
            var j = i
            while (j + 1 < n && indexed[j + 1].second == indexed[i].second) j++
            val avgR = 0.5 * (i + j) + 1.0
            for (k in i..j) ranks[indexed[k].first] = avgR
            i = j + 1
        }
        return ranks.toList()
    }

    private fun spearmanRho(xs: List<Double>, ys: List<Double>): Pair<Double?, Double?> {
        if (xs.size < 3 || ys.size != xs.size) return null to null
        return pearsonR(averageRanks(xs), averageRanks(ys))
    }

    private fun itemTotalDiagnostics(matrix: List<DoubleArray>, itemIds: List<String>): Map<String, Pair<Double?, Double?>> {
        if (matrix.size < 3 || itemIds.isEmpty()) return emptyMap()
        val k = itemIds.size
        val out = HashMap<String, Pair<Double?, Double?>>()
        for ((j, qid) in itemIds.withIndex()) {
            val col = matrix.map { it[j] }
            val rest = matrix.map { it.sum() - it[j] }
            val (rIt, _) = pearsonR(col, rest)
            val subMat = matrix.map { row ->
                DoubleArray(k - 1).also { dst ->
                    var p = 0
                    for (c in 0 until k) if (c != j) dst[p++] = row[c]
                }
            }
            val aDel = if (k >= 3) cronbachAlpha(subMat) else null
            out[qid] = rIt to aDel
        }
        return out
    }

    private fun oneSampleTTest(vals: List<Double>, mu0: Double, label: String): JSONObject {
        val n = vals.size
        if (n < 2) {
            return JSONObject().put("label", label).put("benchmark", mu0).put("n", n)
                .put("mean", if (n == 1) r2(vals[0]) else JSONObject.NULL)
                .put("sd", JSONObject.NULL).put("t", JSONObject.NULL).put("df", 0)
                .put("p", JSONObject.NULL).put("cohens_d", JSONObject.NULL)
                .put("effect_label", "Yetersiz Veri").put("significant", false)
        }
        val m = vals.average()
        val sd = sqrt(sampleVariance(vals))
        val df = n - 1
        val tVal: Double; val pVal: Double; val dVal: Double
        if (sd <= 1e-12) {
            tVal = if (abs(m - mu0) <= 1e-12) 0.0 else if (m > mu0) 999.0 else -999.0
            pVal = if (abs(m - mu0) <= 1e-12) 1.0 else 0.0
            dVal = 0.0
        } else {
            tVal = (m - mu0) / (sd / sqrt(n.toDouble()))
            pVal = tTwoTailedP(tVal, df)
            dVal = (m - mu0) / sd
        }
        val ad = abs(dVal)
        val eff = when {
            ad >= 1.2 -> "Çok Büyük"
            ad >= 0.8 -> "Büyük"
            ad >= 0.5 -> "Orta"
            ad >= 0.2 -> "Küçük"
            else -> "İhmal Edilebilir"
        }
        return JSONObject()
            .put("label", label).put("benchmark", mu0).put("n", n)
            .put("mean", r2(m)).put("sd", r2(sd)).put("t", r3(tVal)).put("df", df)
            .put("p", r4(pVal)).put("cohens_d", r3(dVal)).put("effect_label", eff)
            .put("significant", pVal < 0.05)
    }

    private fun kruskalWallis(groups: Map<String, List<Double>>, label: String): JSONObject {
        val nonEmpty = groups.filterValues { it.isNotEmpty() }
        val k = nonEmpty.size
        val allVals = mutableListOf<Double>()
        val slices = mutableListOf<Pair<Int, Int>>()
        for ((_, gv) in nonEmpty) {
            val s = allVals.size
            allVals.addAll(gv)
            slices.add(s to allVals.size)
        }
        val n = allVals.size
        if (k < 2 || n < 4) {
            return JSONObject().put("label", label).put("k", k).put("n", n)
                .put("H", JSONObject.NULL).put("df", max(0, k - 1))
                .put("p", JSONObject.NULL).put("epsilon_sq", JSONObject.NULL).put("significant", false)
                .put("note", "Karşılaştırma için en az 2 grup ve 4 gözlem gereklidir.")
        }
        val ranks = averageRanks(allVals)
        var sumR2OverN = 0.0
        for ((s, e) in slices) {
            val ni = e - s
            var ri = 0.0
            for (i in s until e) ri += ranks[i]
            sumR2OverN += (ri * ri) / ni
        }
        val hRaw = (12.0 / (n * (n + 1.0))) * sumR2OverN - 3.0 * (n + 1.0)
        val freq = HashMap<Double, Int>()
        for (v in allVals) freq[v] = (freq[v] ?: 0) + 1
        val tieSum = freq.values.filter { it > 1 }.sumOf { t -> t.toDouble().pow(3) - t }
        val denomTie = 1.0 - tieSum / (n.toDouble().pow(3) - n)
        val hVal = if (denomTie > 1e-12) max(0.0, hRaw / denomTie) else 0.0
        val df = k - 1
        val pVal = chi2UpperP(hVal, df)
        val epsSq = if (n > k) max(0.0, (hVal - k + 1.0) / (n - k)) else 0.0
        return JSONObject().put("label", label).put("k", k).put("n", n)
            .put("H", r3(hVal)).put("df", df).put("p", r4(pVal)).put("epsilon_sq", r3(epsSq))
            .put("significant", pVal < 0.05)
            .put("note", if (pVal < 0.05) "Gruplar arasında istatistiksel olarak anlamlı fark var (p < 0.05)." else "Gruplar arasında anlamlı fark bulunmadı (p ≥ 0.05).")
    }

    private fun mannWhitneyU(a: List<Double>, b: List<Double>, labelA: String, labelB: String, title: String): JSONObject {
        val n1 = a.size; val n2 = b.size
        val medA = if (n1 > 0) r2(quantile(a.sorted(), 0.5)) else null
        val medB = if (n2 > 0) r2(quantile(b.sorted(), 0.5)) else null
        if (n1 < 2 || n2 < 2) {
            return JSONObject().put("label", title).put("group_a", labelA).put("group_b", labelB)
                .put("n_a", n1).put("n_b", n2)
                .put("median_a", medA ?: JSONObject.NULL).put("median_b", medB ?: JSONObject.NULL)
                .put("U", JSONObject.NULL).put("z", JSONObject.NULL).put("p", JSONObject.NULL)
                .put("r_effect", JSONObject.NULL).put("significant", false)
                .put("note", "Karşılaştırma için her iki kaynakta en az 2 kayıt gereklidir.")
        }
        val combined = a + b
        val ranks = averageRanks(combined)
        val r1 = (0 until n1).sumOf { ranks[it] }
        val u1 = r1 - n1 * (n1 + 1.0) / 2.0
        val u2 = n1.toDouble() * n2 - u1
        val uStat = min(u1, u2)
        val mu = n1 * n2 / 2.0
        val n = n1 + n2
        val freq = HashMap<Double, Int>()
        for (v in combined) freq[v] = (freq[v] ?: 0) + 1
        val tieCorr = freq.values.filter { it > 1 }.sumOf { t -> t.toDouble().pow(3) - t } / (n * (n - 1.0))
        val sigma = sqrt(max(1e-12, (n1 * n2 / 12.0) * ((n + 1.0) - tieCorr)))
        val z = max(0.0, (abs(uStat - mu) - 0.5) / sigma)
        val pVal = zTwoTailedP(z)
        val rEff = z / sqrt(n.toDouble())
        return JSONObject().put("label", title).put("group_a", labelA).put("group_b", labelB)
            .put("n_a", n1).put("n_b", n2).put("median_a", medA).put("median_b", medB)
            .put("U", r1(uStat)).put("z", r3(z)).put("p", r4(pVal)).put("r_effect", r3(rEff))
            .put("significant", pVal < 0.05)
            .put("note", if (pVal < 0.05) "Optik ve Google Forms puanları arasında anlamlı fark var (p < 0.05)." else "Optik ve Google Forms ölçümleri istatistiksel olarak tutarlı (p ≥ 0.05).")
    }

    private fun susSubscales(answers: JSONObject): Pair<Double?, Double?> {
        val usIds = listOf("s1", "s2", "s3", "s5", "s6", "s7", "s8", "s9")
        val lrIds = listOf("s4", "s10")
        var usSum = 0.0
        for (qid in usIds) {
            val v = SurveySchema.coerceLikert(answers.opt(qid)) ?: return null to null
            val pol = SurveySchema.QUESTION_MAP[qid]!!.polarity
            usSum += if (pol == "positive") (v - 1) else (5 - v)
        }
        var lrSum = 0.0
        for (qid in lrIds) {
            val v = SurveySchema.coerceLikert(answers.opt(qid)) ?: return null to null
            lrSum += 5 - v
        }
        return r2(usSum * 3.125) to r2(lrSum * 12.5)
    }

    private fun extractMatrices(responses: List<JSONObject>): Pair<List<DoubleArray>, List<DoubleArray>> {
        val pedMat = mutableListOf<DoubleArray>()
        val susMat = mutableListOf<DoubleArray>()
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: continue
            val pVals = SurveySchema.PEDAGOGIC_IDS.map { SurveySchema.coerceLikert(ans.opt(it)) }
            if (pVals.all { it != null }) pedMat.add(DoubleArray(12) { pVals[it]!!.toDouble() })
            val sVals = DoubleArray(10)
            var ok = true
            for ((idx, qid) in SurveySchema.SUS_IDS.withIndex()) {
                val v = SurveySchema.coerceLikert(ans.opt(qid))
                if (v == null) { ok = false; break }
                val pol = SurveySchema.QUESTION_MAP[qid]!!.polarity
                sVals[idx] = if (pol == "positive") v.toDouble() else (6 - v).toDouble()
            }
            if (ok) susMat.add(sVals)
        }
        return pedMat to susMat
    }

    private fun dimMeanForRow(ans: JSONObject, items: List<String>): Double? {
        val vs = items.mapNotNull { SurveySchema.coerceLikert(ans.opt(it))?.toDouble() }
        return if (vs.isEmpty()) null else vs.average()
    }

    private fun itemDistribution(responses: List<JSONObject>, qid: String): JSONObject {
        val q = SurveySchema.QUESTION_MAP[qid]!!
        val counts = IntArray(6)
        val vals = mutableListOf<Double>()
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: continue
            val v = SurveySchema.coerceLikert(ans.opt(qid))
            if (v != null) { counts[v]++; vals.add(v.toDouble()) }
        }
        val n = vals.size
        val countsObj = JSONObject()
        val pctsObj = JSONObject()
        for (k in 1..5) {
            countsObj.put(k.toString(), counts[k])
            pctsObj.put(k.toString(), if (n > 0) r1((counts[k].toDouble() / n) * 100.0) else 0.0)
        }
        val desc = fullDesc(vals)
        val agree = if (n > 0) r1(((counts[4] + counts[5]).toDouble() / n) * 100.0) else 0.0
        val disagree = if (n > 0) r1(((counts[1] + counts[2]).toDouble() / n) * 100.0) else 0.0
        val isRev = q.polarity == "negative"
        val revMean: Any = if (desc.isNull("mean")) JSONObject.NULL else if (isRev) r2(6.0 - desc.getDouble("mean")) else desc.getDouble("mean")
        return JSONObject()
            .put("id", qid).put("number", q.number).put("label", q.label).put("short_label", q.shortLabel)
            .put("dimension", q.dimension ?: JSONObject.NULL).put("polarity", q.polarity).put("is_reverse", isRev)
            .put("n", n).put("counts", countsObj).put("percentages", pctsObj)
            .put("mean", desc.get("mean")).put("reversed_mean", revMean)
            .put("sd", desc.get("sd")).put("median", desc.get("median"))
            .put("agree_pct", agree).put("disagree_pct", disagree)
    }

    private fun demographicDistribution(responses: List<JSONObject>, qid: String): JSONObject {
        val q = SurveySchema.QUESTION_MAP[qid]!!
        val opts = q.options.map { it.toString() }
        val counts = linkedMapOf<String, Int>().apply { opts.forEach { put(it, 0) } }
        var answered = 0; var totalSel = 0
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: continue
            val v = ans.opt(qid)
            if (q.type == "multi") {
                if (v is JSONArray && v.length() > 0) {
                    answered++
                    for (i in 0 until v.length()) {
                        val s = v.optString(i, "")
                        if (counts.containsKey(s)) { counts[s] = counts[s]!! + 1; totalSel++ }
                    }
                }
            } else {
                val s = if (v == null || v === JSONObject.NULL) "" else v.toString()
                if (counts.containsKey(s)) { counts[s] = counts[s]!! + 1; answered++; totalSel++ }
            }
        }
        val totalN = responses.size
        val denom = if (q.type != "multi") answered else max(1, answered)
        val itemsArr = JSONArray()
        for (opt in opts) {
            val c = counts[opt] ?: 0
            itemsArr.put(
                JSONObject().put("option", opt).put("count", c)
                    .put("pct", if (answered > 0) r1((c.toDouble() / denom) * 100.0) else 0.0)
                    .put("pct_of_all", if (totalN > 0) r1((c.toDouble() / totalN) * 100.0) else 0.0)
            )
        }
        return JSONObject().put("id", qid).put("number", q.number).put("label", q.label).put("short_label", q.shortLabel)
            .put("type", q.type).put("answered", answered).put("missing", totalN - answered)
            .put("avg_selections", if (q.type == "multi" && answered > 0) r2(totalSel.toDouble() / answered) else JSONObject.NULL)
            .put("items", itemsArr)
    }

    private fun crosstabBy(responses: List<JSONObject>, optionsOrder: List<String>?, groupFn: (JSONObject) -> String?): JSONArray {
        val groups = linkedMapOf<String, MutableList<JSONObject>>()
        for (r in responses) {
            val g = groupFn(r)?.takeIf { it.isNotBlank() } ?: "Belirtilmedi"
            groups.getOrPut(g) { mutableListOf() }.add(r)
        }
        val keys = if (optionsOrder != null) {
            optionsOrder.filter { groups.containsKey(it) } + groups.keys.filter { it !in optionsOrder }
        } else groups.keys.toList()
        val arr = JSONArray()
        for (k in keys) {
            val grp = groups[k]!!
            val pedVals = grp.mapNotNull { SurveySchema.computePedagogicMean(it.optJSONObject("answers") ?: JSONObject()) }
            val susVals = grp.mapNotNull { SurveySchema.computeSusScore(it.optJSONObject("answers") ?: JSONObject()) }
            val pD = fullDesc(pedVals); val sD = fullDesc(susVals)
            val sMean = if (sD.isNull("mean")) null else sD.getDouble("mean")
            arr.put(
                JSONObject().put("group", k).put("n", grp.size)
                    .put("pedagogic_n", pedVals.size).put("pedagogic_mean", pD.get("mean")).put("pedagogic_sd", pD.get("sd"))
                    .put("sus_n", susVals.size).put("sus_mean", sD.get("mean")).put("sus_sd", sD.get("sd"))
                    .put("sus_grade", if (sMean != null) SurveySchema.susGradeAndLabel(sMean).grade else "-")
            )
        }
        return arr
    }

    fun computeStats(allResponses: List<JSONObject>, qualityModeIn: String = "exclude_random"): JSONObject {
        val pool = allResponses.map { r ->
            val qObj = r.optJSONObject("quality") ?: QualityAnalyzer.analyze(r.optJSONObject("answers") ?: JSONObject())
            r to qObj
        }
        var cClean = 0; var cSusp = 0; var cRand = 0
        for ((_, q) in pool) {
            when (q.optString("flag", "clean")) {
                "random" -> cRand++
                "suspicious" -> cSusp++
                else -> cClean++
            }
        }
        val qualityMode = when (qualityModeIn) {
            "clean_only", "exclude_random", "all" -> qualityModeIn
            else -> "all"
        }
        val responses = when (qualityMode) {
            "clean_only" -> pool.filter { it.second.optString("flag") == "clean" }.map { it.first }
            "exclude_random" -> pool.filter { it.second.optString("flag") != "random" }.map { it.first }
            else -> pool.map { it.first }
        }

        val (pedMatRaw, susMatRaw) = extractMatrices(pool.map { it.first })
        val (pedMat, susMat) = extractMatrices(responses)
        val pedAlphaRaw = cronbachAlpha(pedMatRaw)
        val susAlphaRaw = cronbachAlpha(susMatRaw)
        val pedAlpha = cronbachAlpha(pedMat)
        val susAlpha = cronbachAlpha(susMat)

        val totalN = responses.size
        var cTarama = 0; var cFoto = 0; var cGforms = 0; var cManuel = 0
        var consentYes = 0; var consentNo = 0
        for (r in responses) {
            when (r.optString("source")) {
                "optik_tarama" -> cTarama++
                "optik_fotograf" -> cFoto++
                "google_forms" -> cGforms++
                "manuel" -> cManuel++
            }
            when ((r.optJSONObject("answers") ?: JSONObject()).optString("q1", "")) {
                QualityAnalyzer.APPROVED_CONSENT -> consentYes++
                QualityAnalyzer.DECLINED_CONSENT -> consentNo++
            }
        }
        val optikTotal = cTarama + cFoto
        val consentPct = if (totalN > 0) r1((consentYes.toDouble() / totalN) * 100.0) else 0.0

        val pedRowMeans = responses.mapNotNull { SurveySchema.computePedagogicMean(it.optJSONObject("answers") ?: JSONObject()) }
        val pedDesc = fullDesc(pedRowMeans)
            .put("valid_n", pedRowMeans.size).put("complete_n", pedMat.size)
            .put("cronbach_alpha", pedAlpha ?: JSONObject.NULL).put("alpha_label", alphaLabel(pedAlpha))

        val susScores = responses.mapNotNull { SurveySchema.computeSusScore(it.optJSONObject("answers") ?: JSONObject()) }
        val susDesc = fullDesc(susScores)
        val susMean = if (susDesc.isNull("mean")) null else susDesc.getDouble("mean")
        val susMeta = SurveySchema.susGradeAndLabel(susMean)

        val usScores = mutableListOf<Double>()
        val lrScores = mutableListOf<Double>()
        for (r in responses) {
            val (us, lr) = susSubscales(r.optJSONObject("answers") ?: JSONObject())
            if (us != null && lr != null) { usScores.add(us); lrScores.add(lr) }
        }
        val usDesc = fullDesc(usScores)
        val lrDesc = fullDesc(lrScores)

        susDesc.put("valid_n", susScores.size)
            .put("grade", susMeta.grade).put("adjective", susMeta.adjective).put("acceptability", susMeta.acceptability)
            .put("cronbach_alpha", susAlpha ?: JSONObject.NULL).put("alpha_label", alphaLabel(susAlpha))
            .put("usability_mean", usDesc.get("mean")).put("usability_sd", usDesc.get("sd"))
            .put("learnability_mean", lrDesc.get("mean")).put("learnability_sd", lrDesc.get("sd"))

        val demoArr = JSONArray()
        for (qid in SurveySchema.DEMOGRAPHIC_IDS) demoArr.put(demographicDistribution(responses, qid))

        val pedDiag = itemTotalDiagnostics(pedMat, SurveySchema.PEDAGOGIC_IDS)
        val pedItemsArr = JSONArray()
        for (qid in SurveySchema.PEDAGOGIC_IDS) {
            val it = itemDistribution(responses, qid)
            val d = pedDiag[qid]
            it.put("corrected_r", d?.first ?: JSONObject.NULL)
            it.put("alpha_if_deleted", d?.second ?: JSONObject.NULL)
            pedItemsArr.put(it)
        }

        val dimsArr = JSONArray()
        for (dim in SurveySchema.DIMENSIONS) {
            val dVals = responses.mapNotNull { dimMeanForRow(it.optJSONObject("answers") ?: JSONObject(), dim.items) }
            val dObj = fullDesc(dVals)
            dObj.put("code", dim.code).put("title", dim.title).put("short_title", dim.shortTitle).put("items", JSONArray(dim.items))
            dimsArr.put(dObj)
        }

        val susBins = JSONArray()
        for (bStart in 0 until 100 step 10) {
            val bEnd = bStart + 10
            val cnt = susScores.count { if (bEnd == 100) it >= bStart && it <= 100.0 else it >= bStart && it < bEnd }
            susBins.put(JSONObject().put("range", "$bStart–$bEnd").put("start", bStart).put("end", bEnd).put("count", cnt))
        }

        val susDiag = itemTotalDiagnostics(susMat, SurveySchema.SUS_IDS)
        val susItemsArr = JSONArray()
        val susItemMap = HashMap<String, JSONObject>()
        for (qid in SurveySchema.SUS_IDS) {
            val it = itemDistribution(responses, qid)
            val d = susDiag[qid]
            it.put("corrected_r", d?.first ?: JSONObject.NULL)
            it.put("alpha_if_deleted", d?.second ?: JSONObject.NULL)
            susItemsArr.put(it)
            susItemMap[qid] = it
        }

        // Inferential tests
        val tTests = JSONObject()
            .put("sus_vs_68", oneSampleTTest(susScores, 68.0, "SUS Skoru vs. Endüstri Referansı (68.0)"))
            .put("ped_vs_3", oneSampleTTest(pedRowMeans, 3.0, "Pedagojik Ölçek vs. Nötr Orta Nokta (3.0)"))

        val corrDefs = listOf<Triple<String, String, (JSONObject) -> Double?>>(
            Triple("A", "Boyut A") { r -> dimMeanForRow(r.optJSONObject("answers") ?: JSONObject(), SurveySchema.DIMENSIONS[0].items) },
            Triple("B", "Boyut B") { r -> dimMeanForRow(r.optJSONObject("answers") ?: JSONObject(), SurveySchema.DIMENSIONS[1].items) },
            Triple("C", "Boyut C") { r -> dimMeanForRow(r.optJSONObject("answers") ?: JSONObject(), SurveySchema.DIMENSIONS[2].items) },
            Triple("D", "Boyut D") { r -> dimMeanForRow(r.optJSONObject("answers") ?: JSONObject(), SurveySchema.DIMENSIONS[3].items) },
            Triple("PED", "Kısım 2 Ort.") { r -> SurveySchema.computePedagogicMean(r.optJSONObject("answers") ?: JSONObject()) },
            Triple("SUS", "SUS Skoru") { r -> SurveySchema.computeSusScore(r.optJSONObject("answers") ?: JSONObject()) }
        )
        val series = corrDefs.map { (_, _, fn) -> responses.map { fn(it) } }
        val corrVarsArr = JSONArray()
        corrDefs.forEach { (c, l, _) -> corrVarsArr.put(JSONObject().put("code", c).put("label", l)) }
        val corrMatArr = JSONArray()
        for (i in corrDefs.indices) {
            val rowArr = JSONArray()
            for (j in corrDefs.indices) {
                if (i == j) {
                    rowArr.put(JSONObject().put("rho", 1.0).put("r", 1.0).put("p", 0.0).put("n", series[i].count { it != null }))
                } else {
                    val xs = mutableListOf<Double>(); val ys = mutableListOf<Double>()
                    for (k in responses.indices) {
                        val a = series[i][k]; val b = series[j][k]
                        if (a != null && b != null) { xs.add(a); ys.add(b) }
                    }
                    val (rho, pRho) = spearmanRho(xs, ys)
                    val (pr, pR) = pearsonR(xs, ys)
                    rowArr.put(
                        JSONObject().put("rho", rho ?: JSONObject.NULL).put("r", pr ?: JSONObject.NULL)
                            .put("p", pRho ?: JSONObject.NULL).put("p_pearson", pR ?: JSONObject.NULL).put("n", xs.size)
                    )
                }
            }
            corrMatArr.put(rowArr)
        }

        fun groupVals(qid: String, metricFn: (JSONObject) -> Double?): Map<String, List<Double>> {
            val map = linkedMapOf<String, MutableList<Double>>()
            for (r in responses) {
                val ans = r.optJSONObject("answers") ?: continue
                val g = ans.optString(qid, "").takeIf { it.isNotBlank() && !ans.isNull(qid) } ?: continue
                val v = metricFn(ans) ?: continue
                map.getOrPut(g) { mutableListOf() }.add(v)
            }
            return map
        }

        val kruskalObj = JSONObject()
            .put("sus_by_institution", kruskalWallis(groupVals("q2", SurveySchema::computeSusScore), "Kurum Türüne Göre SUS"))
            .put("sus_by_grade", kruskalWallis(groupVals("q3", SurveySchema::computeSusScore), "Sınıf Düzeyine Göre SUS"))
            .put("sus_by_module", kruskalWallis(groupVals("q4", SurveySchema::computeSusScore), "Ders Modülüne Göre SUS"))
            .put("ped_by_module", kruskalWallis(groupVals("q4", SurveySchema::computePedagogicMean), "Ders Modülüne Göre Pedagojik Ort."))

        val optikSus = responses.filter { it.optString("source") in setOf("optik_tarama", "optik_fotograf") }
            .mapNotNull { SurveySchema.computeSusScore(it.optJSONObject("answers") ?: JSONObject()) }
        val gformsSus = responses.filter { it.optString("source") == "google_forms" }
            .mapNotNull { SurveySchema.computeSusScore(it.optJSONObject("answers") ?: JSONObject()) }
        val optikPed = responses.filter { it.optString("source") in setOf("optik_tarama", "optik_fotograf") }
            .mapNotNull { SurveySchema.computePedagogicMean(it.optJSONObject("answers") ?: JSONObject()) }
        val gformsPed = responses.filter { it.optString("source") == "google_forms" }
            .mapNotNull { SurveySchema.computePedagogicMean(it.optJSONObject("answers") ?: JSONObject()) }
        val mwObj = JSONObject()
            .put("sus_optik_vs_gforms", mannWhitneyU(optikSus, gformsSus, "Optik Okuyucu", "Google Forms", "SUS: Optik vs. Google Forms"))
            .put("ped_optik_vs_gforms", mannWhitneyU(optikPed, gformsPed, "Optik Okuyucu", "Google Forms", "Pedagojik Ort.: Optik vs. Google Forms"))

        val scatterPts = JSONArray()
        val regXs = mutableListOf<Double>(); val regYs = mutableListOf<Double>()
        for ((r, qObj) in pool) {
            val ans = r.optJSONObject("answers") ?: continue
            val pm = SurveySchema.computePedagogicMean(ans)
            val sc = SurveySchema.computeSusScore(ans)
            if (pm != null && sc != null) {
                val flg = qObj.optString("flag", "clean")
                scatterPts.put(
                    JSONObject().put("id", r.optString("id"))
                        .put("label", r.optString("source_file").ifBlank { r.optString("id").take(6) })
                        .put("ped_mean", r2(pm)).put("sus_score", r1(sc))
                        .put("quality_flag", flg).put("risk_score", qObj.optInt("risk_score", 0))
                        .put("source", r.optString("source"))
                )
                val keep = qualityMode == "all" || (qualityMode == "exclude_random" && flg != "random") || (qualityMode == "clean_only" && flg == "clean")
                if (keep) { regXs.add(r2(pm)); regYs.add(r1(sc)) }
            }
        }
        val regObj = JSONObject().put("slope", JSONObject.NULL).put("intercept", JSONObject.NULL)
            .put("r", JSONObject.NULL).put("r2", JSONObject.NULL).put("p", JSONObject.NULL).put("n", regXs.size)
        if (regXs.size >= 3) {
            val mx = regXs.average(); val my = regYs.average()
            val sxx = regXs.sumOf { (it - mx) * (it - mx) }
            if (sxx > 1e-12) {
                val sxy = regXs.indices.sumOf { (regXs[it] - mx) * (regYs[it] - my) }
                val slope = sxy / sxx
                val intercept = my - slope * mx
                val (pr, pp) = pearsonR(regXs, regYs)
                regObj.put("slope", r3(slope)).put("intercept", r2(intercept))
                    .put("r", pr ?: JSONObject.NULL)
                    .put("r2", if (pr != null) r3(pr * pr) else JSONObject.NULL)
                    .put("p", pp ?: JSONObject.NULL)
            }
        }

        // Reverse items & flagged summary
        val revArr = JSONArray()
        for (rm in QualityAnalyzer.getReverseItemsMeta()) {
            val it = susItemMap[rm.getString("id")]
            rm.put("raw_mean", it?.opt("mean") ?: JSONObject.NULL)
            rm.put("reversed_mean", it?.opt("reversed_mean") ?: JSONObject.NULL)
            rm.put("n", it?.optInt("n", 0) ?: 0)
            revArr.put(rm)
        }
        val flaggedList = pool.filter { it.second.optString("flag") in setOf("random", "suspicious") }
            .sortedByDescending { it.second.optInt("risk_score", 0) }
        val flaggedArr = JSONArray()
        for ((r, qObj) in flaggedList) {
            flaggedArr.put(
                JSONObject().put("id", r.optString("id")).put("source", r.optString("source"))
                    .put("source_file", r.optString("source_file").ifBlank { "—" })
                    .put("batch_name", r.optString("batch_name", ""))
                    .put("flag", qObj.optString("flag")).put("label", qObj.optString("label"))
                    .put("risk_score", qObj.optInt("risk_score", 0))
                    .put("pn_discrepancy", qObj.opt("pn_discrepancy"))
                    .put("sus_pos_mean", qObj.opt("sus_pos_mean"))
                    .put("sus_neg_raw_mean", qObj.opt("sus_neg_raw_mean"))
                    .put("antonym_contradictions", qObj.optInt("antonym_contradictions", 0))
                    .put("sus_score", r.opt("sus_score"))
                    .put("pedagogic_mean", r.opt("pedagogic_mean"))
                    .put("reasons", qObj.optJSONArray("reasons") ?: JSONArray())
            )
        }

        val srcLabels = mapOf("optik_tarama" to "Optik (Taranmış)", "optik_fotograf" to "Optik (Fotoğraf)", "google_forms" to "Google Forms", "manuel" to "Manuel")
        val crosstabs = JSONObject()
            .put("institution", crosstabBy(responses, SurveySchema.QUESTION_MAP["q2"]!!.options.map { it.toString() }) { r ->
                val a = r.optJSONObject("answers") ?: JSONObject(); if (a.isNull("q2")) null else a.optString("q2")
            })
            .put("grade", crosstabBy(responses, SurveySchema.QUESTION_MAP["q3"]!!.options.map { it.toString() }) { r ->
                val a = r.optJSONObject("answers") ?: JSONObject(); if (a.isNull("q3")) null else a.optString("q3")
            })
            .put("module", crosstabBy(responses, SurveySchema.QUESTION_MAP["q4"]!!.options.map { it.toString() }) { r ->
                val a = r.optJSONObject("answers") ?: JSONObject(); if (a.isNull("q4")) null else a.optString("q4")
            })
            .put("source", crosstabBy(responses, listOf("Optik Okuyucu", "Google Forms", "Manuel")) { r ->
                val s = r.optString("source")
                if (s == "optik_tarama" || s == "optik_fotograf") "Optik Okuyucu" else (srcLabels[s] ?: s)
            })

        val labelsObj = JSONObject()
        SurveySchema.LIKERT_LABELS.forEach { (k, v) -> labelsObj.put(k.toString(), v) }

        return JSONObject()
            .put("likert_labels", labelsObj)
            .put(
                "overview",
                JSONObject()
                    .put("total_responses", totalN)
                    .put("pool_total", pool.size)
                    .put("excluded_by_quality", pool.size - totalN)
                    .put("optik_total", optikTotal)
                    .put("source_counts", JSONObject().put("optik_tarama", cTarama).put("optik_fotograf", cFoto).put("google_forms", cGforms).put("manuel", cManuel))
                    .put("consent_yes", consentYes).put("consent_no", consentNo).put("consent_pct", consentPct)
                    .put("pedagogic", pedDesc)
                    .put("sus", susDesc)
            )
            .put(
                "data_quality",
                JSONObject()
                    .put("quality_mode", qualityMode)
                    .put("total_pool", pool.size)
                    .put("active_n", totalN)
                    .put("excluded_n", pool.size - totalN)
                    .put("counts", JSONObject().put("clean", cClean).put("suspicious", cSusp).put("random", cRand))
                    .put("reverse_item_ids", JSONArray(QualityAnalyzer.REVERSE_ITEM_IDS))
                    .put("positive_sus_ids", JSONArray(QualityAnalyzer.POSITIVE_SUS_IDS))
                    .put("reverse_items", revArr)
                    .put(
                        "alpha_comparison",
                        JSONObject()
                            .put("ped_raw", pedAlphaRaw ?: JSONObject.NULL)
                            .put("ped_active", pedAlpha ?: JSONObject.NULL)
                            .put("sus_raw", susAlphaRaw ?: JSONObject.NULL)
                            .put("sus_active", susAlpha ?: JSONObject.NULL)
                    )
                    .put("flagged_responses", flaggedArr)
            )
            .put("demographics", demoArr)
            .put("pedagogic", JSONObject().put("dimensions", dimsArr).put("items", pedItemsArr))
            .put("sus", JSONObject().put("histogram", susBins).put("items", susItemsArr).put("scores", JSONArray(susScores)).put("usability", usDesc).put("learnability", lrDesc))
            .put(
                "inferential",
                JSONObject()
                    .put("t_tests", tTests)
                    .put("correlation", JSONObject().put("variables", corrVarsArr).put("matrix", corrMatArr))
                    .put("kruskal_wallis", kruskalObj)
                    .put("mann_whitney", mwObj)
                    .put("scatter", JSONObject().put("points", scatterPts).put("regression", regObj))
            )
            .put("crosstabs", crosstabs)
    }
}
