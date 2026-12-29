package com.opia.omr

import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class GoogleFormsImporter(private val db: SurveyDb) {

    private val likertPhrases = listOf(
        "kesinlikle katilmiyorum" to 1,
        "hic katilmiyorum" to 1,
        "kesinlikle katiliyorum" to 5,
        "tamamen katiliyorum" to 5,
        "katilmiyorum" to 2,
        "kararsizim" to 3,
        "notr" to 3,
        "katiliyorum" to 4
    )

    private val stopwords = setOf(
        "ve", "veya", "ile", "bir", "bu", "icin", "gibi", "daha", "cok", "en",
        "mi", "mu", "ne", "ya", "da", "de", "in", "nin", "nun", "i", "a", "e"
    )

    private fun tokens(text: String): Set<String> {
        val cleaned = SurveySchema.trFold(text).replace(Regex("[^a-z0-9\\s]"), " ")
        return cleaned.split(Regex("\\s+")).filter { it.length > 1 && it !in stopwords }.toSet()
    }

    private fun extractBracket(header: String): Pair<String, String> {
        val m = Regex("\\[(.*)\\]\\s*$").find(header)
        return if (m != null) {
            header.substring(0, m.range.first).trim() to m.groupValues[1].trim()
        } else {
            header.trim() to ""
        }
    }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        // Fast bigram Dice / SequenceMatcher approximation
        val len = max(a.length, b.length)
        if (len <= 140) {
            val prev = IntArray(b.length + 1)
            val curr = IntArray(b.length + 1)
            for (i in 1..a.length) {
                curr[0] = 0
                val ca = a[i - 1]
                for (j in 1..b.length) {
                    curr[j] = if (ca == b[j - 1]) prev[j - 1] + 1 else max(prev[j], curr[j - 1])
                }
                System.arraycopy(curr, 0, prev, 0, b.length + 1)
            }
            return (2.0 * prev[b.length]) / (a.length + b.length)
        }
        val ga = a.windowed(3, 1, false).toSet()
        val gb = b.windowed(3, 1, false).toSet()
        if (ga.isEmpty() || gb.isEmpty()) return 0.0
        val inter = ga.count { it in gb }
        return (2.0 * inter) / (ga.size + gb.size)
    }

    private fun decodeCsvBytes(raw: ByteArray): String {
        val stripped = if (raw.size >= 3 && raw[0] == 0xEF.toByte() && raw[1] == 0xBB.toByte() && raw[2] == 0xBF.toByte()) {
            raw.copyOfRange(3, raw.size)
        } else raw
        for (name in listOf("UTF-8", "windows-1254", "ISO-8859-9")) {
            try {
                val dec = Charset.forName(name).newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                return dec.decode(ByteBuffer.wrap(stripped)).toString()
            } catch (_: Exception) {
            }
        }
        return String(stripped, Charsets.UTF_8)
    }

    private fun parseCsvText(text: String, forceTab: Boolean): Pair<List<String>, List<List<String>>> {
        val sample = text.take(4096)
        val delim = if (forceTab) '\t' else {
            val cComma = sample.count { it == ',' }
            val cSemi = sample.count { it == ';' }
            val cTab = sample.count { it == '\t' }
            when {
                cTab > cComma && cTab > cSemi -> '\t'
                cSemi > cComma -> ';'
                else -> ','
            }
        }

        val rows = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(ch)
                }
            } else {
                when (ch) {
                    '"' -> inQuotes = true
                    delim -> {
                        currentRow.add(field.toString().trim())
                        field.setLength(0)
                    }
                    '\n', '\r' -> {
                        if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                        currentRow.add(field.toString().trim())
                        field.setLength(0)
                        if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
                        currentRow.clear()
                    }
                    else -> field.append(ch)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString().trim())
            if (currentRow.any { it.isNotEmpty() }) rows.add(currentRow.toList())
        }

        if (rows.isEmpty()) throw IllegalArgumentException("CSV dosyasında veri satırı bulunamadı.")
        val headers = rows[0]
        val nCols = headers.size
        val body = rows.drop(1).map { r ->
            if (r.size >= nCols) r.take(nCols) else r + List(nCols - r.size) { "" }
        }
        return headers to body
    }

    private fun colRefToIndex(ref: String): Int {
        var idx = 0
        for (ch in ref) {
            if (ch in 'A'..'Z') idx = idx * 26 + (ch - 'A' + 1)
            else if (ch in 'a'..'z') idx = idx * 26 + (ch - 'a' + 1)
            else break
        }
        return (idx - 1).coerceAtLeast(0)
    }

    private fun parseXlsxBytes(data: ByteArray): Pair<List<String>, List<List<String>>> {
        var sharedStringsXml: ByteArray? = null
        var firstSheetXml: ByteArray? = null
        var sheetEntryName: String? = null

        ZipInputStream(ByteArrayInputStream(data)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val name = entry.name
                when {
                    name == "xl/sharedStrings.xml" -> sharedStringsXml = zis.readBytes()
                    name == "xl/worksheets/sheet1.xml" -> firstSheetXml = zis.readBytes()
                    name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml") && firstSheetXml == null -> {
                        if (sheetEntryName == null || name < sheetEntryName!!) {
                            sheetEntryName = name
                            firstSheetXml = zis.readBytes()
                        }
                    }
                }
                zis.closeEntry()
            }
        }

        val sheetBytes = firstSheetXml ?: throw IllegalArgumentException("Excel çalışma sayfası bulunamadı.")

        val sharedStrings = mutableListOf<String>()
        sharedStringsXml?.let { bytes ->
            val p = Xml.newPullParser()
            p.setInput(ByteArrayInputStream(bytes), "UTF-8")
            var event = p.eventType
            var inSi = false
            var inT = false
            val sb = StringBuilder()
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        if (p.name == "si") { inSi = true; sb.setLength(0) }
                        else if (inSi && p.name == "t") inT = true
                    }
                    XmlPullParser.TEXT -> if (inT) sb.append(p.text)
                    XmlPullParser.END_TAG -> {
                        if (p.name == "t") inT = false
                        else if (p.name == "si") { inSi = false; sharedStrings.add(sb.toString()) }
                    }
                }
                event = p.next()
            }
        }

        val rawRows = mutableListOf<List<String>>()
        val p = Xml.newPullParser()
        p.setInput(ByteArrayInputStream(sheetBytes), "UTF-8")
        var event = p.eventType
        var rowMap = mutableMapOf<Int, String>()
        var curCol = -1
        var curType = ""
        var inV = false
        var inInlineT = false
        val sb = StringBuilder()
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (p.name) {
                    "row" -> rowMap = mutableMapOf()
                    "c" -> {
                        val ref = p.getAttributeValue(null, "r") ?: ""
                        curCol = if (ref.isNotEmpty()) colRefToIndex(ref) else (rowMap.keys.maxOrNull() ?: -1) + 1
                        curType = p.getAttributeValue(null, "t") ?: ""
                        sb.setLength(0)
                    }
                    "v" -> inV = true
                    "t" -> if (curType == "inlineStr") inInlineT = true
                }
                XmlPullParser.TEXT -> if (inV || inInlineT) sb.append(p.text)
                XmlPullParser.END_TAG -> when (p.name) {
                    "v" -> inV = false
                    "t" -> inInlineT = false
                    "c" -> {
                        val rawVal = sb.toString()
                        val strVal = when (curType) {
                            "s" -> rawVal.toIntOrNull()?.let { sharedStrings.getOrNull(it) } ?: ""
                            "b" -> if (rawVal == "1") "TRUE" else "FALSE"
                            else -> rawVal
                        }.trim()
                        if (curCol >= 0) rowMap[curCol] = strVal
                    }
                    "row" -> {
                        if (rowMap.values.any { it.isNotEmpty() }) {
                            val maxCol = rowMap.keys.maxOrNull() ?: 0
                            rawRows.add((0..maxCol).map { rowMap[it] ?: "" })
                        }
                    }
                }
            }
            event = p.next()
        }

        if (rawRows.isEmpty()) throw IllegalArgumentException("Excel dosyası boş görünüyor.")
        val headers = rawRows[0]
        val nCols = headers.size
        val body = rawRows.drop(1).map { r ->
            if (r.size >= nCols) r.take(nCols) else r + List(nCols - r.size) { "" }
        }
        return headers to body
    }

    private fun parseTabular(filename: String, rawBytes: ByteArray): Pair<List<String>, List<List<String>>> {
        var name = filename.lowercase()
        var bytes = rawBytes
        if (name.endsWith(".zip")) {
            var found: ByteArray? = null
            var foundName = ""
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                while (true) {
                    val e = zis.nextEntry ?: break
                    val en = e.name.lowercase()
                    if (!en.startsWith("__macosx") && (en.endsWith(".csv") || en.endsWith(".tsv"))) {
                        found = zis.readBytes()
                        foundName = en
                        break
                    }
                    zis.closeEntry()
                }
            }
            bytes = found ?: throw IllegalArgumentException("ZIP arşivinde CSV veya TSV dosyası bulunamadı.")
            name = foundName
        }
        if (name.endsWith(".xlsx") || name.endsWith(".xlsm")) {
            return parseXlsxBytes(bytes)
        }
        val text = decodeCsvBytes(bytes)
        if (text.isBlank()) throw IllegalArgumentException("Dosya boş görünüyor.")
        return parseCsvText(text, forceTab = name.endsWith(".tsv"))
    }

    private fun matchHeaderToTarget(header: String): Pair<String?, Int> {
        val hf = SurveySchema.trFold(header)
        if (hf.length < 35 && listOf("zaman damgasi", "timestamp", "tarih", "gonderim zamani").any { hf.contains(it) }) {
            return "timestamp" to 98
        }
        val trimmed = hf.trim()
        if (SurveySchema.QUESTION_MAP.containsKey(trimmed)) return trimmed to 100

        val (prefix, inner) = extractBracket(header)
        val searchText = if (inner.isNotEmpty()) inner else header
        val sf = SurveySchema.trFold(searchText)
        val pf = SurveySchema.trFold(prefix)
        val stoks = tokens(searchText)

        val secHint = when {
            listOf("kisim 3", "sus", "kullanilabilirlik").any { pf.contains(it) || hf.contains(it) } -> 3
            listOf("kisim 2", "pedagojik", "arayuz", "degerlendirme").any { pf.contains(it) || hf.contains(it) } -> 2
            listOf("kisim 1", "demografik", "onam").any { pf.contains(it) || hf.contains(it) } -> 1
            else -> null
        }

        val mCode = Regex("^(q[1-5]|p(?:1[0-2]|[1-9])|s(?:10|[1-9]))\\b").find(sf)
        if (mCode != null && SurveySchema.QUESTION_MAP.containsKey(mCode.groupValues[1])) {
            return mCode.groupValues[1] to 98
        }

        var bestQid: String? = null
        var bestScore = 0.0
        for (q in SurveySchema.QUESTIONS) {
            val qf = SurveySchema.trFold(q.label)
            val qtoks = tokens(q.label)
            val qshort = SurveySchema.trFold(q.shortLabel)

            var sc = if (sf == qf || (sf.length >= 18 && (qf.contains(sf) || sf.contains(qf)))) {
                0.96
            } else {
                val seq = similarity(sf, qf)
                val union = (stoks + qtoks).size.coerceAtLeast(1)
                val inter = stoks.count { it in qtoks }
                val overlap = inter.toDouble() / union
                val recall = if (stoks.isNotEmpty()) inter.toDouble() / min(stoks.size, qtoks.size).coerceAtLeast(1) else 0.0
                var base = 0.42 * seq + 0.35 * overlap + 0.23 * recall
                if (qshort.isNotEmpty() && sf.contains(qshort)) base = max(base, 0.85)
                base
            }

            if (secHint != null) {
                sc += if (q.section == secHint) 0.14 else -0.08
            }
            if (q.id == "p12" && (sf.contains("odev") || sf.contains("ders calisirken") || sf.contains("tekrar"))) sc += 0.18
            if (q.id == "s1" && (sf.contains("sik sik") || sf.contains("bireysel calisma"))) sc += 0.18

            if (sc > bestScore) {
                bestScore = sc
                bestQid = q.id
            }
        }
        val conf = (bestScore.coerceIn(0.0, 1.0) * 100.0).roundToInt()
        return if (conf < 42) null to conf else bestQid to min(100, conf)
    }

    private fun normalizeLikert(valStr: String): Int? {
        val s = valStr.trim()
        if (s.isEmpty()) return null
        if (s in setOf("1", "2", "3", "4", "5")) return s.toInt()
        val m = Regex("^([1-5])(?:[.,]0+)?(?:\\s*[-:.)(\\s]|$)").find(s)
        if (m != null) return m.groupValues[1].toInt()
        val sf = SurveySchema.trFold(s)
        for ((phrase, score) in likertPhrases) {
            if (sf.contains(phrase)) return score
        }
        return null
    }

    private fun normalizeSingleOption(valStr: String, options: List<String>, qid: String): String? {
        val s = valStr.trim()
        if (s.isEmpty()) return null
        if (s in options) return s
        val sf = SurveySchema.trFold(s)
        if (qid == "q1") {
            if (sf.startsWith("evet") || sf.contains("onayliyorum")) return "Evet, onaylıyorum."
            if (sf.startsWith("hayir") || sf.contains("istemiyorum")) return "Hayır, katılmak istemiyorum."
        }
        if (qid == "q3") {
            if (sf.contains("mezun")) return "Mezun (Özel Öğretim Kursu)"
            val m = Regex("\\b(5|6|7|8|9|10|11|12)\\b").find(sf)
            if (m != null) return "${m.groupValues[1]}."
        }
        if (qid == "q4" && (sf.contains("matematik") || sf.contains("geometri"))) {
            return "Matematik / Geometri"
        }
        var bestOpt: String? = null
        var bestR = 0.0
        for (opt in options) {
            val of = SurveySchema.trFold(opt)
            if (sf == of || (sf.length >= 4 && (of.contains(sf) || sf.contains(of)))) return opt
            val r = similarity(sf, of)
            if (r > bestR) { bestR = r; bestOpt = opt }
        }
        return if (bestR >= 0.62) bestOpt else null
    }

    private fun normalizeMultiQ5(valStr: String, options: List<String>): JSONArray {
        val out = JSONArray()
        if (valStr.isBlank()) return out
        val selected = linkedSetOf<String>()
        for (part in valStr.split(Regex("[,;\\n]+")).map { it.trim() }.filter { it.isNotEmpty() }) {
            val pf = SurveySchema.trFold(part)
            var matched: String? = null
            for (opt in options) {
                val of = SurveySchema.trFold(opt)
                if (pf == of || (pf.length >= 3 && of.contains(pf)) || (of.length >= 4 && pf.contains(of))) {
                    matched = opt
                    break
                }
            }
            if (matched == null) {
                matched = when {
                    pf.contains("eba") || pf.contains("ogm") -> "EBA / OGM Materyal"
                    pf.contains("kullanmadim") || pf.contains("hicbiri") || pf == "yok" -> "Daha önce kullanmadım"
                    pf.contains("phet") -> "PhET"
                    pf.contains("geogebra") -> "GeoGebra"
                    pf.contains("desmos") -> "Desmos"
                    else -> null
                }
            }
            if (matched != null) selected.add(matched)
        }
        selected.forEach { out.put(it) }
        return out
    }

    private fun parseRowsWithMapping(rows: List<List<String>>, mapping: Map<String, String>): List<Pair<String, JSONObject>> {
        val parsed = mutableListOf<Pair<String, JSONObject>>()
        for (row in rows) {
            var extTs = ""
            val ans = JSONObject()
            for (q in SurveySchema.QUESTIONS) {
                ans.put(q.id, if (q.type == "multi") JSONArray() else JSONObject.NULL)
            }
            for ((colStr, target) in mapping) {
                if (target.isBlank()) continue
                val ci = colStr.toIntOrNull() ?: continue
                if (ci < 0 || ci >= row.size) continue
                val rawVal = row[ci]
                if (target == "timestamp") {
                    extTs = rawVal
                } else {
                    val q = SurveySchema.QUESTION_MAP[target] ?: continue
                    when (q.type) {
                        "likert" -> ans.put(target, normalizeLikert(rawVal) ?: JSONObject.NULL)
                        "multi" -> ans.put(target, normalizeMultiQ5(rawVal, q.options.map { it.toString() }))
                        else -> ans.put(target, normalizeSingleOption(rawVal, q.options.map { it.toString() }, target) ?: JSONObject.NULL)
                    }
                }
            }
            parsed.add(extTs to ans)
        }
        return parsed
    }

    fun preview(filename: String, data: ByteArray): JSONObject {
        val (headers, body) = parseTabular(filename, data)
        data class Cand(val conf: Int, val idx: Int, val target: String)
        val cands = mutableListOf<Cand>()
        val rawSuggested = Array<Pair<String?, Int>>(headers.size) { null to 0 }
        for ((idx, h) in headers.withIndex()) {
            val (t, conf) = matchHeaderToTarget(h)
            rawSuggested[idx] = t to conf
            if (t != null) cands.add(Cand(conf, idx, t))
        }
        cands.sortByDescending { it.conf }
        val used = mutableSetOf<String>()
        val assigned = linkedMapOf<String, String>()
        for (c in cands) {
            if (c.target in used) continue
            used.add(c.target)
            assigned[c.idx.toString()] = c.target
        }

        val colsArr = JSONArray()
        for ((idx, h) in headers.withIndex()) {
            val samples = JSONArray()
            body.take(8).mapNotNull { it.getOrNull(idx)?.takeIf { s -> s.isNotEmpty() } }.take(3).forEach { samples.put(it) }
            val (sug, conf) = rawSuggested[idx]
            colsArr.put(
                JSONObject()
                    .put("index", idx)
                    .put("header", h)
                    .put("suggested", sug ?: JSONObject.NULL)
                    .put("confidence", conf)
                    .put("mapped_to", assigned[idx.toString()] ?: "")
                    .put("samples", samples)
            )
        }

        val parsed = parseRowsWithMapping(body, assigned)
        val existing = db.getExistingHashes()
        var dupCount = 0
        var validCount = 0
        var declinedCount = 0
        for ((ts, ans) in parsed) {
            if (QualityAnalyzer.isConsentDeclined(ans)) {
                declinedCount++
                continue
            }
            if (db.computeRowHash(ans, ts) in existing) dupCount++
            if (hasAnyAnswer(ans)) validCount++
        }

        val mappedQs = assigned.values.filter { SurveySchema.QUESTION_MAP.containsKey(it) }.toSet()
        val missing = SurveySchema.ALL_QUESTION_IDS.filter { it !in mappedQs }

        val token = UUID.randomUUID().toString().replace("-", "").take(20)
        val pendingRows = JSONArray()
        for (r in body) pendingRows.put(JSONArray(r))
        db.savePendingImport(
            token,
            JSONObject()
                .put("filename", filename)
                .put("headers", JSONArray(headers))
                .put("rows", pendingRows)
        )

        val previewArr = JSONArray()
        for ((ts, ans) in parsed.take(5)) {
            previewArr.put(
                JSONObject()
                    .put("external_timestamp", ts)
                    .put("answers", ans)
                    .put("is_duplicate", db.computeRowHash(ans, ts) in existing)
                    .put("is_declined", QualityAnalyzer.isConsentDeclined(ans))
            )
        }

        val mapObj = JSONObject()
        assigned.forEach { (k, v) -> mapObj.put(k, v) }

        return JSONObject()
            .put("import_token", token)
            .put("filename", filename)
            .put("total_rows", body.size)
            .put("valid_rows", validCount)
            .put("duplicate_count", dupCount)
            .put("declined_count", declinedCount)
            .put("columns", colsArr)
            .put("column_mapping", mapObj)
            .put("mapped_question_count", mappedQs.size)
            .put("missing_questions", JSONArray(missing))
            .put("preview_rows", previewArr)
    }

    private fun hasAnyAnswer(ans: JSONObject): Boolean {
        for (qid in SurveySchema.ALL_QUESTION_IDS) {
            val v = ans.opt(qid)
            if (v is JSONArray && v.length() > 0) return true
            if (v != null && v !== JSONObject.NULL && v.toString().isNotEmpty()) return true
        }
        return false
    }

    fun commit(token: String, mappingJson: JSONObject, skipDuplicates: Boolean, batchName: String): JSONObject {
        val pending = db.getPendingImport(token)
            ?: throw IllegalArgumentException("İçe aktarma oturumu bulunamadı. Dosyayı yeniden yükleyin.")
        val filename = pending.getString("filename")
        val rowsArr = pending.getJSONArray("rows")
        val body = mutableListOf<List<String>>()
        for (i in 0 until rowsArr.length()) {
            val r = rowsArr.getJSONArray(i)
            body.add((0 until r.length()).map { r.optString(it, "") })
        }
        val mapping = mutableMapOf<String, String>()
        mappingJson.keys().forEach { k -> mapping[k] = mappingJson.optString(k, "") }

        val parsed = parseRowsWithMapping(body, mapping)
        val existing = if (skipDuplicates) db.getExistingHashes() else mutableSetOf()
        val toInsert = mutableListOf<JSONObject>()
        var skippedDup = 0
        var skippedEmpty = 0
        var skippedDeclined = 0

        for ((ts, ans) in parsed) {
            if (!hasAnyAnswer(ans)) { skippedEmpty++; continue }
            if (QualityAnalyzer.isConsentDeclined(ans)) { skippedDeclined++; continue }
            val rHash = db.computeRowHash(ans, ts)
            if (skipDuplicates && rHash in existing) { skippedDup++; continue }
            existing.add(rHash)
            toInsert.add(
                JSONObject()
                    .put("source", "google_forms")
                    .put("source_file", filename)
                    .put("batch_name", batchName.ifBlank { filename })
                    .put("external_timestamp", ts)
                    .put("row_hash", rHash)
                    .put("answers", ans)
                    .put("meta", JSONObject().put("imported_from", filename))
            )
        }
        val inserted = db.bulkCreate(toInsert)
        db.deletePendingImport(token)
        return JSONObject()
            .put("inserted_count", inserted.size)
            .put("skipped_duplicates", skippedDup)
            .put("skipped_empty", skippedEmpty)
            .put("skipped_declined", skippedDeclined)
            .put("total_processed", parsed.size)
    }

    fun generateSampleCsvBytes(): ByteArray {
        fun esc(s: String): String =
            if (s.contains(',') || s.contains('"') || s.contains('\n')) "\"" + s.replace("\"", "\"\"") + "\"" else s

        val sb = StringBuilder()
        sb.append('\uFEFF')
        val headers = mutableListOf("Zaman damgası")
        for (q in SurveySchema.QUESTIONS) {
            when (q.section) {
                1 -> headers.add(q.label)
                2 -> headers.add("KISIM 2: Karşılaştırmalı Pedagojik Değerlendirme [${q.number}. ${q.label}]")
                else -> headers.add("KISIM 3: Sistem Kullanılabilirlik Ölçeği (SUS) [${q.number}. ${q.label}]")
            }
        }
        sb.append(headers.joinToString(",") { esc(it) }).append("\r\n")

        val rows = listOf(
            listOf("2026/12/20 10:12:04 ÖÖ GMT+3", "Evet, onaylıyorum.", "Devlet Fen Lisesi", "10.", "Fizik", "PhET, GeoGebra",
                "5", "4", "5", "5", "4", "5", "5", "5", "4", "5", "5", "5", "5", "1", "5", "2", "5", "1", "5", "1", "5", "2"),
            listOf("2026/12/20 10:15:33 ÖÖ GMT+3", "Evet, onaylıyorum.", "Devlet Fen Lisesi", "11.", "Kimya", "GeoGebra, EBA / OGM Materyal",
                "4", "4", "4", "5", "4", "4", "5", "4", "4", "5", "4", "4", "4", "2", "4", "2", "4", "2", "4", "2", "4", "2"),
            listOf("2026/12/20 10:21:08 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Lise", "9.", "Matematik / Geometri", "GeoGebra, Desmos",
                "5", "5", "5", "4", "5", "4", "4", "5", "4", "4", "5", "5", "5", "1", "4", "1", "5", "1", "5", "2", "4", "1"),
            listOf("2026/12/20 10:28:41 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Ortaokul", "7.", "Biyoloji", "EBA / OGM Materyal",
                "4", "3", "4", "4", "4", "3", "5", "4", "5", "5", "5", "4", "4", "2", "4", "3", "4", "2", "4", "2", "4", "3"),
            listOf("2026/12/20 10:34:19 ÖÖ GMT+3", "Evet, onaylıyorum.", "Özel Öğretim Kursu", "Mezun (Özel Öğretim Kursu)", "Fizik", "Daha önce kullanmadım",
                "4", "4", "3", "5", "4", "4", "4", "4", "3", "4", "4", "4", "4", "2", "3", "2", "4", "2", "4", "2", "3", "2"),
            listOf("2026/12/20 10:42:55 ÖÖ GMT+3", "Evet, onaylıyorum.", "Devlet Fen Lisesi", "12.", "Kimya", "PhET, EBA / OGM Materyal",
                "5", "4", "4", "5", "5", "5", "5", "4", "4", "5", "5", "5", "5", "1", "5", "1", "5", "1", "5", "1", "5", "1"),
            listOf("2026/12/20 11:31:50 ÖÖ GMT+3", "Hayır, katılmak istemiyorum.", "Özel Ortaokul", "6.", "Biyoloji", "Daha önce kullanmadım",
                "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3", "3")
        )
        for (r in rows) sb.append(r.joinToString(",") { esc(it) }).append("\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }
}
