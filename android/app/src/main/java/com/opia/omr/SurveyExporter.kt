package com.opia.omr

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object SurveyExporter {

    private fun csvEsc(v: Any?): String {
        val s = when (v) {
            null, JSONObject.NULL -> ""
            is JSONArray -> (0 until v.length()).joinToString(", ") { v.optString(it) }
            else -> v.toString()
        }
        return if (s.contains(',') || s.contains('"') || s.contains('\n') || s.contains('\r')) {
            "\"" + s.replace("\"", "\"\"") + "\""
        } else s
    }

    fun exportCsvBytes(responses: List<JSONObject>): ByteArray {
        val sb = StringBuilder()
        sb.append('\uFEFF')
        val headers = mutableListOf(
            "id", "source", "source_file", "batch_name", "created_at",
            "quality_flag", "risk_score", "pedagogic_mean", "sus_score"
        )
        headers.addAll(SurveySchema.ALL_QUESTION_IDS)
        sb.append(headers.joinToString(",") { csvEsc(it) }).append("\r\n")
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: JSONObject()
            val qi = r.optJSONObject("quality") ?: JSONObject()
            val row = mutableListOf<Any?>(
                r.optString("id"),
                r.optString("source"),
                r.optString("source_file"),
                r.optString("batch_name"),
                r.optString("created_at"),
                qi.optString("flag", "clean"),
                qi.optInt("risk_score", 0),
                if (r.isNull("pedagogic_mean")) "" else r.opt("pedagogic_mean"),
                if (r.isNull("sus_score")) "" else r.opt("sus_score")
            )
            for (qid in SurveySchema.ALL_QUESTION_IDS) row.add(ans.opt(qid))
            sb.append(row.joinToString(",") { csvEsc(it) }).append("\r\n")
        }
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun exportJsonBytes(responses: List<JSONObject>, qualityMode: String = "exclude_random"): ByteArray {
        val stats = StatsEngine.computeStats(responses, qualityMode)
        val arr = JSONArray()
        responses.forEach { arr.put(it) }
        val payload = JSONObject().put("stats", stats).put("responses", arr)
        return payload.toString(2).toByteArray(Charsets.UTF_8)
    }

    private fun xmlEsc(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun colName(idx0: Int): String {
        var n = idx0 + 1
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.insert(0, ('A' + rem))
            n = (n - 1) / 26
        }
        return sb.toString()
    }

    private fun buildSheetXml(rows: List<List<Any?>>, headerRowIndices: Set<Int> = setOf(0)): ByteArray {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
        for ((rIdx, row) in rows.withIndex()) {
            val rNum = rIdx + 1
            val isHdr = rIdx in headerRowIndices
            sb.append("""<row r="$rNum">""")
            for ((cIdx, value) in row.withIndex()) {
                if (value == null || value === JSONObject.NULL) continue
                val ref = "${colName(cIdx)}$rNum"
                val styleAttr = if (isHdr) """ s="1"""" else ""
                when (value) {
                    is Number -> {
                        val d = value.toDouble()
                        if (d.isFinite()) sb.append("""<c r="$ref"$styleAttr><v>$value</v></c>""")
                    }
                    else -> {
                        val txt = xmlEsc(value.toString())
                        sb.append("""<c r="$ref" t="inlineStr"$styleAttr><is><t xml:space="preserve">$txt</t></is></c>""")
                    }
                }
            }
            sb.append("</row>")
        }
        sb.append("</sheetData></worksheet>")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    /** Pure-Kotlin 7-sheet OOXML .xlsx generator (zero Apache POI dependency). */
    fun exportXlsxBytes(responses: List<JSONObject>, qualityMode: String = "exclude_random"): ByteArray {
        val stats = StatsEngine.computeStats(responses, qualityMode)
        val ov = stats.getJSONObject("overview")
        val dq = stats.getJSONObject("data_quality")
        val pedOv = ov.getJSONObject("pedagogic")
        val susOv = ov.getJSONObject("sus")
        val src = ov.getJSONObject("source_counts")
        val inf = stats.getJSONObject("inferential")

        // Sheet 1: Ham Yanıtlar
        val rawRows = mutableListOf<List<Any?>>()
        val rawHdr = mutableListOf<Any?>(
            "Kayıt ID", "Kaynak", "Kaynak Dosya", "Grup / Parti", "Tarih",
            "Kalite Durumu", "Risk", "D_PN", "Kısım 2 Ort.", "SUS (0-100)"
        )
        SurveySchema.QUESTIONS.forEach { rawHdr.add("${it.id.uppercase()} - ${it.shortLabel}") }
        rawRows.add(rawHdr)
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: JSONObject()
            val qi = r.optJSONObject("quality") ?: JSONObject()
            val row = mutableListOf<Any?>(
                r.optString("id").take(8),
                r.optString("source"),
                r.optString("source_file"),
                r.optString("batch_name"),
                r.optString("created_at").take(19).replace('T', ' '),
                qi.optString("label", "Tutarlı"),
                qi.optInt("risk_score", 0),
                if (qi.isNull("pn_discrepancy")) null else qi.optDouble("pn_discrepancy"),
                if (r.isNull("pedagogic_mean")) null else r.optDouble("pedagogic_mean"),
                if (r.isNull("sus_score")) null else r.optDouble("sus_score")
            )
            for (qid in SurveySchema.ALL_QUESTION_IDS) {
                val v = ans.opt(qid)
                row.add(
                    when (v) {
                        null, JSONObject.NULL -> ""
                        is JSONArray -> (0 until v.length()).joinToString(", ") { v.optString(it) }
                        else -> v
                    }
                )
            }
            rawRows.add(row)
        }

        // Sheet 2: Özet & Güvenilirlik
        val sumRows = mutableListOf<List<Any?>>(
            listOf("Gösterge", "Değer"),
            listOf("Aktif Analiz Yanıt Sayısı (N)", ov.getInt("total_responses")),
            listOf("Toplam Kayıt Havuzu", dq.getInt("total_pool")),
            listOf("Kalite Filtresi Modu", dq.getString("quality_mode")),
            listOf("Kalite Filtresiyle Hariç Tutulan", dq.getInt("excluded_n")),
            listOf("Optik Okuyucu (Toplam)", ov.getInt("optik_total")),
            listOf("  - Taranmış Kâğıt", src.getInt("optik_tarama")),
            listOf("  - Kamera Fotoğrafı", src.getInt("optik_fotograf")),
            listOf("Google Forms İçe Aktarma", src.getInt("google_forms")),
            listOf("Kısım 2 Pedagojik Ortalama (1–5)", if (pedOv.isNull("mean")) "—" else pedOv.get("mean")),
            listOf("Kısım 2 %95 GA", if (pedOv.isNull("ci95_low")) "—" else "[${pedOv.get("ci95_low")}, ${pedOv.get("ci95_high")}]"),
            listOf("Kısım 2 SS / Medyan / IQR", "${pedOv.opt("sd")} / ${pedOv.opt("median")} / ${pedOv.opt("iqr")}"),
            listOf("Kısım 2 Cronbach Alfa (α)", "${pedOv.opt("cronbach_alpha")} (${pedOv.optString("alpha_label")})"),
            listOf("SUS Ortalama Skor (0–100)", if (susOv.isNull("mean")) "—" else susOv.get("mean")),
            listOf("SUS %95 GA", if (susOv.isNull("ci95_low")) "—" else "[${susOv.get("ci95_low")}, ${susOv.get("ci95_high")}]"),
            listOf("SUS Kullanılabilirlik / Öğrenilebilirlik", "${susOv.opt("usability_mean")} / ${susOv.opt("learnability_mean")}"),
            listOf("SUS Not / Derece (Bangor)", "${susOv.optString("grade")} — ${susOv.optString("adjective")}"),
            listOf("SUS Cronbach Alfa (α, ters kodlu)", "${susOv.opt("cronbach_alpha")} (${susOv.optString("alpha_label")})"),
            listOf(),
            listOf("Alt Boyut (Kısım 2)", "N", "Ortalama", "SS", "Medyan", "Q1", "Q3")
        )
        val dimsArr = stats.getJSONObject("pedagogic").getJSONArray("dimensions")
        for (i in 0 until dimsArr.length()) {
            val d = dimsArr.getJSONObject(i)
            sumRows.add(listOf("${d.getString("code")}. ${d.getString("title")}", d.getInt("n"), d.opt("mean"), d.opt("sd"), d.opt("median"), d.opt("q1"), d.opt("q3")))
        }

        // Sheet 3: Ters Madde & Kalite
        val qRows = mutableListOf<List<Any?>>(
            listOf("Ters Kodlu Madde", "Bölüm", "İfade", "Ham Ort.", "Ters Ort.", "Kural")
        )
        val revArr = dq.getJSONArray("reverse_items")
        for (i in 0 until revArr.length()) {
            val rm = revArr.getJSONObject(i)
            qRows.add(listOf(rm.optString("short_label"), rm.optString("section"), rm.optString("label"), rm.opt("raw_mean"), rm.opt("reversed_mean"), rm.optString("scoring_rule")))
        }
        qRows.add(listOf())
        val flaggedHdrRow = qRows.size
        qRows.add(listOf("Şüpheli / Rastgele Form", "Durum", "Risk", "D_PN", "Kısım 2", "SUS", "Gerekçeler"))
        val flArr = dq.getJSONArray("flagged_responses")
        for (i in 0 until flArr.length()) {
            val fr = flArr.getJSONObject(i)
            val rs = fr.optJSONArray("reasons") ?: JSONArray()
            val rTxt = (0 until rs.length()).joinToString(" | ") { rs.optString(it) }
            qRows.add(listOf(fr.optString("source_file"), fr.optString("label"), fr.optInt("risk_score"), fr.opt("pn_discrepancy"), fr.opt("pedagogic_mean"), fr.opt("sus_score"), rTxt))
        }

        // Sheet 4: İstatistiksel Testler
        val tRows = mutableListOf<List<Any?>>(listOf("Test", "İstatistik", "df", "p değeri", "Etki Büyüklüğü", "Sonuç"))
        val tObj = inf.getJSONObject("t_tests")
        tObj.keys().forEach { k ->
            val t = tObj.getJSONObject(k)
            tRows.add(listOf(
                t.optString("label"), if (t.isNull("t")) "—" else "t = ${t.opt("t")}", t.optInt("df"),
                t.opt("p"), if (t.isNull("cohens_d")) "—" else "d = ${t.opt("cohens_d")} (${t.optString("effect_label")})",
                if (t.optBoolean("significant")) "Anlamlı (p < 0.05)" else "Anlamlı değil"
            ))
        }
        val kwObj = inf.getJSONObject("kruskal_wallis")
        kwObj.keys().forEach { k ->
            val kw = kwObj.getJSONObject(k)
            tRows.add(listOf(
                kw.optString("label"), if (kw.isNull("H")) "—" else "H = ${kw.opt("H")}", kw.optInt("df"),
                kw.opt("p"), if (kw.isNull("epsilon_sq")) "—" else "ε² = ${kw.opt("epsilon_sq")}", kw.optString("note")
            ))
        }
        val mwObj = inf.getJSONObject("mann_whitney")
        mwObj.keys().forEach { k ->
            val mw = mwObj.getJSONObject(k)
            tRows.add(listOf(
                mw.optString("label"), if (mw.isNull("U")) "—" else "U = ${mw.opt("U")} (z=${mw.opt("z")})", "—",
                mw.opt("p"), if (mw.isNull("r_effect")) "—" else "r = ${mw.opt("r_effect")}", mw.optString("note")
            ))
        }
        tRows.add(listOf())
        val corrHdrRow = tRows.size
        val corrObj = inf.getJSONObject("correlation")
        val cVars = corrObj.getJSONArray("variables")
        val cMat = corrObj.getJSONArray("matrix")
        val cHdr = mutableListOf<Any?>("Spearman ρ Matrisi")
        for (i in 0 until cVars.length()) cHdr.add(cVars.getJSONObject(i).optString("label"))
        tRows.add(cHdr)
        for (i in 0 until cVars.length()) {
            val row = mutableListOf<Any?>(cVars.getJSONObject(i).optString("label"))
            val rArr = cMat.getJSONArray(i)
            for (j in 0 until rArr.length()) row.add(rArr.getJSONObject(j).opt("rho"))
            tRows.add(row)
        }

        // Sheet 5: Demografik Dağılım
        val demRows = mutableListOf<List<Any?>>(listOf("Soru", "Seçenek", "Frekans (n)", "Yüzde (%)"))
        val demoArr = stats.getJSONArray("demographics")
        for (i in 0 until demoArr.length()) {
            val blk = demoArr.getJSONObject(i)
            demRows.add(listOf("Soru ${blk.getString("number")}: ${blk.getString("label")}", "", "", ""))
            val items = blk.getJSONArray("items")
            for (j in 0 until items.length()) {
                val it = items.getJSONObject(j)
                demRows.add(listOf(blk.getString("short_label"), it.getString("option"), it.getInt("count"), "${it.getDouble("pct")}%"))
            }
        }

        // Sheet 6: Kısım 2 Pedagojik
        val pedRows = mutableListOf<List<Any?>>(
            listOf("Madde", "Alt Boyut", "İfade", "N", "1", "2", "3", "4", "5", "Ort.", "SS", "Medyan", "r", "Katılım (4+5) %")
        )
        val pedItems = stats.getJSONObject("pedagogic").getJSONArray("items")
        for (i in 0 until pedItems.length()) {
            val it = pedItems.getJSONObject(i)
            val c = it.getJSONObject("counts")
            pedRows.add(
                listOf(
                    it.getString("id").uppercase(), it.optString("dimension"), it.getString("label"), it.getInt("n"),
                    c.getInt("1"), c.getInt("2"), c.getInt("3"), c.getInt("4"), c.getInt("5"),
                    it.opt("mean"), it.opt("sd"), it.opt("median"), it.opt("corrected_r"), "${it.getDouble("agree_pct")}%"
                )
            )
        }

        // Sheet 7: Kısım 3 SUS
        val susRows = mutableListOf<List<Any?>>(
            listOf("Madde", "Yön", "İfade", "N", "1", "2", "3", "4", "5", "Ham Ort.", "Ters Ort.", "SS", "r")
        )
        val susItems = stats.getJSONObject("sus").getJSONArray("items")
        for (i in 0 until susItems.length()) {
            val it = susItems.getJSONObject(i)
            val c = it.getJSONObject("counts")
            susRows.add(
                listOf(
                    it.getString("id").uppercase(),
                    if (it.getString("polarity") == "positive") "Olumlu (+)" else "Ters (−)",
                    it.getString("label"), it.getInt("n"),
                    c.getInt("1"), c.getInt("2"), c.getInt("3"), c.getInt("4"), c.getInt("5"),
                    it.opt("mean"), it.opt("reversed_mean"), it.opt("sd"), it.opt("corrected_r")
                )
            )
        }

        val sheets = listOf(
            "Ham Yanitlar" to buildSheetXml(rawRows),
            "Ozet ve Guvenilirlik" to buildSheetXml(sumRows, setOf(0, 19)),
            "Ters Madde ve Kalite" to buildSheetXml(qRows, setOf(0, flaggedHdrRow)),
            "Istatistiksel Testler" to buildSheetXml(tRows, setOf(0, corrHdrRow)),
            "Demografik Dagilim" to buildSheetXml(demRows),
            "Kisim 2 Pedagojik" to buildSheetXml(pedRows),
            "Kisim 3 SUS" to buildSheetXml(susRows)
        )

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            fun put(path: String, content: ByteArray) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content)
                zos.closeEntry()
            }

            val ctOverrides = sheets.indices.joinToString("") {
                """<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>"""
            }
            put(
                "[Content_Types].xml",
                ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
                    """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
                    """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
                    """<Default Extension="xml" ContentType="application/xml"/>""" +
                    """<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""" +
                    """<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""" +
                    ctOverrides +
                    """</Types>""").toByteArray(Charsets.UTF_8)
            )
            put(
                "_rels/.rels",
                ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
                    """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
                    """<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>""" +
                    """</Relationships>""").toByteArray(Charsets.UTF_8)
            )
            val wbSheets = sheets.mapIndexed { idx, (title, _) ->
                """<sheet name="${xmlEsc(title)}" sheetId="${idx + 1}" r:id="rId${idx + 1}"/>"""
            }.joinToString("")
            put(
                "xl/workbook.xml",
                ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
                    """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""" +
                    """<sheets>$wbSheets</sheets></workbook>""").toByteArray(Charsets.UTF_8)
            )
            val wbRels = sheets.indices.joinToString("") {
                """<Relationship Id="rId${it + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${it + 1}.xml"/>"""
            } + """<Relationship Id="rId${sheets.size + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>"""
            put(
                "xl/_rels/workbook.xml.rels",
                ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
                    """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$wbRels</Relationships>""").toByteArray(Charsets.UTF_8)
            )
            put(
                "xl/styles.xml",
                ("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" +
                    """<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""" +
                    """<fonts count="2"><font><sz val="10"/><name val="Calibri"/></font><font><b/><sz val="10"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font></fonts>""" +
                    """<fills count="3"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill><fill><patternFill patternType="solid"><fgColor rgb="FF0F6B75"/></patternFill></fill></fills>""" +
                    """<borders count="1"><border><left/><right/><top/><bottom/><diagonal/></border></borders>""" +
                    """<cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>""" +
                    """<cellXfs count="2"><xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/><xf numFmtId="0" fontId="1" fillId="2" borderId="0" xfId="0" applyFont="1" applyFill="1"/></cellXfs>""" +
                    """</styleSheet>""").toByteArray(Charsets.UTF_8)
            )
            sheets.forEachIndexed { idx, (_, bytes) -> put("xl/worksheets/sheet${idx + 1}.xml", bytes) }
        }
        return baos.toByteArray()
    }
}
