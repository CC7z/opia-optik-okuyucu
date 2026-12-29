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
    val lx: Int,
    val ly: Int,
    val lw: Int,
    val lh: Int,
    val lcell: IntArray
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

    fun loadPagesFromBytes(filename: String, data: ByteArray): List<Pair<String, Mat>> {
        val lower = filename.lowercase()
        if (lower.endsWith(".pdf")) {
            val tmp = File.createTempFile("opia_pdf_", ".pdf", context.cacheDir)
            try {
                FileOutputStream(tmp).use { it.write(data) }
                val pfd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
                val pages = mutableListOf<Pair<String, Mat>>()
                PdfRenderer(pfd).use { renderer ->
                    val count = renderer.pageCount
                    for (i in 0 until count) {
                        renderer.openPage(i).use { page ->
                            val targetW = 1654
                            val scale = targetW.toFloat() / page.width.coerceAtLeast(1)
                            val targetH = (page.height * scale).roundToInt().coerceAtLeast(100)
                            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val rgba = Mat()
                            Utils.bitmapToMat(bmp, rgba)
                            bmp.recycle()
                            val bgr = Mat()
                            Imgproc.cvtColor(rgba, bgr, Imgproc.COLOR_RGBA2BGR)
                            rgba.release()
                            val label = if (count > 1) "$filename (Sayfa ${i + 1}/$count)" else filename
                            pages.add(label to bgr)
                        }
                    }
                }
                pfd.close()
                return pages
            } finally {
                tmp.delete()
            }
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
        return listOf(filename to bgr)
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
                if (inl1.size >= 12 && isValidHomography(h1, w, h, cw, ch, inl1)) {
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
        val darkThr = max(28.0, 0.24 * p95)
        return Triple(ink, p95, darkThr)
    }

    private fun gaussianSmooth1D(src: FloatArray, radius: Int = 2): FloatArray {
        val n = src.size
        val out = FloatArray(n)
        // Simple 5-tap Gaussian [1, 4, 6, 4, 1] / 16
        for (i in 0 until n) {
            var s = 0f; var w = 0f
            for (d in -radius..radius) {
                val idx = (i + d).coerceIn(0, n - 1)
                val wt = when (abs(d)) { 0 -> 6f; 1 -> 4f; else -> 1f }
                s += src[idx] * wt
                w += wt
            }
            out[i] = s / w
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

    private fun locateLikertGrid(ink: FloatArray, tbl: TableTpl, cw: Int, ch: Int): Pair<IntArray, Array<IntArray>> {
        val ho = tbl.hLines
        val vo = tbl.vLines
        val y0 = max(0, ho.first() - 35)
        val y1 = min(ch, ho.last() + 40)
        val bandH = y1 - y0

        // 1) Vertical morphological opening (1, 22)
        val bin = Mat(bandH, cw, CvType.CV_8UC1)
        val binBytes = ByteArray(bandH * cw)
        for (y in 0 until bandH) {
            val srcOff = (y0 + y) * cw
            val dstOff = y * cw
            for (x in 0 until cw) {
                if (ink[srcOff + x] > 24f) binBytes[dstOff + x] = (-1).toByte()
            }
        }
        bin.put(0, 0, binBytes)
        val vl = Mat()
        val vk = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(1.0, 22.0))
        Imgproc.morphologyEx(bin, vl, Imgproc.MORPH_OPEN, vk)
        bin.release(); vk.release()

        val vlBytes = ByteArray(bandH * cw)
        vl.get(0, 0, vlBytes)
        vl.release()
        val vp = FloatArray(cw)
        for (y in 0 until bandH) {
            val off = y * cw
            for (x in 0 until cw) {
                if ((vlBytes[off + x].toInt() and 0xFF) > 0) vp[x] += 1f
            }
        }
        val vpSm = gaussianSmooth1D(vp)

        val vRel = vo.map { it - vo[0] }
        var bestSc = -1e9
        var bestCols = vo.copyOf()
        for (dx in -22..24) {
            for (sc in doubleArrayOf(0.97, 0.985, 1.0, 1.015, 1.03, 1.045)) {
                val xs = IntArray(vo.size) { (vo[0] + dx + vRel[it] * sc).roundToInt() }
                if (xs[0] < 1010 || xs.last() >= cw - 5) continue
                var s = 0.0
                for (x in xs) s += vpSm[x]
                if (s > bestSc) {
                    bestSc = s
                    bestCols = xs
                }
            }
        }
        val sv = IntArray(bestCols.size)
        for (i in bestCols.indices) {
            val (sx, v) = snapLine1D(vp, bestCols[i], 5)
            sv[i] = if (v > bandH * 0.12f) sx else bestCols[i]
        }

        // 2) Per-column horizontal comb matching (30th percentile rejects checkboxes/marks)
        val hRel = ho.map { it - ho[0] }
        val colHps = Array(5) { FloatArray(0) }
        val colHpsSm = Array(5) { FloatArray(0) }
        val colDys = IntArray(5)
        val colBestYs = Array(5) { ho.copyOf() }

        fun fitColComb(c: Int, dyLo: Int, dyHi: Int): Pair<Int, IntArray> {
            val hpSm = colHpsSm[c]
            var bestHs = -1e9
            var bestDy = 0
            var bestYs = ho.copyOf()
            for (dy in dyLo..dyHi) {
                for (sc in doubleArrayOf(0.975, 0.99, 1.0, 1.01, 1.025)) {
                    val ys = IntArray(ho.size) { (ho[0] + dy + hRel[it] * sc).roundToInt() }
                    if (ys[0] < 10 || ys.last() >= ch - 10) continue
                    var s = 0.0
                    for (y in ys) s += hpSm[y]
                    if (s > bestHs) {
                        bestHs = s
                        bestDy = dy
                        bestYs = ys
                    }
                }
            }
            return bestDy to bestYs
        }

        for (c in 0 until 5) {
            val cx0 = max(0, sv[c] + 3)
            val cx1 = min(cw, sv[c + 1] - 3)
            if (cx1 <= cx0) continue
            val hp = rowPercentile(ink, cw, ch, cx0, cx1, 30.0)
            colHps[c] = hp
            colHpsSm[c] = gaussianSmooth1D(hp)
            val (dyC, ysC) = fitColComb(c, -28, 32)
            colDys[c] = dyC
            colBestYs[c] = ysC
        }

        val sortedDys = colDys.sorted()
        val medDy = sortedDys[2]
        val colRows = Array(5) { IntArray(ho.size) }
        for (c in 0 until 5) {
            if (colHpsSm[c].isNotEmpty() && abs(colDys[c] - medDy) > 10) {
                colBestYs[c] = fitColComb(c, max(-28, medDy - 10), min(32, medDy + 10)).second
            }
            val hp = colHps[c]
            val ys = colBestYs[c]
            for (i in ys.indices) {
                if (hp.isNotEmpty()) {
                    val (sy, v) = snapLine1D(hp, ys[i], 4)
                    colRows[c][i] = if (v > 18f) sy else ys[i]
                } else {
                    colRows[c][i] = ys[i]
                }
            }
        }
        return sv to colRows
    }

    private fun microSnapBox(gray: Mat, x: Int, y: Int, bw: Int, bh: Int, maxShift: Int, minCorr: Double): Pair<Int, Int> {
        val tpl = getHollowTpl14()
        val tw = tpl.cols(); val th = tpl.rows()
        val expTlX = (x + bw * 0.5 - tw * 0.5).roundToInt()
        val expTlY = (y + bh * 0.5 - th * 0.5).roundToInt()
        val rx0 = max(0, expTlX - maxShift)
        val ry0 = max(0, expTlY - maxShift)
        val rx1 = min(gray.cols(), expTlX + tw + maxShift)
        val ry1 = min(gray.rows(), expTlY + th + maxShift)
        if (rx1 - rx0 < tw || ry1 - ry0 < th) return x to y
        val roi = gray.submat(Rect(rx0, ry0, rx1 - rx0, ry1 - ry0))
        val res = Mat()
        Imgproc.matchTemplate(roi, tpl, res, Imgproc.TM_CCOEFF_NORMED)
        val mm = Core.minMaxLoc(res)
        roi.release(); res.release()
        if (mm.maxVal < minCorr) return x to y
        val nx = (rx0 + mm.maxLoc.x + tw * 0.5 - bw * 0.5).roundToInt()
        val ny = (ry0 + mm.maxLoc.y + th * 0.5 - bh * 0.5).roundToInt()
        return if (abs(nx - x) <= maxShift && abs(ny - y) <= maxShift) nx to ny else x to y
    }

    private fun localizeAllBoxes(gray: Mat, ink: FloatArray, tpl: TemplateData): List<LocalizedBox> {
        val cw = tpl.canonicalW; val ch = tpl.canonicalH
        val t1Ho = tpl.table1.hLines
        val hp1 = rowPercentile(ink, cw, ch, 490, min(cw, 1280), 25.0)
        val t1Hs = IntArray(t1Ho.size) { i ->
            val (sy, v) = snapLine1D(hp1, t1Ho[i], 10)
            if (v > 18f) sy else t1Ho[i]
        }

        val (g2V, g2Rows) = locateLikertGrid(ink, tpl.table2, cw, ch)
        val (g3V, g3Rows) = locateLikertGrid(ink, tpl.table3, cw, ch)

        return tpl.checkboxes.map { b ->
            if (b.section == 1) {
                val qn = b.questionId.drop(1).toInt() - 1
                val dy = (0.5 * ((t1Hs[qn] - t1Ho[qn]) + (t1Hs[qn + 1] - t1Ho[qn + 1]))).roundToInt()
                val (nx, ny) = microSnapBox(gray, b.x, b.y + dy, b.w, b.h, 5, 0.38)
                LocalizedBox(b, nx, ny, b.w, b.h, intArrayOf(b.cellRect[0], t1Hs[qn], b.cellRect[2], t1Hs[qn + 1]))
            } else {
                val (sv, colRows, tbl) = if (b.section == 2) Triple(g2V, g2Rows, tpl.table2) else Triple(g3V, g3Rows, tpl.table3)
                val qi = b.questionId.drop(1).toInt() - 1
                val ri = tbl.itemRowIndices[qi]
                val ci = b.optionIndex
                val cx0 = sv[ci]; val cx1 = sv[ci + 1]
                val ry0 = colRows[ci][ri]; val ry1 = colRows[ci][ri + 1]
                val ex = (0.5 * (cx0 + cx1) - 0.5 * b.w).roundToInt()
                val ey = (0.5 * (ry0 + ry1) - 0.5 * b.h).roundToInt()
                val (nx, ny) = microSnapBox(gray, ex, ey, b.w, b.h, 3, 0.45)
                LocalizedBox(b, nx, ny, b.w, b.h, intArrayOf(cx0, ry0, cx1, ry1))
            }
        }
    }

    private fun scoreBoxes(ink: FloatArray, localized: List<LocalizedBox>, cw: Int, ch: Int, p95: Double, darkThr: Double): JSONArray {
        val arr = JSONArray()
        val win = 9; val half = 4
        for (lb in localized) {
            val b = lb.tpl
            val cx = (lb.lx + lb.lw * 0.5).roundToInt()
            val cy = (lb.ly + lb.lh * 0.5).roundToInt()

            var bestInner = 999.0
            var bestFill = 0.0
            var bestMean = 0.0
            for (dy in -3..3) {
                for (dx in -3..3) {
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
                    val meanN = (sum / cnt) / p95
                    val sc = 0.55 * fill + 0.45 * min(1.0, meanN * 1.30)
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
                val ox0 = max(0, lb.lcell[0] + 7)
                val oy0 = max(0, lb.lcell[1] + 7)
                val ox1 = min(cw, lb.lcell[2] - 7)
                val oy1 = min(ch, lb.lcell[3] - 7)
                val bx0 = lb.lx - 4; val by0 = lb.ly - 4
                val bx1 = lb.lx + lb.lw + 4; val by1 = lb.ly + lb.lh + 4
                var ringCnt = 0; var ringDark = 0
                val oThr = darkThr * 1.35
                for (py in oy0 until oy1) {
                    val off = py * cw
                    for (px in ox0 until ox1) {
                        if (px in bx0 until bx1 && py in by0 until by1) continue
                        ringCnt++
                        if (ink[off + px] > oThr) ringDark++
                    }
                }
                if (ringCnt > 20) {
                    val oFill = ringDark.toDouble() / ringCnt
                    if (oFill > 0.18) outerScore = min(1.0, oFill * 1.8)
                }
            }

            val combined = if (b.section in 2..3) max(innerScore, 0.72 * innerScore + 0.45 * outerScore) else innerScore
            val finalSc = combined.coerceIn(0.0, 1.0)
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
        val lowUpper = threshold + 0.10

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
                        answers.put(q.id, JSONObject.NULL)
                        statusMap.put(q.id, JSONObject().put("status", "empty").put("marked_count", 0).put("max_score", maxScR))
                    }
                    1 -> {
                        val chosen = marked[0]
                        val chSc = chosen.getDouble("score")
                        val chId = chosen.getString("id")
                        answers.put(q.id, chosen.get("option_value"))
                        val second = qBoxes.filter { it.getString("id") != chId }.maxOfOrNull { it.getDouble("score") } ?: 0.0
                        val st = if (chSc < lowUpper || (second >= threshold * 0.78 && chSc - second < 0.08)) "low_confidence" else "ok"
                        statusMap.put(q.id, JSONObject().put("status", st).put("marked_count", 1).put("max_score", maxScR))
                    }
                    else -> {
                        val top = marked.sortedByDescending { it.getDouble("score") }
                        answers.put(q.id, top[0].get("option_value"))
                        val s0 = top[0].getDouble("score"); val s1 = top[1].getDouble("score")
                        val st = if (s0 >= 0.45 && s0 - s1 >= 0.28) "low_confidence" else "conflict"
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
            Imgcodecs.imwrite(origFile.absolutePath, imgBgr, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 92))
        }
        Imgcodecs.imwrite(warpedFile.absolutePath, warped, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, 88))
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
            )
    }
}
