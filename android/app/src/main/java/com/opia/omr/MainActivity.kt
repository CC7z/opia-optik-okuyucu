package com.opia.omr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var db: SurveyDb
    private lateinit var omr: OmrEngine
    private lateinit var router: ApiRouter
    private val executor = Executors.newFixedThreadPool(2)
    private val scanExecutor = Executors.newSingleThreadExecutor()

    private val scanInProgress = AtomicBoolean(false)
    private val scanCancelled = AtomicBoolean(false)

    // Pending WebView <input type="file"> fallback state (used for Google Forms CSV/XLSX/ZIP)
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingCameraUri: Uri? = null
    private var pendingCaptureMode = false

    // Pending Native Zero-Base64 OMR scan parameters
    private data class NativeScanRequest(
        val sourceType: String,
        val threshold: Double,
        val autoCommitClean: Boolean,
        val batchName: String
    )

    private var pendingNativeScan: NativeScanRequest? = null
    private var pendingNativeCameraUri: Uri? = null
    private var pendingNativeCameraMode = false

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted && pendingNativeCameraMode) {
                pendingNativeCameraMode = false
                launchNativeCameraScan()
                return@registerForActivityResult
            }
            if (pendingNativeCameraMode) {
                pendingNativeCameraMode = false
                pendingNativeScan = null
                if (!granted) Toast.makeText(this, "Kamera izni gerekli.", Toast.LENGTH_SHORT).show()
                emitScanEvent(JSONObject().put("type", "cancelled"))
                return@registerForActivityResult
            }
            if (granted && pendingCaptureMode) {
                launchCameraIntent()
            } else {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = null
                if (!granted) Toast.makeText(this, "Kamera izni gerekli.", Toast.LENGTH_SHORT).show()
            }
            pendingCaptureMode = false
        }

    private val fileChooserLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val cb = filePathCallback ?: return@registerForActivityResult
            filePathCallback = null
            if (result.resultCode != RESULT_OK) {
                cb.onReceiveValue(null)
                pendingCameraUri = null
                return@registerForActivityResult
            }
            val data = result.data
            val uris = mutableListOf<Uri>()
            val camUri = pendingCameraUri
            pendingCameraUri = null

            when {
                data?.clipData != null -> {
                    val clip = data.clipData!!
                    for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
                }
                data?.data != null -> uris.add(data.data!!)
                camUri != null -> uris.add(camUri)
            }
            cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        }

    private val nativeScanPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val req = pendingNativeScan
            pendingNativeScan = null
            val camUri = pendingNativeCameraUri
            pendingNativeCameraUri = null
            if (req == null || result.resultCode != RESULT_OK) {
                emitScanEvent(JSONObject().put("type", "cancelled"))
                return@registerForActivityResult
            }
            val data = result.data
            val uris = mutableListOf<Uri>()
            when {
                data?.clipData != null -> {
                    val clip = data.clipData!!
                    for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
                }
                data?.data != null -> uris.add(data.data!!)
                camUri != null -> uris.add(camUri)
            }
            if (uris.isEmpty()) {
                emitScanEvent(JSONObject().put("type", "cancelled"))
                return@registerForActivityResult
            }
            startStreamingUriScan(uris, req)
        }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!OpenCVLoader.initLocal()) {
            Log.e("OpiaOMR", "OpenCV yerel kütüphanesi yüklenemedi!")
            Toast.makeText(this, "OpenCV başlatılamadı.", Toast.LENGTH_LONG).show()
        }

        db = SurveyDb(applicationContext)
        omr = OmrEngine(applicationContext)
        val gforms = GoogleFormsImporter(db)
        router = ApiRouter(db, omr, gforms)

        val rootAssetLoader = WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/scans/", WebViewAssetLoader.InternalStoragePathHandler(this, omr.scansDir))
            .addPathHandler("/") { path ->
                val clean = path.trimStart('/').ifEmpty { "index.html" }
                if (clean == "favicon.ico") {
                    return@addPathHandler WebResourceResponse(
                        "image/x-icon", "UTF-8", 204, "No Content", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0))
                    )
                }
                val assetPath = "www/$clean"
                try {
                    val stream = assets.open(assetPath)
                    val mime = when {
                        clean.endsWith(".html") -> "text/html"
                        clean.endsWith(".css") -> "text/css"
                        clean.endsWith(".js") -> "application/javascript"
                        clean.endsWith(".json") -> "application/json"
                        clean.endsWith(".svg") -> "image/svg+xml"
                        clean.endsWith(".png") -> "image/png"
                        clean.endsWith(".jpg") || clean.endsWith(".jpeg") -> "image/jpeg"
                        else -> "application/octet-stream"
                    }
                    WebResourceResponse(mime, "UTF-8", stream)
                } catch (_: Exception) {
                    null
                }
            }
            .build()

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return rootAssetLoader.shouldInterceptRequest(request.url)
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback

                if (params.isCaptureEnabled) {
                    if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                        == PackageManager.PERMISSION_GRANTED
                    ) {
                        launchCameraIntent()
                    } else {
                        pendingCaptureMode = true
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                    return true
                }

                val accept = params.acceptTypes.filter { !it.isNullOrBlank() }
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    }
                    if (accept.isNotEmpty()) {
                        val mimes = accept.mapNotNull { extOrMimeToMime(it) }.distinct().toTypedArray()
                        if (mimes.isNotEmpty()) putExtra(Intent.EXTRA_MIME_TYPES, mimes)
                    }
                }
                pendingCameraUri = null
                fileChooserLauncher.launch(Intent.createChooser(intent, "Dosya Seç"))
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/index.html")
    }

    private fun extOrMimeToMime(token: String): String? = when (token.lowercase().trim()) {
        ".jpg", ".jpeg", "image/jpeg" -> "image/jpeg"
        ".png", "image/png" -> "image/png"
        ".webp", "image/webp" -> "image/webp"
        ".bmp", "image/bmp" -> "image/bmp"
        ".tif", ".tiff", "image/tiff" -> "image/tiff"
        ".pdf", "application/pdf" -> "application/pdf"
        ".csv", "text/csv" -> "text/csv"
        ".tsv", "text/tab-separated-values" -> "text/tab-separated-values"
        ".xlsx", ".xlsm" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        ".zip", "application/zip" -> "application/zip"
        else -> if (token.contains('/')) token else null
    }

    private fun resolveDisplayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        } catch (_: Exception) {
        }
        val seg = uri.lastPathSegment ?: "yukleme"
        return seg.substringAfterLast('/')
    }

    private fun emitScanEvent(payload: JSONObject) {
        val safe = JSONObject.quote(payload.toString())
        runOnUiThread {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    "window.__opiaScanEvent && window.__opiaScanEvent(JSON.parse($safe));",
                    null
                )
            }
        }
    }

    private fun launchCameraIntent() {
        try {
            val camDir = File(cacheDir, "camera").apply { mkdirs() }
            val photoFile = File.createTempFile("opia_cam_", ".jpg", camDir)
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", photoFile)
            pendingCameraUri = uri
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            fileChooserLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Kamera açılamadı: ${e.message}", Toast.LENGTH_SHORT).show()
            filePathCallback?.onReceiveValue(null)
            filePathCallback = null
        }
    }

    private fun launchNativeCameraScan() {
        try {
            val camDir = File(cacheDir, "camera").apply { mkdirs() }
            val photoFile = File.createTempFile("opia_cam_", ".jpg", camDir)
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", photoFile)
            pendingNativeCameraUri = uri
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            nativeScanPickerLauncher.launch(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Kamera açılamadı: ${e.message}", Toast.LENGTH_SHORT).show()
            pendingNativeScan = null
            emitScanEvent(JSONObject().put("type", "cancelled"))
        }
    }

    private fun startStreamingUriScan(uris: List<Uri>, req: NativeScanRequest) {
        if (!scanInProgress.compareAndSet(false, true)) {
            emitScanEvent(JSONObject().put("type", "error").put("file", "").put("error", "Zaten devam eden bir tarama var."))
            return
        }
        scanCancelled.set(false)
        runOnUiThread { window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
        val srcType = if (req.sourceType == "optik_tarama" || req.sourceType == "optik_fotograf") req.sourceType else "optik_fotograf"
        val thr = req.threshold.coerceIn(0.05, 0.50)

        emitScanEvent(
            JSONObject()
                .put("type", "start")
                .put("total_files", uris.size)
                .put("auto_commit_clean", req.autoCommitClean)
        )

        scanExecutor.execute {
            var processedPages = 0
            var queuedPages = 0
            var autoSavedPages = 0
            var autoDeclinedPages = 0
            val errors = JSONArray()

            try {
                for ((fileIdx, uri) in uris.withIndex()) {
                    if (scanCancelled.get()) break
                    val fname = resolveDisplayName(uri)
                    val mime = try { contentResolver.getType(uri) } catch (_: Exception) { null }
                    emitScanEvent(
                        JSONObject()
                            .put("type", "progress")
                            .put("file", fname)
                            .put("file_idx", fileIdx + 1)
                            .put("total_files", uris.size)
                            .put("page", 0)
                            .put("total_pages", 0)
                            .put("processed_pages", processedPages)
                            .put("queued_pages", queuedPages)
                            .put("auto_saved", autoSavedPages)
                            .put("auto_declined", autoDeclinedPages)
                    )
                    try {
                        omr.forEachPageFromUri(uri, fname, mime) { pageIdx1, totalPages, label, bgr ->
                            if (scanCancelled.get()) return@forEachPageFromUri false

                            emitScanEvent(
                                JSONObject()
                                    .put("type", "progress")
                                    .put("file", fname)
                                    .put("file_idx", fileIdx + 1)
                                    .put("total_files", uris.size)
                                    .put("page", pageIdx1)
                                    .put("total_pages", totalPages)
                                    .put("processed_pages", processedPages)
                                    .put("queued_pages", queuedPages)
                                    .put("auto_saved", autoSavedPages)
                                    .put("auto_declined", autoDeclinedPages)
                            )

                            val res = omr.processImageBgr(bgr, label, srcType, thr)
                            processedPages++
                            val summary = res.optJSONObject("summary")
                            val declined = summary?.optBoolean("consent_declined", false) == true
                            val needsReview = summary?.optBoolean("needs_review", true) == true
                            val scanId = res.getString("scan_id")

                            val bulkAuto = req.autoCommitClean && totalPages > 1
                            if (declined && bulkAuto) {
                                // Auto-discard non-consenting sheet in bulk mode & free storage immediately
                                autoDeclinedPages++
                                omr.cleanupScanFiles(scanId, deleteWarped = true)
                            } else if (bulkAuto && !needsReview) {
                                if (router.commitSingleScanResult(res, srcType, req.batchName)) {
                                    autoSavedPages++
                                    // Free large raw _orig.jpg while keeping _warped.jpg for Records tab
                                    omr.cleanupScanFiles(scanId, deleteWarped = false)
                                } else {
                                    autoDeclinedPages++
                                    omr.cleanupScanFiles(scanId, deleteWarped = true)
                                }
                            } else {
                                db.savePendingScan(res)
                                queuedPages++
                                emitScanEvent(
                                    JSONObject()
                                        .put("type", "page_ready")
                                        .put("scan", res)
                                        .put("processed_pages", processedPages)
                                        .put("queued_pages", queuedPages)
                                        .put("auto_saved", autoSavedPages)
                                        .put("auto_declined", autoDeclinedPages)
                                )
                            }

                            !scanCancelled.get()
                        }
                    } catch (e: Exception) {
                        val errObj = JSONObject().put("file", fname).put("error", e.message ?: "Okuma hatası")
                        errors.put(errObj)
                        emitScanEvent(JSONObject().put("type", "error").put("file", fname).put("error", e.message ?: "Okuma hatası"))
                    }
                }
            } finally {
                val wasCancelled = scanCancelled.get()
                scanInProgress.set(false)
                scanCancelled.set(false)
                runOnUiThread { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
                emitScanEvent(
                    JSONObject()
                        .put("type", "done")
                        .put("cancelled", wasCancelled)
                        .put("processed_pages", processedPages)
                        .put("queued_pages", queuedPages)
                        .put("auto_saved", autoSavedPages)
                        .put("auto_declined", autoDeclinedPages)
                        .put("errors", errors)
                )
            }
        }
    }

    private inner class AndroidBridge {
        @JavascriptInterface
        fun pickAndScanNative(sourceType: String, threshold: Double, autoCommitClean: Boolean, batchName: String) {
            runOnUiThread {
                if (scanInProgress.get()) {
                    Toast.makeText(this@MainActivity, "Devam eden tarama tamamlanmadan yeni tarama başlatılamaz.", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                pendingNativeScan = NativeScanRequest(sourceType, threshold, autoCommitClean, batchName)
                pendingNativeCameraUri = null
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    putExtra(
                        Intent.EXTRA_MIME_TYPES,
                        arrayOf("application/pdf", "image/jpeg", "image/png", "image/webp", "image/tiff", "image/bmp", "image/*")
                    )
                }
                nativeScanPickerLauncher.launch(Intent.createChooser(intent, "Optik Form veya PDF Seç"))
            }
        }

        @JavascriptInterface
        fun captureAndScanNative(sourceType: String, threshold: Double, autoCommitClean: Boolean, batchName: String) {
            runOnUiThread {
                if (scanInProgress.get()) {
                    Toast.makeText(this@MainActivity, "Devam eden tarama tamamlanmadan yeni tarama başlatılamaz.", Toast.LENGTH_SHORT).show()
                    return@runOnUiThread
                }
                pendingNativeScan = NativeScanRequest(sourceType, threshold, autoCommitClean, batchName)
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    launchNativeCameraScan()
                } else {
                    pendingNativeCameraMode = true
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }

        @JavascriptInterface
        fun cancelActiveScan() {
            scanCancelled.set(true)
        }

        @JavascriptInterface
        fun invoke(reqId: String, method: String, url: String, body: String) {
            executor.execute {
                try {
                    val resultJson = router.dispatch(method, url, body)
                    val safeReq = JSONObject.quote(reqId)
                    val safePayload = JSONObject.quote(resultJson)
                    runOnUiThread {
                        webView.evaluateJavascript("window.__opiaResolve($safeReq, true, $safePayload);", null)
                    }
                } catch (e: Exception) {
                    val errJson = JSONObject().put("detail", e.message ?: "Sunucu hatası").toString()
                    val safeReq = JSONObject.quote(reqId)
                    val safePayload = JSONObject.quote(errJson)
                    runOnUiThread {
                        webView.evaluateJavascript("window.__opiaResolve($safeReq, false, $safePayload);", null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun download(url: String, fallbackName: String) {
            executor.execute {
                try {
                    val export = router.buildDownload(url)
                    val dir = File(cacheDir, "exports").apply { mkdirs() }
                    val fname = export.filename.ifBlank { fallbackName.ifBlank { "opia_export.bin" } }
                    val outFile = File(dir, fname)
                    FileOutputStream(outFile).use { it.write(export.bytes) }
                    val uri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", outFile)
                    runOnUiThread {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = export.mimeType
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, fname)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(share, "$fname paylaş veya kaydet"))
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Dışa aktarma hatası: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun downloadBase64(base64Data: String, filename: String, mimeType: String) {
            executor.execute {
                try {
                    val bytes = android.util.Base64.decode(base64Data, android.util.Base64.DEFAULT)
                    val dir = File(cacheDir, "exports").apply { mkdirs() }
                    val fname = filename.ifBlank { "opia_grafik.png" }
                    val outFile = File(dir, fname)
                    FileOutputStream(outFile).use { it.write(bytes) }
                    val uri = FileProvider.getUriForFile(this@MainActivity, "${packageName}.fileprovider", outFile)
                    runOnUiThread {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = mimeType.ifBlank { "image/png" }
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, fname)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(share, "$fname paylaş veya kaydet"))
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Grafik kaydetme hatası: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        scanCancelled.set(true)
        scanExecutor.shutdownNow()
        executor.shutdownNow()
        db.close()
        super.onDestroy()
    }
}
