package com.opia.omr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.DMatch
import org.opencv.core.KeyPoint
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfInt
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.MatOfPoint
import org.opencv.core.MatOfPoint2f
import org.opencv.core.Point
import org.opencv.core.Rect
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class CheckboxTpl(
    val id: String,
    val questionId: String,
    val section: Int,
    val optionIndex: Int,
    val optionValue: Any,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val cellRect: IntArray
)

data class TableTpl(
    val rect: IntArray,
    val hLines: IntArray,
    val vLines: IntArray,
    val itemRowIndices: IntArray
)

data class TemplateData(
    val canonicalW: Int,
    val canonicalH: Int,
    val table1: TableTpl,
    val table2: TableTpl,
    val table3: TableTpl,
    val checkboxes: List<CheckboxTpl>
)

data class LocalizedBox(
    val tpl: CheckboxTpl,
    var lx: Int,
    var ly: Int,
    val lw: Int,
    val lh: Int,
    val lcell: IntArray,
    val snapped: Boolean = false
)

data class AlignResult(
    val warpedBgr: Mat,
    val meta: JSONObject
)

class OmrEngine(private val context: Context) {

    val scansDir: File = File(context.filesDir, "scans").apply { mkdirs() }

    private var templateCache: TemplateData? = null
    private var refGrayCache: Mat? = null
    private var refKpArray: Array<KeyPoint>? = null
    private var refDesCache: Mat? = null
    private var hollowTpl14: Mat? = null

    private fun parseIntArray(arr: JSONArray): IntArray = IntArray(arr.length()) { arr.getInt(it) }

    @Synchronized
    fun loadTemplate(): TemplateData {
        templateCache?.let { return it }
        val jsonStr = context.assets.open("omr/template_data.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        val root = JSONObject(jsonStr)
        val cw = root.getInt("canonical_w")
        val ch = root.getInt("canonical_h")
        val tables = root.getJSONObject("tables")

        val t1Obj = tables.getJSONObject("table1")
        val t1 = TableTpl(
            parseIntArray(t1Obj.getJSONArray("rect")),
            parseIntArray(t1Obj.getJSONArray("h_lines")),
            parseIntArray(t1Obj.getJSONArray("v_lines")),
            IntArray(0)
        )
        val t2Obj = tables.getJSONObject("table2")
        val t2 = TableTpl(
            parseIntArray(t2Obj.getJSONArray("rect")),
            parseIntArray(t2Obj.getJSONArray("h_lines")),
            parseIntArray(t2Obj.getJSONArray("likert_v_lines")),
            parseIntArray(t2Obj.getJSONArray("item_row_indices"))
        )
        val t3Obj = tables.getJSONObject("table3")
        val t3 = TableTpl(
            parseIntArray(t3Obj.getJSONArray("rect")),
            parseIntArray(t3Obj.getJSONArray("h_lines")),
            parseIntArray(t3Obj.getJSONArray("likert_v_lines")),
            parseIntArray(t3Obj.getJSONArray("item_row_indices"))
        )

        val cbArr = root.getJSONArray("checkboxes")
        val boxes = ArrayList<CheckboxTpl>(cbArr.length())
        for (i in 0 until cbArr.length()) {
            val b = cbArr.getJSONObject(i)
            val optVal: Any = b.get("option_value")
            boxes.add(
                CheckboxTpl(
                    id = b.getString("id"),
                    questionId = b.getString("question_id"),
                    section = b.getInt("section"),
                    optionIndex = b.getInt("option_index"),
                    optionValue = optVal,
                    x = b.getInt("x"),
                    y = b.getInt("y"),
                    w = b.getInt("w"),
                    h = b.getInt("h"),
                    cellRect = parseIntArray(b.getJSONArray("cell_rect"))
                )
            )
        }
        return TemplateData(cw, ch, t1, t2, t3, boxes).also { templateCache = it }
    }

    @Synchronized
    private fun ensureRefFeatures() {
        if (refDesCache != null && refKpArray != null && refGrayCache != null) return
        val bytes = context.assets.open("omr/reference_canonical.jpg").use { it.readBytes() }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("Referans şablon görseli yüklenemedi.")
        val rgba = Mat()
        Utils.bitmapToMat(bmp, rgba)
        bmp.recycle()
        val gray = Mat()
        Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
        rgba.release()

        val clahe = Imgproc.createCLAHE(2.0, Size(8.0, 8.0))
        val eq = Mat()
        clahe.apply(gray, eq)

        val mask = Mat.zeros(eq.size(), CvType.CV_8UC1)
        Imgproc.rectangle(mask, Point(35.0, 140.0), Point(1365.0, 1895.0), Scalar(255.0), -1)

        val sift = SIFT.create(5000)
        val kpMat = MatOfKeyPoint()
        val des = Mat()
        sift.detectAndCompute(eq, mask, kpMat, des)
        mask.release()
        eq.release()

        refGrayCache = gray
        refKpArray = kpMat.toArray()
        refDesCache = des
        kpMat.release()
    }

    @Synchronized
    private fun getHollowTpl14(): Mat {
        hollowTpl14?.let { return it }
        val m = Mat(16, 16, CvType.CV_8UC1, Scalar(255.0))
        Imgproc.rectangle(m, Point(1.0, 1.0), Point(14.0, 14.0), Scalar(45.0), 2)
        hollowTpl14 = m
        return m
    }

    private fun renderPdfRenderer(
        renderer: PdfRenderer,
        filename: String,
        onPage: (pageIdx1: Int, totalPages: Int, label: String, bgr: Mat) -> Boolean
    ) {
        val count = renderer.pageCount
        for (i in 0 until count) {
            var bgr: Mat? = null
            val label = if (count > 1) "$filename (Sayfa ${i + 1}/$count)" else filename
            try {
                renderer.openPage(i).use { page ->
                    val pw = page.width.coerceAtLeast(1)
                    val ph = page.height.coerceAtLeast(1)
                    var targetW = 1654
                    var scale = targetW.toFloat() / pw
                    var targetH = (ph * scale).roundToInt().coerceAtLeast(100)
                    if (targetH > 2450) {
                        scale = 2450f / ph
                        targetH = 2450
                        targetW = (pw * scale).roundToInt().coerceAtLeast(100)
                    }
                    val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val rgba = Mat()
                    Utils.bitmapToMat(bmp, rgba)
                    bmp.recycle()
                    val matBgr = Mat()
                    Imgproc.cvtColor(rgba, matBgr, Imgproc.COLOR_RGBA2BGR)
                    rgba.release()
                    bgr = matBgr
                }
                val keepGoing = onPage(i + 1, count, label, bgr!!)
                if (!keepGoing) break
            } finally {
                bgr?.release()
            }
        }
    }

    private fun renderPdfFromPfd(
        pfd: ParcelFileDescriptor,
        filename: String,
        onPage: (pageIdx1: Int, totalPages: Int, label: String, bgr: Mat) -> Boolean
    ) {
        PdfRenderer(pfd).use { renderer ->
            renderPdfRenderer(renderer, filename, onPage)
        }
    }

    private fun decodeImageFromUri(uri: android.net.Uri, filename: String): Mat {
        val resolver = context.contentResolver
        val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, optsBounds)
        } ?: throw IllegalArgumentException("Dosya açılamadı: $filename")

        var sample = 1
        while (max(optsBounds.outWidth / sample, optsBounds.outHeight / sample) > 2800) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = resolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, opts)
        } ?: throw IllegalArgumentException("Görsel çözümlenemedi: $filename")

        val orient = try {
            resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matRot = Matrix()
        when (orient) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matRot.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matRot.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matRot.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matRot.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matRot.postScale(1f, -1f)
        }
        if (!matRot.isIdentity) {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matRot, true)
            bmp.recycle()
            bmp = rotated
        }
        val rgba = Mat()
        Utils.bitmapToMat(bmp, rgba)
        bmp.recycle()
        val bgr = Mat()
        Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
        rgba.release()
        return bgr
    }

    /**
     * Stream pages one-by-one directly from a ContentResolver Uri (PDF or image)
     * with bounded RAM (~40 MB) even for 500 MB+ multi-hundred-page PDFs.
     * The Mat passed to [onPage] is released immediately after [onPage] returns.
     */
    fun forEachPageFromUri(
        uri: android.net.Uri,
        filename: String,
        mimeType: String? = null,
        onPage: (pageIdx1: Int, totalPages: Int, label: String, bgr: Mat) -> Boolean
    ) {
        val lower = filename.lowercase()
        val isPdf = lower.endsWith(".pdf") || mimeType?.lowercase()?.contains("pdf") == true
        if (isPdf) {
            var directPfd: ParcelFileDescriptor? = null
            var directRenderer: PdfRenderer? = null
            try {
                directPfd = context.contentResolver.openFileDescriptor(uri, "r")
                if (directPfd != null) {
                    directRenderer = PdfRenderer(directPfd)
                }
            } catch (_: Exception) {
                try { directRenderer?.close() } catch (_: Exception) {}
                directRenderer = null
                try { directPfd?.close() } catch (_: Exception) {}
                directPfd = null
            }

            if (directRenderer != null && directPfd != null) {
                try {
                    renderPdfRenderer(directRenderer, filename, onPage)
                } finally {
                    try { directRenderer.close() } catch (_: Exception) {}
                    try { directPfd.close() } catch (_: Exception) {}
                }
                return
            }

            // Non-seekable SAF pipe (e.g. cloud Drive provider) -> stream copy to cache in 64KB chunks
            val tmp = File.createTempFile("opia_stream_", ".pdf", context.cacheDir)
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                        }
                    }
                } ?: throw IllegalArgumentException("PDF okunamadı: $filename")
                ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { tmpPfd ->
                    PdfRenderer(tmpPfd).use { renderer ->
                        renderPdfRenderer(renderer, filename, onPage)
                    }
                }
            } finally {
                tmp.delete()
            }
            return
        }

        val bgr = decodeImageFromUri(uri, filename)
        try {
            onPage(1, 1, filename, bgr)
        } finally {
            bgr.release()
        }
    }

    fun forEachPageFromBytes(
        filename: String,
        data: ByteArray,
        onPage: (pageIdx1: Int, totalPages: Int, label: String, bgr: Mat) -> Boolean
    ) {
        val lower = filename.lowercase()
        if (lower.endsWith(".pdf")) {
            val tmp = File.createTempFile("opia_pdf_", ".pdf", context.cacheDir)
            try {
                FileOutputStream(tmp).use { it.write(data) }
                ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    renderPdfFromPfd(pfd, filename, onPage)
                }
            } finally {
                tmp.delete()
            }
            return
        }

        // Image with EXIF orientation support + memory-safe decode
        val optsBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, optsBounds)
        var sample = 1
        while (max(optsBounds.outWidth / sample, optsBounds.outHeight / sample) > 2800) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        var bmp = BitmapFactory.decodeByteArray(data, 0, data.size, opts)
            ?: throw IllegalArgumentException("Görsel çözümlenemedi: $filename")

        val orient = try {
            ExifInterface(ByteArrayInputStream(data)).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val matRot = Matrix()
        when (orient) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matRot.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matRot.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matRot.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matRot.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matRot.postScale(1f, -1f)
        }
        if (!matRot.isIdentity) {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matRot, true)
            bmp.recycle()
            bmp = rotated
        }

        val rgba = Mat()
        Utils.bitmapToMat(bmp, rgba)
        bmp.recycle()
        val bgr = Mat()
        Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
        rgba.release()
        try {
            onPage(1, 1, filename, bgr)
        } finally {
            bgr.release()
        }
    }

    fun loadPagesFromBytes(filename: String, data: ByteArray): List<Pair<String, Mat>> {
        val pages = mutableListOf<Pair<String, Mat>>()
        forEachPageFromBytes(filename, data) { _, _, label, bgr ->
            pages.add(label to bgr.clone())
            true
        }
        return pages
    }

    fun cleanupScanFiles(scanId: String, deleteWarped: Boolean = false) {
        try { File(scansDir, "${scanId}_orig.jpg").delete() } catch (_: Exception) {}
        if (deleteWarped) {
            try { File(scansDir, "${scanId}_warped.jpg").delete() } catch (_: Exception) {}
        }
    }

    fun loadAssetImageBgr(assetPath: String): Mat {
        val bytes = context.assets.open(assetPath).use { it.readBytes() }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: throw IllegalStateException("Örnek görsel yüklenemedi: $assetPath")
        val rgba = Mat()
        Utils.bitmapToMat(bmp, rgba)
        bmp.recycle()
        val bgr = Mat()
        Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
        rgba.release()
        return bgr
    }

    private fun applyRotation(src: Mat, rotationDeg: Int): Mat {
        val rot = ((rotationDeg % 360) + 360) % 360
        if (rot == 0) return src.clone()
        val dst = Mat()
        when (rot) {
            90 -> Core.rotate(src, dst, Core.ROTATE_90_CLOCKWISE)
            180 -> Core.rotate(src, dst, Core.ROTATE_180)
            270 -> Core.rotate(src, dst, Core.ROTATE_90_COUNTERCLOCKWISE)
            else -> src.copyTo(dst)
        }
        return dst
    }

    private fun orderQuadPoints(pts: Array<Point>): Array<Point> {
        val tl = pts.minByOrNull { it.x + it.y }!!
        val br = pts.maxByOrNull { it.x + it.y }!!
        val tr = pts.minByOrNull { it.y - it.x }!!
        val bl = pts.maxByOrNull { it.y - it.x }!!
        return arrayOf(tl, tr, br, bl)
    }

    private fun isValidHomography(H: Mat, srcW: Int, srcH: Int, dstW: Int, dstH: Int, inlierDst: List<Point>?): Boolean {
        if (H.empty() || H.rows() != 3 || H.cols() != 3) return false
        val det = Core.determinant(H)
        if (!det.isFinite() || abs(det) < 1e-10) return false
        val hInv = Mat()
        val invOk = Core.invert(H, hInv)
        if (invOk == 0.0 || hInv.empty()) {
            hInv.release()
            return false
        }
        val canonCorners = MatOfPoint2f(
            Point(90.0, 420.0), Point(1310.0, 420.0), Point(1310.0, 1808.0), Point(90.0, 1808.0)
        )
        val projMat = MatOfPoint2f()
        Core.perspectiveTransform(canonCorners, projMat, hInv)
        val proj = projMat.toArray()
        canonCorners.release()
        projMat.release()
        hInv.release()

        if (proj.size != 4 || proj.any { !it.x.isFinite() || !it.y.isFinite() }) return false
        val mp = MatOfPoint(*proj.map { Point(it.x, it.y) }.toTypedArray())
        val convex = Imgproc.isContourConvex(mp)
        val area = abs(Imgproc.contourArea(mp))
        mp.release()
        if (!convex) return false
        val imgArea = srcW.toDouble() * srcH.toDouble()
        if (area < 0.08 * imgArea || area > 2.2 * imgArea) return false

        val lens = (0..3).map { i ->
            val a = proj[i]; val b = proj[(i + 1) % 4]
            hypot(b.x - a.x, b.y - a.y)
        }
        val minL = lens.min()
        val maxL = lens.max()
        if (minL < 0.15 * min(srcW, srcH) || maxL / (minL + 1e-6) > 3.5) return false

        if (inlierDst != null && inlierDst.size >= 4) {
            val dx = inlierDst.maxOf { it.x } - inlierDst.minOf { it.x }
            val dy = inlierDst.maxOf { it.y } - inlierDst.minOf { it.y }
            if (dx < dstW * 0.25 || dy < dstH * 0.25) return false
        }
        return true
    }

    private fun projectPoints(pts: List<Point>, H: Mat): Array<Point> {
        val src = MatOfPoint2f(*pts.toTypedArray())
        val dst = MatOfPoint2f()
        Core.perspectiveTransform(src, dst, H)
        val out = dst.toArray()
        src.release()
        dst.release()
        return out
    }

    private fun trySiftAlign(imgBgr: Mat, cw: Int, ch: Int): AlignResult? {
        ensureRefFeatures()
        val kpRef = refKpArray ?: return null
        val desRef = refDesCache ?: return null

        val gray = Mat()
        Imgproc.cvtColor(imgBgr, gray, Imgproc.COLOR_BGR2GRAY)
        val h = gray.rows()
        val w = gray.cols()
        val scale = min(1.0, 1600.0 / max(h, w).toDouble())
        val small = Mat()
        if (scale < 1.0) {
            Imgproc.resize(gray, small, Size((w * scale).roundToInt().toDouble(), (h * scale).roundToInt().toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        } else {
            gray.copyTo(small)
        }
        gray.release()

        val eq = Mat()
        Imgproc.createCLAHE(2.0, Size(8.0, 8.0)).apply(small, eq)
        small.release()

        val sift = SIFT.create(5000)
        val kpMat = MatOfKeyPoint()
        val desSrc = Mat()
        sift.detectAndCompute(eq, Mat(), kpMat, desSrc)
        eq.release()

        if (desSrc.empty() || kpMat.rows() < 15) {
            kpMat.release(); desSrc.release()
            return null
        }

        val matcher = BFMatcher.create(Core.NORM_L2)
        val knn = ArrayList<MatOfDMatch>()
        matcher.knnMatch(desSrc, desRef, knn, 2)
        desSrc.release()
        val kpSrc = kpMat.toArray()
        kpMat.release()

        val good = ArrayList<DMatch>()
        val relaxed = ArrayList<DMatch>()
        for (pair in knn) {
            val arr = pair.toArray()
            if (arr.size == 2) {
                if (arr[0].distance < 0.72f * arr[1].distance) good.add(arr[0])
                if (arr[0].distance < 0.78f * arr[1].distance) relaxed.add(arr[0])
            }
            pair.release()
        }
        val activeMatches = if (good.size >= 20) good else relaxed
        if (activeMatches.size < 20) return null

        val ptsSrcAll = activeMatches.map { Point(kpSrc[it.queryIdx].pt.x / scale, kpSrc[it.queryIdx].pt.y / scale) }
        val ptsDstAll = activeMatches.map { kpRef[it.trainIdx].pt }

        val srcM = MatOfPoint2f(*ptsSrcAll.toTypedArray())
        val dstM = MatOfPoint2f(*ptsDstAll.toTypedArray())
        val mask = Mat()
        val hMethod = Calib3d.USAC_MAGSAC
        val hGlob = Calib3d.findHomography(srcM, dstM, hMethod, 4.5, mask, 4000, 0.999)
        srcM.release(); dstM.release()

        if (hGlob.empty() || mask.empty()) {
            hGlob.release(); mask.release()
            return null
        }

        val maskBytes = ByteArray(mask.rows())
        mask.get(0, 0, maskBytes)
        mask.release()

        val inlierDst = ArrayList<Point>()
        for (i in maskBytes.indices) {
            if (maskBytes[i].toInt() != 0) inlierDst.add(ptsDstAll[i])
        }
        val inliers = inlierDst.size
        if (inliers < 20 || !isValidHomography(hGlob, w, h, cw, ch, inlierDst)) {
            hGlob.release()
            return null
        }

        val warped = Mat()
        Imgproc.warpPerspective(
            imgBgr, warped, hGlob, Size(cw.toDouble(), ch.toDouble()),
            Imgproc.INTER_CUBIC, Core.BORDER_CONSTANT, Scalar(255.0, 255.0, 255.0)
        )

        // Band 1 local SIFT homography (y ∈ [120, 690]) stitched seamlessly at y=665..685
        var band1Applied = false
        val projAll = projectPoints(ptsSrcAll, hGlob)
        val pSrc1 = ArrayList<Point>()
        val pDst1 = ArrayList<Point>()
        for (i in ptsSrcAll.indices) {
            val d = hypot(projAll[i].x - ptsDstAll[i].x, projAll[i].y - ptsDstAll[i].y)
            if (d < 40.0 && ptsDstAll[i].y in 120.0..690.0) {
                pSrc1.add(ptsSrcAll[i])
                pDst1.add(ptsDstAll[i])
            }
        }
        if (pSrc1.size >= 15) {
            val s1 = MatOfPoint2f(*pSrc1.toTypedArray())
            val d1 = MatOfPoint2f(*pDst1.toTypedArray())
            val m1 = Mat()
            val h1 = Calib3d.findHomography(s1, d1, hMethod, 3.0, m1, 3000, 0.999)
            s1.release(); d1.release()
            if (!h1.empty() && !m1.empty()) {
                val mb = ByteArray(m1.rows())
                m1.get(0, 0, mb)
                val inl1 = pDst1.filterIndexed { i, _ -> mb[i].toInt() != 0 }
                val b1SpanOk = inl1.size >= 12 &&
                    (inl1.maxOf { it.x } - inl1.minOf { it.x }) >= cw * 0.25 &&
                    (inl1.maxOf { it.y } - inl1.minOf { it.y }) >= 140.0
                if (b1SpanOk && isValidHomography(h1, w, h, cw, ch, null)) {
                    val w1 = Mat()
                    Imgproc.warpPerspective(
                        imgBgr, w1, h1, Size(cw.toDouble(), ch.toDouble()),
                        Imgproc.INTER_CUBIC, Core.BORDER_CONSTANT, Scalar(255.0, 255.0, 255.0)
                    )
                    w1.submat(0, 665, 0, cw).copyTo(warped.submat(0, 665, 0, cw))
                    // Smooth vertical seam blend 665..685
                    for (y in 665 until 685) {
                        val a = 1.0 - (y - 665).toDouble() / 20.0
                        val rowA = w1.row(y)
                        val rowB = warped.row(y)
                        Core.addWeighted(rowA, a, rowB, 1.0 - a, 0.0, rowB)
                        rowA.release(); rowB.release()
                    }
                    w1.release()
                    band1Applied = true
                }
            }
            h1.release(); m1.release()
        }

        val ratio = inliers.toDouble() / max(1, activeMatches.size)
        val quality = (min(99.9, 100.0 * min(1.0, (inliers / 160.0) * 0.65 + ratio * 0.35)) * 10.0).roundToInt() / 10.0

        val hInv = Mat()
        Core.invert(hGlob, hInv)
        hGlob.release()
        val formQuad = projectPoints(
            listOf(Point(90.0, 420.0), Point(1310.0, 420.0), Point(1310.0, 1808.0), Point(90.0, 1808.0)),
            hInv
        )
        val pageQuad = projectPoints(
            listOf(Point(0.0, 0.0), Point(cw.toDouble(), 0.0), Point(cw.toDouble(), ch.toDouble()), Point(0.0, ch.toDouble())),
            hInv
        )
        hInv.release()

        val warnings = JSONArray()
        if (inliers < 45) warnings.put("Düşük özellik eşleşme sayısı — lütfen hizalamayı ve kutucukları kontrol edin.")

        val meta = JSONObject()
            .put("method", if (band1Applied) "sift_band1" else "sift_homography")
            .put("inliers", inliers)
            .put("good_matches", activeMatches.size)
            .put("inlier_ratio", (ratio * 1000.0).roundToInt() / 1000.0)
            .put("quality_pct", quality)
            .put("detected_corners", pointsToJson(formQuad))
            .put("page_corners", pointsToJson(pageQuad))
            .put("warnings", warnings)
        return AlignResult(warped, meta)
    }

    private fun pointsToJson(pts: Array<Point>): JSONArray {
        val arr = JSONArray()
        for (p in pts) {
            arr.put(JSONArray().put((p.x * 10.0).roundToInt() / 10.0).put((p.y * 10.0).roundToInt() / 10.0))
        }
        return arr
    }

    private fun tryContourAlign(imgBgr: Mat, cw: Int, ch: Int): AlignResult? {
        ensureRefFeatures()
        val refGray = refGrayCache ?: return null
        val gray = Mat()
        Imgproc.cvtColor(imgBgr, gray, Imgproc.COLOR_BGR2GRAY)
        val h = gray.rows(); val w = gray.cols()
        val blur = Mat()
        Imgproc.GaussianBlur(gray, blur, Size(7.0, 7.0), 0.0)
        gray.release()

        val candidates = mutableListOf<Array<Point>>()
        for (mode in listOf("otsu", "canny")) {
            val mask = Mat()
            if (mode == "otsu") {
                Imgproc.threshold(blur, mask, 0.0, 255.0, Imgproc.THRESH_BINARY + Imgproc.THRESH_OTSU)
                val k = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(15.0, 15.0))
                Imgproc.morphologyEx(mask, mask, Imgproc.MORPH_CLOSE, k)
                k.release()
            } else {
                Imgproc.Canny(blur, mask, 40.0, 130.0)
                val k = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(5.0, 5.0))
                Imgproc.dilate(mask, mask, k)
                k.release()
            }
            val cnts = ArrayList<MatOfPoint>()
            val hier = Mat()
            Imgproc.findContours(mask, cnts, hier, Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE)
            mask.release(); hier.release()
            val sorted = cnts.sortedByDescending { Imgproc.contourArea(it) }.take(4)
            for (c in sorted) {
                if (Imgproc.contourArea(c) >= 0.22 * w * h) {
                    val c2f = MatOfPoint2f(*c.toArray())
                    val peri = Imgproc.arcLength(c2f, true)
                    for (eps in listOf(0.02, 0.03, 0.05)) {
                        val approx = MatOfPoint2f()
                        Imgproc.approxPolyDP(c2f, approx, eps * peri, true)
                        if (approx.rows() == 4) {
                            val mp = MatOfPoint(*approx.toArray())
                            if (Imgproc.isContourConvex(mp)) {
                                candidates.add(orderQuadPoints(approx.toArray()))
                                mp.release(); approx.release()
                                break
                            }
                            mp.release()
                        }
                        approx.release()
                    }
                    c2f.release()
                }
            }
            cnts.forEach { it.release() }
        }
        blur.release()
        if (candidates.isEmpty()) return null

        val refSmall = Mat()
        Imgproc.resize(refGray, refSmall, Size(280.0, 396.0))
        val dstQuad = MatOfPoint2f(Point(0.0, 0.0), Point(cw.toDouble(), 0.0), Point(cw.toDouble(), ch.toDouble()), Point(0.0, ch.toDouble()))

        var bestWarped: Mat? = null
        var bestCorr = -1.0
        var bestQuad: Array<Point>? = null
        for (quad in candidates) {
            val srcQuad = MatOfPoint2f(*quad)
            val H = Imgproc.getPerspectiveTransform(srcQuad, dstQuad)
            srcQuad.release()
            val warped = Mat()
            Imgproc.warpPerspective(imgBgr, warped, H, Size(cw.toDouble(), ch.toDouble()), Imgproc.INTER_CUBIC, Core.BORDER_CONSTANT, Scalar(255.0, 255.0, 255.0))
            H.release()
            for (deg in listOf(0, 180)) {
                val cand = applyRotation(warped, deg)
                val sm = Mat(); val cg = Mat(); val res = Mat()
                Imgproc.resize(cand, sm, Size(280.0, 396.0))
                Imgproc.cvtColor(sm, cg, Imgproc.COLOR_BGR2GRAY)
                Imgproc.matchTemplate(cg, refSmall, res, Imgproc.TM_CCOEFF_NORMED)
                val corr = res.get(0, 0)[0]
                sm.release(); cg.release(); res.release()
                if (corr > bestCorr) {
                    bestCorr = corr
                    bestWarped?.release()
                    bestWarped = cand
                    bestQuad = quad
                } else {
                    cand.release()
                }
            }
            warped.release()
        }
        dstQuad.release(); refSmall.release()

        val bw = bestWarped ?: return null
        if (bestCorr < 0.15) {
            bw.release()
            return null
        }

        val refined = trySiftAlign(bw, cw, ch)
        if (refined != null) {
            bw.release()
            refined.meta.put("method", "contour+sift")
            refined.meta.getJSONArray("warnings").put("Sayfa kenarları üzerinden hizalandı ve ince ayar yapıldı.")
            return refined
        }

        val qPts = pointsToJson(bestQuad!!)
        val meta = JSONObject()
            .put("method", "contour_fallback")
            .put("inliers", 0)
            .put("good_matches", 0)
            .put("inlier_ratio", 0.0)
            .put("quality_pct", max(20.0, min(75.0, (bestCorr * 1000.0).roundToInt() / 10.0)))
            .put("detected_corners", qPts)
            .put("page_corners", qPts)
            .put("warnings", JSONArray().put("Yedek kenar hizalaması kullanıldı. Sonuç kayıksa 'Manuel 4 Köşe Hizala' aracını kullanın."))
        return AlignResult(bw, meta)
    }

    private fun alignToCanonical(imgBgr: Mat, tpl: TemplateData, manualCorners: Array<Point>?): AlignResult {
        val cw = tpl.canonicalW; val ch = tpl.canonicalH
        if (manualCorners != null && manualCorners.size == 4) {
            val ordered = orderQuadPoints(manualCorners)
            val t1r = tpl.table1.rect
            val t3r = tpl.table3.rect
            val srcQ = MatOfPoint2f(*ordered)
            val dstQ = MatOfPoint2f(
                Point(t1r[0].toDouble(), t1r[1].toDouble()),
                Point(t1r[2].toDouble(), t1r[1].toDouble()),
                Point(t3r[2].toDouble(), t3r[3].toDouble()),
                Point(t3r[0].toDouble(), t3r[3].toDouble())
            )
            val H = Imgproc.getPerspectiveTransform(srcQ, dstQ)
            srcQ.release(); dstQ.release()
            val warped = Mat()
            Imgproc.warpPerspective(imgBgr, warped, H, Size(cw.toDouble(), ch.toDouble()), Imgproc.INTER_CUBIC, Core.BORDER_CONSTANT, Scalar(255.0, 255.0, 255.0))
            H.release()
            return AlignResult(
                warped,
                JSONObject()
                    .put("method", "manual_corners")
                    .put("inliers", 0)
                    .put("good_matches", 0)
                    .put("inlier_ratio", 1.0)
                    .put("quality_pct", 85.0)
                    .put("detected_corners", pointsToJson(ordered))
                    .put("warnings", JSONArray())
            )
        }

        trySiftAlign(imgBgr, cw, ch)?.let { return it }
        tryContourAlign(imgBgr, cw, ch)?.let { return it }

        val warped = Mat()
        Imgproc.resize(imgBgr, warped, Size(cw.toDouble(), ch.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
        val w = imgBgr.cols().toDouble(); val h = imgBgr.rows().toDouble()
        return AlignResult(
            warped,
            JSONObject()
                .put("method", "unaligned_fallback")
                .put("inliers", 0)
                .put("good_matches", 0)
                .put("inlier_ratio", 0.0)
                .put("quality_pct", 10.0)
                .put("detected_corners", pointsToJson(arrayOf(Point(0.0, 0.0), Point(w, 0.0), Point(w, h), Point(0.0, h))))
                .put("warnings", JSONArray().put("Form otomatik hizalanamadı. Lütfen 'Döndür' veya 'Manuel 4 Köşe Hizala' aracını kullanın."))
        )
    }

    private fun percentile(buf: FloatArray, pct: Double): Float {
        if (buf.isEmpty()) return 0f
        buf.sort()
        val pos = (pct / 100.0) * (buf.size - 1)
        val lo = pos.toInt()
        val hi = min(buf.size - 1, lo + 1)
        val frac = (pos - lo).toFloat()
        return buf[lo] * (1f - frac) + buf[hi] * frac
    }

    private fun computeLocalInk(gray: Mat, cw: Int, ch: Int): Triple<FloatArray, Double, Double> {
        val sw = max(16, cw / 8)
        val sh = max(16, ch / 8)
        val smallG = Mat()
        Imgproc.resize(gray, smallG, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val smallBytes = ByteArray(sw * sh)
        smallG.get(0, 0, smallBytes)
        smallG.release()

        // 9x9 window 82nd-percentile filter on downsampled image
        val bgSmall = Mat(sh, sw, CvType.CV_32FC1)
        val bgSmallData = FloatArray(sw * sh)
        val winBuf = FloatArray(81)
        for (y in 0 until sh) {
            for (x in 0 until sw) {
                var cnt = 0
                for (dy in -4..4) {
                    val ny = (y + dy).coerceIn(0, sh - 1)
                    val rowOff = ny * sw
                    for (dx in -4..4) {
                        val nx = (x + dx).coerceIn(0, sw - 1)
                        winBuf[cnt++] = (smallBytes[rowOff + nx].toInt() and 0xFF).toFloat()
                    }
                }
                bgSmallData[y * sw + x] = percentile(winBuf, 82.0)
            }
        }
        bgSmall.put(0, 0, bgSmallData)

        val bgFull = Mat()
        Imgproc.resize(bgSmall, bgFull, Size(cw.toDouble(), ch.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        bgSmall.release()

        val bgData = FloatArray(cw * ch)
        bgFull.get(0, 0, bgData)
        bgFull.release()

        val gBytes = ByteArray(cw * ch)
        gray.get(0, 0, gBytes)

        val ink = FloatArray(cw * ch)
        val inkSample = ArrayList<Float>((cw * ch) / 32)
        for (i in 0 until cw * ch) {
            val g = (gBytes[i].toInt() and 0xFF).toFloat()
            val bg = max(bgData[i], 40f)
            val v = ((bg - g) / bg * 255f).coerceIn(0f, 255f)
            ink[i] = v
            if (v > 22f && (i and 15) == 0) inkSample.add(v)
        }
        val p95 = if (inkSample.size > 30) {
            max(65.0, percentile(inkSample.toFloatArray(), 95.0).toDouble())
        } else 120.0
        val darkThr = max(22.0, 0.19 * p95)
        return Triple(ink, p95, darkThr)
    }

    private fun gaussianSmooth1D(src: FloatArray, radius: Int = 2): FloatArray {
        val n = src.size
        val out = FloatArray(n)
        for (i in 0 until n) {
            var s = 0f; var w = 0f
            for (d in -radius..radius) {
                val idx = (i + d).coerceIn(0, n - 1)
                val wt = when (abs(d)) { 0 -> 6f; 1 -> 4f; 2 -> 1f; else -> 0.5f }
                s += src[idx] * wt
                w += wt
            }
            out[i] = s / w
        }
        return out
    }

    private fun verticalHighpassInk(ink: FloatArray, cw: Int, ch: Int): FloatArray {
        // Subtract 13-px vertical box/gaussian average so tall grey section headers (A,B,C,D) vanish
        // while crisp thin 1-3px horizontal rules stay sharp!
        val out = FloatArray(cw * ch)
        val rad = 6
        val colPrefix = FloatArray(ch + 1)
        for (x in 0 until cw) {
            colPrefix[0] = 0f
            for (y in 0 until ch) colPrefix[y + 1] = colPrefix[y] + ink[y * cw + x]
            for (y in 0 until ch) {
                val y0 = max(0, y - rad)
                val y1 = min(ch, y + rad + 1)
                val avg = (colPrefix[y1] - colPrefix[y0]) / (y1 - y0)
                val diff = ink[y * cw + x] - avg
                out[y * cw + x] = if (diff > 0f) diff.coerceAtMost(255f) else 0f
            }
        }
        return out
    }

    private fun snapLine1D(energy: FloatArray, expected: Int, searchWin: Int): Pair<Int, Float> {
        val n = energy.size
        val lo = max(0, expected - searchWin)
        val hi = min(n - 1, expected + searchWin)
        if (hi < lo) return expected to 0f
        var bestIdx = expected
        var bestScore = -1f
        var bestRaw = 0f
        for (i in lo..hi) {
            val raw = energy[i]
            val sc = raw * (1f - 0.10f * (abs(i - expected).toFloat() / max(1, searchWin)))
            if (sc > bestScore) {
                bestScore = sc
                bestRaw = raw
                bestIdx = i
            }
        }
        return if (bestRaw <= 1f) expected to 0f else bestIdx to bestRaw
    }

    private fun rowPercentile(ink: FloatArray, cw: Int, ch: Int, x0: Int, x1: Int, pct: Double): FloatArray {
        val width = (x1 - x0).coerceAtLeast(1)
        val out = FloatArray(ch)
        val buf = FloatArray(width)
        for (y in 0 until ch) {
            val rowOff = y * cw
            for (i in 0 until width) buf[i] = ink[rowOff + x0 + i]
            out[y] = percentile(buf, pct)
        }
        return out
    }

    private data class LikertGridResult(
        val svTop: IntArray,
        val svBot: IntArray,
        val yTopAnchor: Int,
        val yBotAnchor: Int,
        val colRows: Array<IntArray>
    )

    private fun locateLikertGrid(ink: FloatArray, inkHp: FloatArray, tbl: TableTpl, cw: Int, ch: Int): LikertGridResult {
        val ho = tbl.hLines
        val vo = tbl.vLines
        val y0 = max(0, ho.first() - 35)
        val y1 = min(ch, ho.last() + 40)
        val yMid = (y0 + y1) / 2
        val bandH = y1 - y0
        val splitR = max(1, yMid - y0)

        // 1) 3x1 horizontal dilation + 55px vertical opening erases 14px checkboxes while keeping tilted dividers solid
        val bin = Mat(bandH, cw, CvType.CV_8UC1)
        val binBytes = ByteArray(bandH * cw)
        for (y in 0 until bandH) {
            val srcOff = (y0 + y) * cw
            val dstOff = y * cw
            for (x in 0 until cw) {
                if (ink[srcOff + x] > 22f) binBytes[dstOff + x] = (-1).toByte()
            }
        }
        bin.put(0, 0, binBytes)
        val binTol = Mat()
        val hk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 1.0))
        Imgproc.dilate(bin, binTol, hk)
        hk.release()
        val vlRaw = Mat()
        val vk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, 55.0))
        Imgproc.morphologyEx(binTol, vlRaw, Imgproc.MORPH_OPEN, vk)
        binTol.release(); vk.release()
        val vl = Mat()
        Core.bitwise_and(vlRaw, bin, vl)
        vlRaw.release(); bin.release()

        val vlBytes = ByteArray(bandH * cw)
        vl.get(0, 0, vlBytes)
        vl.release()

        val vpAll = FloatArray(cw)
        val vpTop = FloatArray(cw)
        val vpBot = FloatArray(cw)
        for (y in 0 until bandH) {
            val off = y * cw
            val isTop = y < splitR
            for (x in 0 until cw) {
                if ((vlBytes[off + x].toInt() and 0xFF) > 0) {
                    vpAll[x] += 1f
                    if (isTop) vpTop[x] += 1f else vpBot[x] += 1f
                }
            }
        }
        val vpSm = gaussianSmooth1D(vpAll, 3)
        val vpTopSm = gaussianSmooth1D(vpTop, 2)
        val vpBotSm = gaussianSmooth1D(vpBot, 2)

        val vRel = vo.map { it - vo[0] }
        val bandHF = max(1, bandH).toDouble()
        var bestSc = -1e9
        var bestCols = vo.copyOf()
        val scalesV = doubleArrayOf(0.955, 0.97, 0.985, 1.0, 1.015, 1.03, 1.045)
        for (dx in -26..37) {
            for (sc in scalesV) {
                val xs = IntArray(vo.size) { (vo[0] + dx + vRel[it] * sc).roundToInt() }
                if (xs[0] < 985 || xs.last() >= cw - 12) continue
                val step = (xs.last() - xs[0]) / 5.0
                var s = 0.0
                var missing = 0
                for (x in xs) {
                    val v = vpSm[x].toDouble()
                    s += v
                    if (v < bandHF * 0.14) missing++
                }
                s -= missing * bandHF * 0.55
                val rLo = min(cw - 25, xs.last() + (step * 0.72).roundToInt())
                val rHi = min(cw - 25, xs.last() + (step * 1.28).roundToInt())
                if (rHi > rLo) {
                    var mx = 0f
                    for (x in rLo until rHi) if (vpSm[x] > mx) mx = vpSm[x]
                    s -= 1.30 * mx
                }
                val lLo = max(960, xs[0] - (step * 1.28).roundToInt())
                val lHi = max(960, xs[0] - (step * 0.72).roundToInt())
                if (lHi > lLo) {
                    var mx = 0f
                    for (x in lLo until lHi) if (vpSm[x] > mx) mx = vpSm[x]
                    s -= 1.45 * mx
                }
                s -= 0.35 * abs(dx)
                if (s > bestSc) {
                    bestSc = s
                    bestCols = xs
                }
            }
        }

        val halfHF = max(1, splitR).toFloat()
        val svTopRaw = IntArray(bestCols.size)
        val svBotRaw = IntArray(bestCols.size)
        val tilts = mutableListOf<Double>()
        for (i in bestCols.indices) {
            val (xt0, vt) = snapLine1D(vpTopSm, bestCols[i], 12)
            val (xb0, vb) = snapLine1D(vpBotSm, bestCols[i], 12)
            val xt = if (vt > halfHF * 0.14f) xt0 else bestCols[i]
            val xb = if (vb > halfHF * 0.14f) xb0 else bestCols[i]
            svTopRaw[i] = xt
            svBotRaw[i] = xb
            if (vt > halfHF * 0.18f && vb > halfHF * 0.18f) tilts.add((xb - xt).toDouble())
        }
        val medTilt = if (tilts.isNotEmpty()) {
            val st = tilts.sorted()
            val mid = st.size / 2
            val m = if (st.size % 2 == 1) st[mid] else 0.5 * (st[mid - 1] + st[mid])
            m.coerceIn(-22.0, 22.0)
        } else 0.0

        val svTop = IntArray(bestCols.size)
        val svBot = IntArray(bestCols.size)
        for (i in bestCols.indices) {
            val midX = 0.5 * (svTopRaw[i] + svBotRaw[i])
            svTop[i] = (midX - 0.5 * medTilt).roundToInt()
            svBot[i] = (midX + 0.5 * medTilt).roundToInt()
        }
        val yTopAnchor = (0.5 * (y0 + yMid)).roundToInt()
        val yBotAnchor = (0.5 * (yMid + y1)).roundToInt()

        // 2) Joint 2D planar horizontal row comb fit across all 5 columns using vertical high-pass ink
        val hRel = ho.map { it - ho[0] }
        val colHps = Array(5) { FloatArray(ch) }
        val colHpsSm = Array(5) { FloatArray(ch) }
        for (c in 0 until 5) {
            val mx0 = (0.5 * (svTop[c] + svBot[c])).roundToInt()
            val mx1 = (0.5 * (svTop[c + 1] + svBot[c + 1])).roundToInt()
            val cx0 = max(0, mx0 + 4); val cx1 = min(cw, mx1 - 4)
            if (cx1 > cx0) {
                val hp = rowPercentile(inkHp, cw, ch, cx0, cx1, 30.0)
                colHps[c] = hp
                colHpsSm[c] = gaussianSmooth1D(hp, 2)
            }
        }

        var bestHs = -1e9
        var bDy = 0; var bSc = 1.0; var bSl = 0.0
        val coarseSc = doubleArrayOf(0.96, 0.98, 1.0, 1.02, 1.04)
        val coarseSl = doubleArrayOf(-4.0, -2.0, 0.0, 2.0, 4.0)
        val ysBase = DoubleArray(hRel.size)

        fun evalPlane(dy: Int, sc: Double, slope: Double): Double {
            for (k in hRel.indices) ysBase[k] = ho[0] + dy + hRel[k] * sc
            if (ysBase[0] < 10.0 || ysBase.last() >= ch - 10.0) return -1e9
            var tot = 0.0
            for (c in 0 until 5) {
                val off = slope * (c - 2)
                val hps = colHpsSm[c]
                for (yb in ysBase) {
                    val yi = (yb + off).roundToInt()
                    if (yi < 5 || yi >= ch - 5) return -1e9
                    tot += hps[yi]
                }
            }
            return tot
        }

        for (dy in -32..34 step 2) {
            for (sc in coarseSc) {
                for (sl in coarseSl) {
                    val s = evalPlane(dy, sc, sl)
                    if (s > bestHs) { bestHs = s; bDy = dy; bSc = sc; bSl = sl }
                }
            }
        }
        val fineDsc = doubleArrayOf(-0.01, -0.005, 0.0, 0.005, 0.01)
        val fineDsl = doubleArrayOf(-1.5, -1.0, -0.5, 0.0, 0.5, 1.0, 1.5)
        val baseDy = bDy; val baseSc = bSc; val baseSl = bSl
        for (dy in (baseDy - 3)..(baseDy + 3)) {
            for (dsc in fineDsc) {
                for (dsl in fineDsl) {
                    val sc = baseSc + dsc; val sl = baseSl + dsl
                    val s = evalPlane(dy, sc, sl)
                    if (s > bestHs) { bestHs = s; bDy = dy; bSc = sc; bSl = sl }
                }
            }
        }

        val colRows = Array(5) { IntArray(ho.size) }
        for (c in 0 until 5) {
            val hp = colHps[c]
            val off = bSl * (c - 2)
            for (i in hRel.indices) {
                val yPred = (ho[0] + bDy + hRel[i] * bSc + off).roundToInt()
                val (sy, v) = snapLine1D(hp, yPred, 3)
                colRows[c][i] = if (v > 10f) sy else yPred
            }
        }
        return LikertGridResult(svTop, svBot, yTopAnchor, yBotAnchor, colRows)
    }

    private fun interpColX(g: LikertGridResult, ci: Int, yVal: Double): Pair<Int, Int> {
        val denom = max(1.0, (g.yBotAnchor - g.yTopAnchor).toDouble())
        val t = (yVal - g.yTopAnchor) / denom
        val x0 = (g.svTop[ci] + t * (g.svBot[ci] - g.svTop[ci])).roundToInt()
        val x1 = (g.svTop[ci + 1] + t * (g.svBot[ci + 1] - g.svTop[ci + 1])).roundToInt()
        return x0 to x1
    }

    private fun microSnapBox(
        gray: Mat,
        x: Int,
        y: Int,
        bw: Int,
        bh: Int,
        maxShift: Int,
        minCorr: Double,
        cellBounds: IntArray? = null
    ): Triple<Int, Int, Boolean> {
        val tpl = getHollowTpl14()
        val tw = tpl.cols(); val th = tpl.rows()
        val expTlX = (x + bw * 0.5 - tw * 0.5).roundToInt()
        val expTlY = (y + bh * 0.5 - th * 0.5).roundToInt()
        var rx0 = max(0, expTlX - maxShift)
        var ry0 = max(0, expTlY - maxShift)
        var rx1 = min(gray.cols(), expTlX + tw + maxShift)
        var ry1 = min(gray.rows(), expTlY + th + maxShift)
        if (cellBounds != null && cellBounds.size == 4) {
            rx0 = max(rx0, cellBounds[0] + 2)
            ry0 = max(ry0, cellBounds[1] + 2)
            rx1 = min(rx1, cellBounds[2] - 2)
            ry1 = min(ry1, cellBounds[3] - 2)
        }
        if (rx1 - rx0 < tw || ry1 - ry0 < th) return Triple(x, y, false)
        val roi = gray.submat(Rect(rx0, ry0, rx1 - rx0, ry1 - ry0))
        val res = Mat()
        Imgproc.matchTemplate(roi, tpl, res, Imgproc.TM_CCOEFF_NORMED)
        val mm = Core.minMaxLoc(res)
        roi.release(); res.release()
        if (mm.maxVal < minCorr) return Triple(x, y, false)
        val nx = (rx0 + mm.maxLoc.x + tw * 0.5 - bw * 0.5).roundToInt()
        val ny = (ry0 + mm.maxLoc.y + th * 0.5 - bh * 0.5).roundToInt()
        return if (abs(nx - x) <= maxShift && abs(ny - y) <= maxShift) Triple(nx, ny, true) else Triple(x, y, false)
    }

    private fun localizeAllBoxes(gray: Mat, ink: FloatArray, tpl: TemplateData): List<LocalizedBox> {
        val cw = tpl.canonicalW; val ch = tpl.canonicalH
        val inkHp = verticalHighpassInk(ink, cw, ch)

        val t1Ho = tpl.table1.hLines
        val hp1 = rowPercentile(inkHp, cw, ch, 490, min(cw, 1280), 25.0)
        val t1Hs = IntArray(t1Ho.size) { i ->
            val (sy, v) = snapLine1D(hp1, t1Ho[i], 10)
            if (v > 10f) sy else t1Ho[i]
        }

        val g2 = locateLikertGrid(ink, inkHp, tpl.table2, cw, ch)
        val g3 = locateLikertGrid(ink, inkHp, tpl.table3, cw, ch)

        val tableSnaps = Array(4) { mutableListOf<Pair<Int, Int>>() }
        val unsnapped = Array(4) { mutableListOf<Int>() }
        val out = ArrayList<LocalizedBox>(tpl.checkboxes.size)

        for (b in tpl.checkboxes) {
            if (b.section == 1) {
                val qn = b.questionId.drop(1).toInt() - 1
                val dy = (0.5 * ((t1Hs[qn] - t1Ho[qn]) + (t1Hs[qn + 1] - t1Ho[qn + 1]))).roundToInt()
                val ex = b.x; val ey = b.y + dy
                val cell = intArrayOf(b.cellRect[0], t1Hs[qn], b.cellRect[2], t1Hs[qn + 1])
                val (nx, ny, sn) = microSnapBox(gray, ex, ey, b.w, b.h, 4, 0.48, cell)
                if (sn) tableSnaps[1].add((nx - ex) to (ny - ey)) else unsnapped[1].add(out.size)
                out.add(LocalizedBox(b, nx, ny, b.w, b.h, cell, sn))
            } else {
                val (g, tbl) = if (b.section == 2) g2 to tpl.table2 else g3 to tpl.table3
                val qi = b.questionId.drop(1).toInt() - 1
                val ri = tbl.itemRowIndices[qi]
                val ci = b.optionIndex
                val ry0 = g.colRows[ci][ri]; val ry1 = g.colRows[ci][ri + 1]
                val ym = 0.5 * (ry0 + ry1)
                val (cx0, cx1) = interpColX(g, ci, ym)
                val ex = (0.5 * (cx0 + cx1) - 0.5 * b.w).roundToInt()
                val ey = (ym - 0.5 * b.h).roundToInt()
                val cell = intArrayOf(cx0, ry0, cx1, ry1)
                val (nx, ny, sn) = microSnapBox(gray, ex, ey, b.w, b.h, 7, 0.45, cell)
                if (sn) tableSnaps[b.section].add((nx - ex) to (ny - ey)) else unsnapped[b.section].add(out.size)
                out.add(LocalizedBox(b, nx, ny, b.w, b.h, cell, sn))
            }
        }

        for (sec in 1..3) {
            val snaps = tableSnaps[sec]
            if (snaps.size >= 5) {
                val dxs = snaps.map { it.first }.sorted()
                val dys = snaps.map { it.second }.sorted()
                val medDx = dxs[dxs.size / 2]
                val medDy = dys[dys.size / 2]
                if (medDx != 0 || medDy != 0) {
                    for (idx in unsnapped[sec]) {
                        out[idx].lx += medDx
                        out[idx].ly += medDy
                    }
                }
            }
        }
        return out
    }

    private fun patchFill(ink: FloatArray, cw: Int, x0: Int, y0: Int, x1: Int, y1: Int, thr: Double, minPixels: Int): Double {
        if (x1 <= x0 || y1 <= y0) return 0.0
        val cnt = (x1 - x0) * (y1 - y0)
        if (cnt < minPixels) return 0.0
        var dark = 0
        for (py in y0 until y1) {
            val off = py * cw
            for (px in x0 until x1) if (ink[off + px] > thr) dark++
        }
        return dark.toDouble() / cnt
    }

    private fun scoreBoxes(ink: FloatArray, localized: List<LocalizedBox>, cw: Int, ch: Int, p95: Double, darkThr: Double): JSONArray {
        val arr = JSONArray()
        val win = 7; val half = 3
        val normDenom = max(45.0, p95 * 0.85)

        for (lb in localized) {
            val b = lb.tpl
            val cx = (lb.lx + lb.lw * 0.5).roundToInt()
            val cy = (lb.ly + lb.lh * 0.5).roundToInt()
            val sr = if (b.section == 1) 3 else if (lb.snapped) 1 else 2

            var bestInner = 999.0
            var bestFill = 0.0
            var bestMean = 0.0
            for (dy in -sr..sr) {
                for (dx in -sr..sr) {
                    val x0 = max(0, cx + dx - half)
                    val y0 = max(0, cy + dy - half)
                    val x1 = min(cw, x0 + win)
                    val y1 = min(ch, y0 + win)
                    val cnt = (x1 - x0) * (y1 - y0)
                    if (cnt <= 0) continue
                    var dark = 0
                    var sum = 0.0
                    for (py in y0 until y1) {
                        val off = py * cw
                        for (px in x0 until x1) {
                            val v = ink[off + px]
                            sum += v
                            if (v > darkThr) dark++
                        }
                    }
                    val fill = dark.toDouble() / cnt
                    val meanN = (sum / cnt) / normDenom
                    val sc = 0.58 * fill + 0.42 * min(1.0, meanN * 1.35)
                    if (sc < bestInner) {
                        bestInner = sc
                        bestFill = fill
                        bestMean = meanN
                    }
                }
            }
            val innerScore = if (bestInner > 900.0) 0.0 else bestInner
            var outerScore = 0.0

            if (b.section in 2..3) {
                val ox0 = max(0, lb.lcell[0] + 6)
                val oy0 = max(0, lb.lcell[1] + 6)
                val ox1 = min(cw, lb.lcell[2] - 6)
                val oy1 = min(ch, lb.lcell[3] - 6)
                val bx0 = max(ox0, lb.lx - 3); val by0 = max(oy0, lb.ly - 3)
                val bx1 = min(ox1, lb.lx + lb.lw + 3); val by1 = min(oy1, lb.ly + lb.lh + 3)
                val ringThr = darkThr * 1.15

                val topF = patchFill(ink, cw, ox0, oy0, ox1, by0, ringThr, 8)
                val botF = patchFill(ink, cw, ox0, by1, ox1, oy1, ringThr, 8)
                val leftF = patchFill(ink, cw, ox0, by0, bx0, by1, ringThr, 8)
                val rightF = patchFill(ink, cw, bx1, by0, ox1, by1, ringThr, 8)
                val sides = listOf(topF, botF, leftF, rightF)
                val sidesHit = sides.count { it > 0.11 }

                // 1) Circled checkbox detector
                if (sidesHit >= 3 || (leftF > 0.12 && rightF > 0.12 && max(topF, botF) > 0.07)) {
                    val top3 = sides.sortedDescending().take(3)
                    outerScore = max(outerScore, min(1.0, 0.18 + 1.45 * (top3.sum() / 3.0)))
                }

                // 2) Sloppy off-center checkmark/tick beside/above-right of box
                val urY0 = max(oy0, lb.ly - 5); val urY1 = min(oy1, lb.ly + lb.lh - 1)
                val urX0 = min(ox1, lb.lx + lb.lw + 2); val urX1 = min(ox1, lb.lx + lb.lw + 15)
                val urFill = patchFill(ink, cw, urX0, urY0, urX1, urY1, ringThr, 12)
                val botEdgeY0 = max(oy0, lb.lcell[3] - 8); val botEdgeY1 = max(oy0, lb.lcell[3] - 4)
                val botEntry = patchFill(ink, cw, ox0, botEdgeY0, ox1, botEdgeY1, ringThr, 10)
                if (urFill > 0.16 && (innerScore > 0.030 || (urFill > 0.24 && botEntry < 0.07))) {
                    outerScore = max(outerScore, min(0.55, urFill * 0.72 + innerScore * 0.6))
                }
            }

            val finalSc = max(innerScore, outerScore).coerceIn(0.0, 1.0)
            arr.put(
                JSONObject()
                    .put("id", b.id)
                    .put("question_id", b.questionId)
                    .put("section", b.section)
                    .put("option_index", b.optionIndex)
                    .put("option_value", b.optionValue)
                    .put("x", lb.lx)
                    .put("y", lb.ly)
                    .put("w", lb.lw)
                    .put("h", lb.lh)
                    .put("score", (finalSc * 10000.0).roundToInt() / 10000.0)
                    .put("inner_fill", (bestFill * 10000.0).roundToInt() / 10000.0)
                    .put("inner_mean", (bestMean * 10000.0).roundToInt() / 10000.0)
                    .put("outer_score", (outerScore * 10000.0).roundToInt() / 10000.0)
            )
        }
        return arr
    }

    private fun classifyAnswers(boxesArr: JSONArray, threshold: Double): Pair<JSONObject, JSONObject> {
        val byQ = HashMap<String, MutableList<JSONObject>>()
        for (i in 0 until boxesArr.length()) {
            val b = boxesArr.getJSONObject(i)
            byQ.getOrPut(b.getString("question_id")) { mutableListOf() }.add(b)
        }
        val answers = JSONObject()
        val statusMap = JSONObject()
        val lowUpper = threshold + 0.08

        for (q in SurveySchema.QUESTIONS) {
            val qBoxes = (byQ[q.id] ?: mutableListOf()).sortedBy { it.getInt("option_index") }
            val marked = qBoxes.filter { it.getDouble("score") >= threshold }
            val maxSc = qBoxes.maxOfOrNull { it.getDouble("score") } ?: 0.0
            val maxScR = (maxSc * 1000.0).roundToInt() / 1000.0

            if (q.type == "multi") {
                val selArr = JSONArray()
                marked.forEach { selArr.put(it.get("option_value")) }
                answers.put(q.id, selArr)
                val st = when {
                    marked.isEmpty() -> "empty"
                    marked.any { it.getDouble("score") < lowUpper } -> "low_confidence"
                    else -> "ok"
                }
                statusMap.put(q.id, JSONObject().put("status", st).put("marked_count", marked.size).put("max_score", maxScR))
            } else {
                when (marked.size) {
                    0 -> {
                        val ranked = qBoxes.sortedByDescending { it.getDouble("score") }
                        if (q.type == "likert" && ranked.size >= 2) {
                            val r0 = ranked[0].getDouble("score")
                            val r1 = ranked[1].getDouble("score")
                            if (r0 >= max(0.045, threshold * 0.38) && r0 >= r1 * 3.5 && (r0 - r1) >= 0.032) {
                                answers.put(q.id, ranked[0].get("option_value"))
                                statusMap.put(q.id, JSONObject().put("status", "low_confidence").put("marked_count", 1).put("max_score", maxScR))
                                continue
                            }
                        }
                        answers.put(q.id, JSONObject.NULL)
                        statusMap.put(q.id, JSONObject().put("status", "empty").put("marked_count", 0).put("max_score", maxScR))
                    }
                    1 -> {
                        val chosen = marked[0]
                        val chSc = chosen.getDouble("score")
                        val chId = chosen.getString("id")
                        answers.put(q.id, chosen.get("option_value"))
                        val second = qBoxes.filter { it.getString("id") != chId }.maxOfOrNull { it.getDouble("score") } ?: 0.0
                        val st = if (chSc < lowUpper || (second >= threshold * 0.80 && chSc - second < 0.06)) "low_confidence" else "ok"
                        statusMap.put(q.id, JSONObject().put("status", st).put("marked_count", 1).put("max_score", maxScR))
                    }
                    else -> {
                        val top = marked.sortedByDescending { it.getDouble("score") }
                        answers.put(q.id, top[0].get("option_value"))
                        val s0 = top[0].getDouble("score"); val s1 = top[1].getDouble("score")
                        val st = when {
                            s0 >= s1 * 2.1 && (s0 - s1) >= 0.14 -> "ok"
                            s0 >= s1 * 1.50 && (s0 - s1) >= 0.08 -> "low_confidence"
                            else -> "conflict"
                        }
                        statusMap.put(q.id, JSONObject().put("status", st).put("marked_count", marked.size).put("max_score", maxScR))
                    }
                }
            }
        }
        return answers to statusMap
    }

    fun processImageBgr(
        imgBgr: Mat,
        sourceFile: String,
        sourceType: String,
        threshold: Double = SurveySchema.DEFAULT_THRESHOLD,
        rotationDeg: Int = 0,
        manualCorners: Array<Point>? = null,
        existingScanId: String? = null
    ): JSONObject {
        val tpl = loadTemplate()
        val cw = tpl.canonicalW; val ch = tpl.canonicalH
        val rotated = applyRotation(imgBgr, rotationDeg)
        val align = alignToCanonical(rotated, tpl, manualCorners)
        rotated.release()

        val warped = align.warpedBgr
        val gray = Mat()
        Imgproc.cvtColor(warped, gray, Imgproc.COLOR_BGR2GRAY)
        val (ink, p95, darkThr) = computeLocalInk(gray, cw, ch)
        val localized = localizeAllBoxes(gray, ink, tpl)
        val scoredBoxes = scoreBoxes(ink, localized, cw, ch, p95, darkThr)
        gray.release()

        val (answers, qStatus) = classifyAnswers(scoredBoxes, threshold)
        val scanId = existingScanId ?: UUID.randomUUID().toString().replace("-", "").take(16)
        scansDir.mkdirs()
        val origFile = File(scansDir, "${scanId}_orig.jpg")
        val warpedFile = File(scansDir, "${scanId}_warped.jpg")
        if (!origFile.exists()) {
            val qOrig = MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 90)
            Imgcodecs.imwrite(origFile.absolutePath, imgBgr, qOrig)
            qOrig.release()
        }
        val qWarp = MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 86)
        Imgcodecs.imwrite(warpedFile.absolutePath, warped, qWarp)
        qWarp.release()
        warped.release()

        var nOk = 0; var nLow = 0; var nConf = 0; var nEmpty = 0
        for (q in SurveySchema.QUESTIONS) {
            when (qStatus.getJSONObject(q.id).getString("status")) {
                "ok" -> nOk++
                "low_confidence" -> nLow++
                "conflict" -> nConf++
                else -> nEmpty++
            }
        }
        val sus = SurveySchema.computeSusScore(answers)
        val ped = SurveySchema.computePedagogicMean(answers)
        val qualityInfo = QualityAnalyzer.analyze(answers)
        val declined = QualityAnalyzer.isConsentDeclined(answers)

        return JSONObject()
            .put("scan_id", scanId)
            .put("source_file", sourceFile)
            .put("source_type", sourceType)
            .put("rotation_deg", ((rotationDeg % 360) + 360) % 360)
            .put("threshold", (threshold * 1000.0).roundToInt() / 1000.0)
            .put("canonical_w", cw)
            .put("canonical_h", ch)
            .put("orig_image_size", JSONArray().put(imgBgr.cols()).put(imgBgr.rows()))
            .put("orig_image_url", "/scans/${scanId}_orig.jpg")
            .put("warped_image_url", "/scans/${scanId}_warped.jpg")
            .put("alignment", align.meta)
            .put("answers", answers)
            .put("question_status", qStatus)
            .put("boxes", scoredBoxes)
            .put("quality", qualityInfo)
            .put(
                "summary",
                JSONObject()
                    .put("total_questions", SurveySchema.QUESTIONS.size)
                    .put("ok", nOk)
                    .put("low_confidence", nLow)
                    .put("conflict", nConf)
                    .put("empty", nEmpty)
                    .put("needs_review", (nLow + nConf) > 0 || align.meta.optDouble("quality_pct", 0.0) < 40.0)
                    .put("sus_score", sus ?: JSONObject.NULL)
                    .put("pedagogic_mean", ped ?: JSONObject.NULL)
                    .put("consent_declined", declined)
                    .put("quality_flag", qualityInfo.optString("flag", "clean"))
                    .put("quality_label", qualityInfo.optString("label", "Tutarlı"))
                    .put("risk_score", qualityInfo.optInt("risk_score", 0))
            )
    }
}
