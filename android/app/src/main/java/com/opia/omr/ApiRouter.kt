package com.opia.omr

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.core.Point
import org.opencv.imgcodecs.Imgcodecs
import java.io.File

data class ExportPayload(
    val filename: String,
    val mimeType: String,
    val bytes: ByteArray
)

class ApiRouter(
    private val db: SurveyDb,
    private val omr: OmrEngine,
    private val gforms: GoogleFormsImporter
) {

    fun dispatch(method: String, rawUrl: String, bodyStr: String): String {
        val uri = Uri.parse(if (rawUrl.startsWith("http")) rawUrl else "https://local$rawUrl")
        val path = uri.path ?: "/"
        val q = { key: String, def: String -> uri.getQueryParameter(key) ?: def }

        return when {
            method == "GET" && path == "/api/health" ->
                JSONObject().put("status", "ok").toString()

            method == "GET" && path == "/api/schema" -> {
                val tpl = omr.loadTemplate()
                SurveySchema.getSchemaPayload(tpl.canonicalW, tpl.canonicalH).toString()
            }

            method == "POST" && path == "/api/omr/scan" -> handleOmrScan(bodyStr)

            method == "POST" && path == "/api/omr/scan-demo" -> {
                val mode = q("mode", "filled")
                val thr = q("threshold", SurveySchema.DEFAULT_THRESHOLD.toString()).toDoubleOrNull()
                    ?: SurveySchema.DEFAULT_THRESHOLD
                val asset = if (mode == "blank") "omr/sample_blank_photo.jpg" else "omr/sample_filled_demo.jpg"
                val label = if (mode == "blank") "Örnek Boş Form (Fotoğraf)" else "Örnek Dolu Form (Fotoğraf)"
                val bgr = omr.loadAssetImageBgr(asset)
                val res = try {
                    omr.processImageBgr(bgr, label, "optik_fotograf", thr.coerceIn(0.05, 0.50))
                } finally {
                    bgr.release()
                }
                db.savePendingScan(res)
                JSONObject().put("scans", JSONArray().put(res)).put("errors", JSONArray()).toString()
            }

            method == "POST" && path.startsWith("/api/omr/rescan/") -> {
                val scanId = path.removePrefix("/api/omr/rescan/")
                handleRescan(scanId, bodyStr)
            }

            method == "POST" && path == "/api/omr/commit" -> handleOmrCommit(bodyStr)

            method == "POST" && path == "/api/import/google-forms/preview" -> handleGFormsPreview(bodyStr)

            method == "POST" && path == "/api/import/google-forms/commit" -> {
                val req = JSONObject(bodyStr)
                gforms.commit(
                    token = req.getString("import_token"),
                    mappingJson = req.optJSONObject("column_mapping") ?: JSONObject(),
                    skipDuplicates = req.optBoolean("skip_duplicates", true),
                    batchName = req.optString("batch_name", "")
                ).toString()
            }

            method == "GET" && path == "/api/stats" -> {
                val items = db.listResponses(
                    source = q("source", "all"),
                    consent = q("consent", "all"),
                    q2 = q("q2", ""),
                    q3 = q("q3", ""),
                    q4 = q("q4", ""),
                    quality = "all"
                )
                StatsEngine.computeStats(items, q("quality", "exclude_random")).toString()
            }

            method == "GET" && path == "/api/responses" -> {
                val items = db.listResponses(
                    source = q("source", "all"),
                    consent = q("consent", "all"),
                    q2 = q("q2", ""),
                    q3 = q("q3", ""),
                    q4 = q("q4", ""),
                    search = q("search", ""),
                    quality = q("quality", "all")
                )
                val slim = JSONArray()
                for (r in items) {
                    val copy = JSONObject(r.toString())
                    copy.remove("meta")
                    slim.put(copy)
                }
                JSONObject().put("total", items.size).put("items", slim).toString()
            }

            method == "POST" && path == "/api/responses/delete-flagged" -> {
                val mode = q("mode", "random")
                val all = db.listResponses(quality = "all")
                val ids = all.filter { r ->
                    val flg = r.optJSONObject("quality")?.optString("flag", "clean") ?: "clean"
                    if (mode == "all_flagged") flg == "random" || flg == "suspicious" else flg == "random"
                }.map { it.getString("id") }
                JSONObject().put("deleted_count", db.bulkDelete(ids)).put("mode", mode).toString()
            }

            method == "POST" && path == "/api/responses/bulk-delete" -> {
                val req = JSONObject(bodyStr)
                val arr = req.optJSONArray("ids") ?: JSONArray()
                val ids = (0 until arr.length()).map { arr.optString(it) }
                JSONObject().put("deleted_count", db.bulkDelete(ids)).toString()
            }

            method == "GET" && path.startsWith("/api/responses/") -> {
                val id = path.removePrefix("/api/responses/")
                val rec = db.getResponse(id) ?: throw IllegalArgumentException("Kayıt bulunamadı.")
                rec.toString()
            }

            method == "PUT" && path.startsWith("/api/responses/") -> {
                val id = path.removePrefix("/api/responses/")
                val req = JSONObject(bodyStr)
                val batch = if (req.has("batch_name") && !req.isNull("batch_name")) req.getString("batch_name") else null
                val updated = db.updateResponse(id, req.optJSONObject("answers") ?: JSONObject(), batch)
                    ?: throw IllegalArgumentException("Kayıt bulunamadı.")
                updated.toString()
            }

            method == "DELETE" && path.startsWith("/api/responses/") -> {
                val id = path.removePrefix("/api/responses/")
                if (!db.deleteResponse(id)) throw IllegalArgumentException("Kayıt bulunamadı.")
                JSONObject().put("deleted", true).toString()
            }

            else -> throw IllegalArgumentException("Bilinmeyen uç nokta: $method $path")
        }
    }

    fun buildDownload(rawUrl: String): ExportPayload {
        val uri = Uri.parse(if (rawUrl.startsWith("http")) rawUrl else "https://local$rawUrl")
        val path = uri.path ?: "/"
        val q = { key: String, def: String -> uri.getQueryParameter(key) ?: def }

        if (path == "/api/import/google-forms/sample-csv") {
            return ExportPayload("opia_google_forms_ornek.csv", "text/csv", gforms.generateSampleCsvBytes())
        }

        val qMode = q("quality", "exclude_random")
        val allItems = db.listResponses(
            source = q("source", "all"),
            consent = q("consent", "all"),
            q2 = q("q2", ""),
            q3 = q("q3", ""),
            q4 = q("q4", ""),
            quality = "all"
        )
        return when (path) {
            "/api/export/xlsx" -> ExportPayload(
                "opia_anket_istatistikleri.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                SurveyExporter.exportXlsxBytes(allItems, qMode)
            )
            "/api/export/csv" -> {
                val csvItems = db.listResponses(
                    source = q("source", "all"),
                    consent = q("consent", "all"),
                    q2 = q("q2", ""),
                    q3 = q("q3", ""),
                    q4 = q("q4", ""),
                    quality = qMode
                )
                ExportPayload("opia_anket_yanitlari.csv", "text/csv", SurveyExporter.exportCsvBytes(csvItems))
            }
            "/api/export/json" -> ExportPayload(
                "opia_anket_verileri.json",
                "application/json",
                SurveyExporter.exportJsonBytes(allItems, qMode)
            )
            else -> throw IllegalArgumentException("Desteklenmeyen indirme yolu: $path")
        }
    }

    fun commitSingleScanResult(res: JSONObject, sourceType: String, batchName: String): Boolean {
        val ans = res.optJSONObject("answers") ?: JSONObject()
        if (QualityAnalyzer.isConsentDeclined(ans)) return false
        val scanId = res.getString("scan_id")
        val warpedImg = res.optString("warped_image_url", "").ifBlank { "/scans/${scanId}_warped.jpg" }
        val meta = JSONObject()
            .put("alignment", res.optJSONObject("alignment") ?: JSONObject())
            .put("threshold", res.optDouble("threshold", SurveySchema.DEFAULT_THRESHOLD))
            .put("boxes", res.optJSONArray("boxes") ?: JSONArray())
        val src = if (sourceType == "optik_tarama" || sourceType == "optik_fotograf") sourceType else "optik_fotograf"
        val item = JSONObject()
            .put("source", src)
            .put("source_file", res.optString("source_file", ""))
            .put("batch_name", batchName.ifBlank { "Optik Tarama" })
            .put("scan_id", scanId)
            .put("warped_image", warpedImg)
            .put("answers", ans)
            .put("meta", meta)
        val inserted = db.bulkCreate(listOf(item))
        return inserted.isNotEmpty()
    }

    private fun handleOmrScan(bodyStr: String): String {
        val payload = JSONObject(bodyStr)
        val fields = payload.optJSONObject("fields") ?: JSONObject()
        val files = payload.optJSONArray("files") ?: JSONArray()
        if (files.length() == 0) throw IllegalArgumentException("En az bir dosya yükleyin.")

        var srcType = fields.optString("source_type", "optik_fotograf")
        if (srcType != "optik_tarama" && srcType != "optik_fotograf") srcType = "optik_fotograf"
        val thr = (fields.optString("threshold", SurveySchema.DEFAULT_THRESHOLD.toString()).toDoubleOrNull()
            ?: SurveySchema.DEFAULT_THRESHOLD).coerceIn(0.05, 0.50)

        val scans = JSONArray()
        val errors = JSONArray()
        for (i in 0 until files.length()) {
            val f = files.getJSONObject(i)
            val fname = f.optString("name", "yukleme.jpg")
            try {
                val bytes = Base64.decode(f.getString("base64"), Base64.DEFAULT)
                omr.forEachPageFromBytes(fname, bytes) { _, _, label, bgr ->
                    val res = omr.processImageBgr(bgr, label, srcType, thr)
                    db.savePendingScan(res)
                    scans.put(res)
                    true
                }
            } catch (e: Exception) {
                errors.put(JSONObject().put("file", fname).put("error", e.message ?: "Bilinmeyen hata"))
            }
        }
        if (scans.length() == 0 && errors.length() > 0) {
            throw IllegalArgumentException("Dosya okunamadı: ${errors.getJSONObject(0).optString("error")}")
        }
        return JSONObject().put("scans", scans).put("errors", errors).toString()
    }

    private fun handleRescan(scanId: String, bodyStr: String): String {
        val origFile = File(omr.scansDir, "${scanId}_orig.jpg")
        if (!origFile.exists()) throw IllegalArgumentException("Orijinal tarama görseli bulunamadı.")
        val req = JSONObject(bodyStr)
        val rot = req.optInt("rotation_deg", 0)
        val thr = req.optDouble("threshold", SurveySchema.DEFAULT_THRESHOLD).coerceIn(0.05, 0.50)
        var manualPts: Array<Point>? = null
        val mc = req.optJSONArray("manual_corners")
        if (mc != null && mc.length() == 4) {
            manualPts = Array(4) { i ->
                val p = mc.getJSONArray(i)
                Point(p.getDouble(0), p.getDouble(1))
            }
        }
        val bgr = Imgcodecs.imread(origFile.absolutePath)
        if (bgr.empty()) throw IllegalArgumentException("Görsel yüklenemedi.")
        val prev = db.getPendingScan(scanId)
        val res = try {
            omr.processImageBgr(
                imgBgr = bgr,
                sourceFile = prev?.optString("source_file", "$scanId.jpg") ?: "$scanId.jpg",
                sourceType = prev?.optString("source_type", "optik_fotograf") ?: "optik_fotograf",
                threshold = thr,
                rotationDeg = rot,
                manualCorners = manualPts,
                existingScanId = scanId
            )
        } finally {
            bgr.release()
        }
        db.savePendingScan(res)
        return res.toString()
    }

    private fun handleOmrCommit(bodyStr: String): String {
        val req = JSONObject(bodyStr)
        val items = req.optJSONArray("items") ?: JSONArray()
        if (items.length() == 0) throw IllegalArgumentException("Kaydedilecek form bulunamadı.")
        val toInsert = mutableListOf<JSONObject>()
        var rejectedDeclined = 0
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val ans = it.optJSONObject("answers") ?: JSONObject()
            if (QualityAnalyzer.isConsentDeclined(ans)) {
                rejectedDeclined++
                continue
            }
            val scanId = it.getString("scan_id")
            val pending = db.getPendingScan(scanId)
            val warpedImg = pending?.optString("warped_image_url", "")?.ifBlank { null } ?: "/scans/${scanId}_warped.jpg"
            val meta = JSONObject()
            pending?.let { p ->
                meta.put("alignment", p.optJSONObject("alignment") ?: JSONObject())
                meta.put("threshold", p.optDouble("threshold", SurveySchema.DEFAULT_THRESHOLD))
                meta.put("boxes", p.optJSONArray("boxes") ?: JSONArray())
            }
            val src = it.optString("source_type", "optik_fotograf")
            toInsert.add(
                JSONObject()
                    .put("source", if (src == "optik_tarama" || src == "optik_fotograf") src else "optik_fotograf")
                    .put("source_file", it.optString("source_file", "").ifBlank { pending?.optString("source_file", "") ?: "" })
                    .put("batch_name", it.optString("batch_name", "").ifBlank { "Optik Tarama" })
                    .put("scan_id", scanId)
                    .put("warped_image", warpedImg)
                    .put("answers", ans)
                    .put("meta", meta)
            )
        }
        val inserted = if (toInsert.isNotEmpty()) db.bulkCreate(toInsert) else emptyList()
        return JSONObject()
            .put("inserted_count", inserted.size)
            .put("rejected_declined_count", rejectedDeclined)
            .put("responses", JSONArray(inserted))
            .toString()
    }

    private fun handleGFormsPreview(bodyStr: String): String {
        val payload = JSONObject(bodyStr)
        val files = payload.optJSONArray("files") ?: JSONArray()
        if (files.length() == 0) throw IllegalArgumentException("Dosya seçilmedi.")
        val f = files.getJSONObject(0)
        val fname = f.optString("name", "forms.csv")
        val bytes = Base64.decode(f.getString("base64"), Base64.DEFAULT)
        return gforms.preview(fname, bytes).toString()
    }
}
