package com.opia.omr

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

class SurveyDb(context: Context) : SQLiteOpenHelper(context, "opia_omr.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS responses (
                id TEXT PRIMARY KEY,
                source TEXT NOT NULL,
                source_file TEXT,
                batch_name TEXT,
                external_timestamp TEXT,
                row_hash TEXT,
                scan_id TEXT,
                warped_image TEXT,
                answers_json TEXT NOT NULL,
                meta_json TEXT,
                sus_score REAL,
                pedagogic_mean REAL,
                consent TEXT,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_responses_source ON responses(source)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_responses_hash ON responses(row_hash)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_responses_consent ON responses(consent)")

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_scans (
                scan_id TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS pending_imports (
                import_token TEXT PRIMARY KEY,
                payload_json TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            db.delete("responses", "consent = ?", arrayOf(QualityAnalyzer.DECLINED_CONSENT))
        }
    }

    private fun nowIso(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date())
    }

    fun computeRowHash(answers: JSONObject, externalTimestamp: String = ""): String {
        val canonical = StringBuilder()
        canonical.append(externalTimestamp.trim()).append('|')
        for (qid in SurveySchema.ALL_QUESTION_IDS) {
            canonical.append(qid).append('=')
            val v = answers.opt(qid)
            if (v is JSONArray) {
                val items = (0 until v.length()).map { v.optString(it) }
                canonical.append(items.joinToString(","))
            } else if (v != null && v !== JSONObject.NULL) {
                canonical.append(v.toString())
            }
            canonical.append(';')
        }
        val md = MessageDigest.getInstance("SHA-256")
        val digest = md.digest(canonical.toString().toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    fun savePendingScan(scanResult: JSONObject) {
        val cv = ContentValues().apply {
            put("scan_id", scanResult.getString("scan_id"))
            put("payload_json", scanResult.toString())
            put("created_at", nowIso())
        }
        writableDatabase.insertWithOnConflict("pending_scans", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getPendingScan(scanId: String): JSONObject? {
        readableDatabase.rawQuery(
            "SELECT payload_json FROM pending_scans WHERE scan_id = ?",
            arrayOf(scanId)
        ).use { c ->
            return if (c.moveToFirst()) JSONObject(c.getString(0)) else null
        }
    }

    fun savePendingImport(token: String, payload: JSONObject) {
        val cv = ContentValues().apply {
            put("import_token", token)
            put("payload_json", payload.toString())
            put("created_at", nowIso())
        }
        writableDatabase.insertWithOnConflict("pending_imports", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun getPendingImport(token: String): JSONObject? {
        readableDatabase.rawQuery(
            "SELECT payload_json FROM pending_imports WHERE import_token = ?",
            arrayOf(token)
        ).use { c ->
            return if (c.moveToFirst()) JSONObject(c.getString(0)) else null
        }
    }

    fun deletePendingImport(token: String) {
        writableDatabase.delete("pending_imports", "import_token = ?", arrayOf(token))
    }

    fun getExistingHashes(): MutableSet<String> {
        val out = mutableSetOf<String>()
        readableDatabase.rawQuery("SELECT row_hash FROM responses WHERE row_hash IS NOT NULL", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    private fun cursorToJson(c: Cursor): JSONObject {
        val answers = JSONObject(c.getString(c.getColumnIndexOrThrow("answers_json")))
        val obj = JSONObject()
        obj.put("id", c.getString(c.getColumnIndexOrThrow("id")))
        obj.put("source", c.getString(c.getColumnIndexOrThrow("source")))
        obj.put("source_file", c.getString(c.getColumnIndexOrThrow("source_file")) ?: "")
        obj.put("batch_name", c.getString(c.getColumnIndexOrThrow("batch_name")) ?: "")
        obj.put("external_timestamp", c.getString(c.getColumnIndexOrThrow("external_timestamp")) ?: "")
        obj.put("row_hash", c.getString(c.getColumnIndexOrThrow("row_hash")) ?: "")
        val scanIdIdx = c.getColumnIndexOrThrow("scan_id")
        obj.put("scan_id", if (c.isNull(scanIdIdx)) JSONObject.NULL else c.getString(scanIdIdx))
        val warpIdx = c.getColumnIndexOrThrow("warped_image")
        obj.put("warped_image", if (c.isNull(warpIdx)) JSONObject.NULL else c.getString(warpIdx))
        obj.put("answers", answers)
        val metaStr = c.getString(c.getColumnIndexOrThrow("meta_json"))
        obj.put("meta", if (metaStr.isNullOrEmpty()) JSONObject() else JSONObject(metaStr))
        val susIdx = c.getColumnIndexOrThrow("sus_score")
        obj.put("sus_score", if (c.isNull(susIdx)) JSONObject.NULL else c.getDouble(susIdx))
        val pedIdx = c.getColumnIndexOrThrow("pedagogic_mean")
        obj.put("pedagogic_mean", if (c.isNull(pedIdx)) JSONObject.NULL else c.getDouble(pedIdx))
        obj.put("consent", c.getString(c.getColumnIndexOrThrow("consent")) ?: "Belirtilmedi")
        obj.put("quality", QualityAnalyzer.analyze(answers))
        obj.put("created_at", c.getString(c.getColumnIndexOrThrow("created_at")))
        obj.put("updated_at", c.getString(c.getColumnIndexOrThrow("updated_at")))
        return obj
    }

    fun bulkCreate(items: List<JSONObject>): List<JSONObject> {
        val db = writableDatabase
        val now = nowIso()
        val inserted = mutableListOf<JSONObject>()
        db.beginTransaction()
        try {
            for (item in items) {
                val cleaned = SurveySchema.sanitizeAnswers(item.optJSONObject("answers") ?: JSONObject())
                if (QualityAnalyzer.isConsentDeclined(cleaned)) continue
                val sus = SurveySchema.computeSusScore(cleaned)
                val ped = SurveySchema.computePedagogicMean(cleaned)
                val consent = cleaned.optString("q1", "").ifBlank { "Belirtilmedi" }
                val extTs = item.optString("external_timestamp", "")
                val rHash = item.optString("row_hash", "").ifBlank { computeRowHash(cleaned, extTs) }
                val rid = UUID.randomUUID().toString().replace("-", "")
                val scanId = if (item.isNull("scan_id")) null else item.optString("scan_id", "").ifBlank { null }
                val warpedImg = if (item.isNull("warped_image")) null else item.optString("warped_image", "").ifBlank { null }
                val meta = item.optJSONObject("meta") ?: JSONObject()

                val cv = ContentValues().apply {
                    put("id", rid)
                    put("source", item.optString("source", "manuel"))
                    put("source_file", item.optString("source_file", ""))
                    put("batch_name", item.optString("batch_name", ""))
                    put("external_timestamp", extTs)
                    put("row_hash", rHash)
                    if (scanId != null) put("scan_id", scanId) else putNull("scan_id")
                    if (warpedImg != null) put("warped_image", warpedImg) else putNull("warped_image")
                    put("answers_json", cleaned.toString())
                    put("meta_json", meta.toString())
                    if (sus != null) put("sus_score", sus) else putNull("sus_score")
                    if (ped != null) put("pedagogic_mean", ped) else putNull("pedagogic_mean")
                    put("consent", consent)
                    put("created_at", now)
                    put("updated_at", now)
                }
                db.insert("responses", null, cv)

                inserted.add(
                    JSONObject()
                        .put("id", rid)
                        .put("source", item.optString("source", "manuel"))
                        .put("source_file", item.optString("source_file", ""))
                        .put("batch_name", item.optString("batch_name", ""))
                        .put("external_timestamp", extTs)
                        .put("row_hash", rHash)
                        .put("scan_id", scanId ?: JSONObject.NULL)
                        .put("warped_image", warpedImg ?: JSONObject.NULL)
                        .put("answers", cleaned)
                        .put("meta", meta)
                        .put("sus_score", sus ?: JSONObject.NULL)
                        .put("pedagogic_mean", ped ?: JSONObject.NULL)
                        .put("consent", consent)
                        .put("quality", QualityAnalyzer.analyze(cleaned))
                        .put("created_at", now)
                        .put("updated_at", now)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return inserted
    }

    fun listResponses(
        source: String = "all",
        consent: String = "all",
        q2: String = "",
        q3: String = "",
        q4: String = "",
        search: String = "",
        quality: String = "all"
    ): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        readableDatabase.rawQuery("SELECT * FROM responses ORDER BY created_at DESC", null).use { c ->
            while (c.moveToNext()) {
                val rec = cursorToJson(c)
                if (matchesFilters(rec, source, consent, q2, q3, q4, search, quality)) out.add(rec)
            }
        }
        return out
    }

    private fun matchesFilters(
        rec: JSONObject,
        source: String,
        consent: String,
        q2: String,
        q3: String,
        q4: String,
        search: String,
        quality: String
    ): Boolean {
        val recSrc = rec.optString("source", "")
        if (source.isNotEmpty() && source != "all") {
            if (source == "optik") {
                if (recSrc != "optik_tarama" && recSrc != "optik_fotograf") return false
            } else if (recSrc != source) {
                return false
            }
        }
        val recConsent = rec.optString("consent", "")
        if (consent == "approved_only" && recConsent != QualityAnalyzer.APPROVED_CONSENT) return false
        if (consent == "declined_only" && recConsent != QualityAnalyzer.DECLINED_CONSENT) return false

        val qFlag = rec.optJSONObject("quality")?.optString("flag", "clean") ?: "clean"
        if (quality == "exclude_random" && qFlag == "random") return false
        if (quality == "clean_only" && qFlag != "clean") return false
        if (quality == "flagged_only" && qFlag == "clean") return false
        if (quality == "random_only" && qFlag != "random") return false

        val ans = rec.optJSONObject("answers") ?: JSONObject()
        if (q2.isNotEmpty() && q2 != "all" && ans.optString("q2", "") != q2) return false
        if (q3.isNotEmpty() && q3 != "all" && ans.optString("q3", "") != q3) return false
        if (q4.isNotEmpty() && q4 != "all" && ans.optString("q4", "") != q4) return false

        if (search.isNotBlank()) {
            val sLow = SurveySchema.trLower(search)
            val q5Arr = ans.optJSONArray("q5")
            val q5Str = if (q5Arr != null) (0 until q5Arr.length()).joinToString(" ") { q5Arr.optString(it) } else ""
            val qLabel = rec.optJSONObject("quality")?.optString("label", "") ?: ""
            val hay = SurveySchema.trLower(
                "${rec.optString("source_file")} ${rec.optString("batch_name")} $recSrc " +
                    "${ans.optString("q2")} ${ans.optString("q3")} ${ans.optString("q4")} $q5Str $qLabel"
            )
            if (!hay.contains(sLow)) return false
        }
        return true
    }

    fun getResponse(id: String): JSONObject? {
        readableDatabase.rawQuery("SELECT * FROM responses WHERE id = ?", arrayOf(id)).use { c ->
            return if (c.moveToFirst()) cursorToJson(c) else null
        }
    }

    fun updateResponse(id: String, rawAnswers: JSONObject, batchName: String? = null): JSONObject? {
        val existing = getResponse(id) ?: return null
        val cleaned = SurveySchema.sanitizeAnswers(rawAnswers)
        if (QualityAnalyzer.isConsentDeclined(cleaned)) {
            writableDatabase.delete("responses", "id = ?", arrayOf(id))
            return JSONObject().put("id", id).put("deleted", true).put("reason", "consent_declined")
        }
        val sus = SurveySchema.computeSusScore(cleaned)
        val ped = SurveySchema.computePedagogicMean(cleaned)
        val consent = cleaned.optString("q1", "").ifBlank { "Belirtilmedi" }
        val rHash = computeRowHash(cleaned, existing.optString("external_timestamp", ""))
        val cv = ContentValues().apply {
            put("answers_json", cleaned.toString())
            if (sus != null) put("sus_score", sus) else putNull("sus_score")
            if (ped != null) put("pedagogic_mean", ped) else putNull("pedagogic_mean")
            put("consent", consent)
            put("row_hash", rHash)
            if (batchName != null) put("batch_name", batchName)
            put("updated_at", nowIso())
        }
        writableDatabase.update("responses", cv, "id = ?", arrayOf(id))
        return getResponse(id)
    }

    fun deleteResponse(id: String): Boolean {
        return writableDatabase.delete("responses", "id = ?", arrayOf(id)) > 0
    }

    fun bulkDelete(ids: List<String>): Int {
        if (ids.isEmpty()) return 0
        val placeholders = ids.joinToString(",") { "?" }
        return writableDatabase.delete("responses", "id IN ($placeholders)", ids.toTypedArray())
    }
}
