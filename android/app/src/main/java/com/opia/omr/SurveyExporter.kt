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
        val headers = mutableListOf("id", "source", "source_file", "batch_name", "created_at", "pedagogic_mean", "sus_score")
        headers.addAll(SurveySchema.ALL_QUESTION_IDS)
        sb.append(headers.joinToString(",") { csvEsc(it) }).append("\r\n")
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: JSONObject()
            val row = mutableListOf<Any?>(
                r.optString("id"),
                r.optString("source"),
                r.optString("source_file"),
                r.optString("batch_name"),
                r.optString("created_at"),
                if (r.isNull("pedagogic_mean")) "" else r.opt("pedagogic_mean"),
                if (r.isNull("sus_score")) "" else r.opt("sus_score")
            )
            for (qid in SurveySchema.ALL_QUESTION_IDS) row.add(ans.opt(qid))
            sb.append(row.joinToString(",") { csvEsc(it) }).append("\r\n")
        }
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun exportJsonBytes(responses: List<JSONObject>): ByteArray {
        val stats = StatsEngine.computeStats(responses)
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

    /** Pure-Kotlin multi-sheet OOXML .xlsx generator (zero Apache POI dependency). */
    fun exportXlsxBytes(responses: List<JSONObject>): ByteArray {
        val stats = StatsEngine.computeStats(responses)
        val ov = stats.getJSONObject("overview")
        val pedOv = ov.getJSONObject("pedagogic")
        val susOv = ov.getJSONObject("sus")
        val src = ov.getJSONObject("source_counts")

        // Sheet 1: Ham Yanıtlar
        val rawRows = mutableListOf<List<Any?>>()
        val rawHdr = mutableListOf<Any?>("Kayıt ID", "Kaynak", "Kaynak Dosya", "Grup / Parti", "Tarih", "Kısım 2 Ort.", "SUS (0-100)")
        SurveySchema.QUESTIONS.forEach { rawHdr.add("${it.id.uppercase()} - ${it.shortLabel}") }
        rawRows.add(rawHdr)
        for (r in responses) {
            val ans = r.optJSONObject("answers") ?: JSONObject()
            val row = mutableListOf<Any?>(
                r.optString("id").take(8),
                r.optString("source"),
                r.optString("source_file"),
                r.optString("batch_name"),
                r.optString("created_at").take(19).replace('T', ' '),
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
            listOf("Toplam Yanıt Sayısı (N)", ov.getInt("total_responses")),
            listOf("Optik Okuyucu (Toplam)", ov.getInt("optik_total")),
            listOf("  - Taranmış Kâğıt", src.getInt("optik_tarama")),
            listOf("  - Kamera Fotoğrafı", src.getInt("optik_fotograf")),
            listOf("Google Forms İçe Aktarma", src.getInt("google_forms")),
            listOf("Onam Onaylayan (Evet)", "${ov.getInt("consent_yes")} (${ov.getDouble("consent_pct")}%)"),
            listOf("Onam Reddeden (Hayır)", ov.getInt("consent_no")),
            listOf("Kısım 2 Pedagojik Ortalama (1–5)", if (pedOv.isNull("mean")) "—" else pedOv.get("mean")),
            listOf("Kısım 2 Standart Sapma", if (pedOv.isNull("sd")) "—" else pedOv.get("sd")),
            listOf("Kısım 2 Medyan", if (pedOv.isNull("median")) "—" else pedOv.get("median")),
            listOf("Kısım 2 Cronbach Alfa (α)", if (pedOv.isNull("cronbach_alpha")) "—" else pedOv.get("cronbach_alpha")),
            listOf("SUS Ortalama Skor (0–100)", if (susOv.isNull("mean")) "—" else susOv.get("mean")),
            listOf("SUS Standart Sapma", if (susOv.isNull("sd")) "—" else susOv.get("sd")),
            listOf("SUS Medyan", if (susOv.isNull("median")) "—" else susOv.get("median")),
            listOf("SUS Not / Derece (Bangor)", "${susOv.optString("grade")} — ${susOv.optString("adjective")}"),
            listOf("SUS Kabul Edilebilirlik", susOv.optString("acceptability")),
            listOf("SUS Cronbach Alfa (α, ters kodlu)", if (susOv.isNull("cronbach_alpha")) "—" else susOv.get("cronbach_alpha")),
            listOf(),
            listOf("Alt Boyut (Kısım 2)", "N", "Ortalama", "SS", "Medyan")
        )
        val dimsArr = stats.getJSONObject("pedagogic").getJSONArray("dimensions")
        for (i in 0 until dimsArr.length()) {
            val d = dimsArr.getJSONObject(i)
            sumRows.add(listOf("${d.getString("code")}. ${d.getString("title")}", d.getInt("n"), d.opt("mean"), d.opt("sd"), d.opt("median")))
        }

        // Sheet 3: Demografik Dağılım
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

        // Sheet 4: Kısım 2 Pedagojik
        val pedRows = mutableListOf<List<Any?>>(
            listOf("Madde", "Alt Boyut", "İfade", "N", "1", "2", "3", "4", "5", "Ort.", "SS", "Medyan", "Katılım (4+5) %")
        )
        val pedItems = stats.getJSONObject("pedagogic").getJSONArray("items")
        for (i in 0 until pedItems.length()) {
            val it = pedItems.getJSONObject(i)
            val c = it.getJSONObject("counts")
            pedRows.add(
                listOf(
                    it.getString("id").uppercase(), it.optString("dimension"), it.getString("label"), it.getInt("n"),
                    c.getInt("1"), c.getInt("2"), c.getInt("3"), c.getInt("4"), c.getInt("5"),
                    it.opt("mean"), it.opt("sd"), it.opt("median"), "${it.getDouble("agree_pct")}%"
                )
            )
        }

        // Sheet 5: Kısım 3 SUS
        val susRows = mutableListOf<List<Any?>>(
            listOf("Madde", "Yön", "İfade", "N", "1", "2", "3", "4", "5", "Ort.", "SS", "Medyan", "4+5 %")
        )
        val susItems = stats.getJSONObject("sus").getJSONArray("items")
        for (i in 0 until susItems.length()) {
            val it = susItems.getJSONObject(i)
            val c = it.getJSONObject("counts")
            susRows.add(
                listOf(
                    it.getString("id").uppercase(),
                    if (it.getString("polarity") == "positive") "Olumlu (+)" else "Olumsuz (−)",
                    it.getString("label"), it.getInt("n"),
                    c.getInt("1"), c.getInt("2"), c.getInt("3"), c.getInt("4"), c.getInt("5"),
                    it.opt("mean"), it.opt("sd"), it.opt("median"), "${it.getDouble("agree_pct")}%"
                )
            )
        }

        val sheets = listOf(
            "Ham Yanitlar" to buildSheetXml(rawRows),
            "Ozet ve Guvenilirlik" to buildSheetXml(sumRows, setOf(0, 19)),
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
            // Styled header cell format (Opia teal #0F6B75 background, white bold font)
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
