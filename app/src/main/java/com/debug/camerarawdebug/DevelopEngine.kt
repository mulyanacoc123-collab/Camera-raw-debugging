package com.debug.camerarawdebug

import android.graphics.Bitmap
import android.net.Uri
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfByte
import org.opencv.core.MatOfInt
import org.opencv.core.Point
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Berkas terakhir yang dihasilkan aplikasi, untuk dibuka cepat di editor. */
object DevelopSession {
    @Volatile var lastMergeUri: Uri? = null
    @Volatile var lastDngUri: Uri? = null
}

/**
 * Mesin pemrosesan foto (v0.16). Referensi Python: develop_ref.py. Urutan:
 *  WB + matriks warna + eksposur -> dehaze -> nada lokal (basis/detail di domain log, area bayangan/midtone/highlight/putih/hitam,
 *  kompresi HDR, kontras, tekstur, clarity) -> bahu highlight + kurva gaya -> warna (HSL, vibrance, saturasi, grading, redam bayangan)
 *  -> detail (derau luma/warna, penajaman) -> efek (vinyet, grain).
 */
object DevelopEngine {

    private const val LN2 = 0.6931471805599453
    private const val BLOCK = 64

    /** cam16: CV_16UC3 (R,G,B) ruang kamera; nilai relatif = u16 * scale + offset (1,0 = white level sensor untuk Bayer). */
    class Source(
        val cam16: Mat,
        val scale: Double,
        val offset: Double,
        val neutral: DoubleArray,   // AsShotNeutral
        val m: DoubleArray,         // kamera ternormalisasi netral -> sRGB linear (3x3)
        val orientation: Int,
        val label: String,
        val camResp: FloatArray? = null,   // kurva respons kamera (3x256 radiance relatif) dari merge YUV
        val camKn: Double = 0.0            // nilai DNG per satuan radiance (radiance 1,0 = nilai piksel 128 di frame tengah)
    )

    // ---------------------------------------------------------------- utilitas

    private fun smooth(x: Float, a: Float, b: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun oetfF(l: Float): Float {
        val x = l.coerceIn(0f, 1f)
        return if (x <= 0.0031308f) 12.92f * x else (1.055 * x.toDouble().pow(1.0 / 2.4) - 0.055).toFloat()
    }

    private fun eotfF(e: Float): Float {
        val x = e.coerceIn(0f, 1f)
        return if (x <= 0.04045f) x / 12.92f else ((x + 0.055) / 1.055).pow(2.4).toFloat()
    }

    private fun rd(m: Mat, y0: Int, rows: Int, ch: Int, buf: FloatArray?): FloatArray {
        val need = rows * m.cols() * ch
        val b = if (buf != null && buf.size == need) buf else FloatArray(need)
        m.get(y0, 0, b)
        return b
    }

    private fun boxF(src: Mat, r: Int): Mat {
        val d = Mat()
        Imgproc.boxFilter(src, d, -1, Size((2 * r + 1).toDouble(), (2 * r + 1).toDouble()), Point(-1.0, -1.0), true, Core.BORDER_REFLECT)
        return d
    }

    /** Guided filter (He et al.) untuk Mat CV_32FC1. */
    private fun guided(i: Mat, p: Mat, r: Int, eps: Double): Mat {
        val mI = boxF(i, r)
        val mP = boxF(p, r)
        val tmp = Mat()
        Core.multiply(i, p, tmp)
        val mIp = boxF(tmp, r)
        Core.multiply(i, i, tmp)
        val mII = boxF(tmp, r)
        val cov = Mat()
        Core.multiply(mI, mP, tmp)
        Core.subtract(mIp, tmp, cov)
        val vr = Mat()
        Core.multiply(mI, mI, tmp)
        Core.subtract(mII, tmp, vr)
        Core.add(vr, Scalar(eps), vr)
        val a = Mat()
        Core.divide(cov, vr, a)
        val b = Mat()
        Core.multiply(a, mI, tmp)
        Core.subtract(mP, tmp, b)
        val mA = boxF(a, r)
        val mB = boxF(b, r)
        val q = Mat()
        Core.multiply(mA, i, q)
        Core.add(q, mB, q)
        for (m in arrayOf(mI, mP, tmp, mIp, mII, cov, vr, a, b, mA, mB)) m.release()
        return q
    }

    // ------------------------------------------------------------- tabel (LUT)

    /** Interpolasi monoton kubik (Fritsch-Carlson), setara PCHIP. */
    private fun pchipEval(xs: DoubleArray, ys: DoubleArray, x: Double): Double {
        val n = xs.size
        val h = DoubleArray(n - 1) { xs[it + 1] - xs[it] }
        val d = DoubleArray(n - 1) { (ys[it + 1] - ys[it]) / h[it] }
        val m = DoubleArray(n)
        m[0] = d[0]
        m[n - 1] = d[n - 2]
        for (i in 1 until n - 1) {
            m[i] = if (d[i - 1] * d[i] <= 0.0) 0.0 else {
                val w1 = 2 * h[i] + h[i - 1]
                val w2 = h[i] + 2 * h[i - 1]
                (w1 + w2) / (w1 / d[i - 1] + w2 / d[i])
            }
        }
        if (x <= xs[0]) return ys[0]
        if (x >= xs[n - 1]) return ys[n - 1]
        var k = 0
        while (k < n - 2 && x > xs[k + 1]) k++
        val t = (x - xs[k]) / h[k]
        val t2 = t * t
        val t3 = t2 * t
        return (2 * t3 - 3 * t2 + 1) * ys[k] + (t3 - 2 * t2 + t) * h[k] * m[k] + (-2 * t3 + 3 * t2) * ys[k + 1] + (t3 - t2) * h[k] * m[k + 1]
    }

    private val GAL_X = doubleArrayOf(0.0, 0.003, 0.0077, 0.0174, 0.0512, 0.1509, 0.259, 0.4, 0.7, 1.0)
    private val GAL_Y = doubleArrayOf(0.0, 1.0, 12.0, 32.0, 82.0, 162.0, 196.0, 216.0, 240.0, 255.0)

    /** Kurva gaya: luminans linear 0..1 -> nilai terenkode 0..1 (4097 titik). */
    private fun buildStyleLut(style: Int): FloatArray {
        val t = FloatArray(4097)
        for (i in 0..4096) {
            val y = i / 4096.0
            val e0 = oetfF(y.toFloat()).toDouble()
            val e = when (style) {
                0 -> pchipEval(GAL_X, GAL_Y, y) / 255.0
                1 -> e0
                2 -> e0 - 0.5 * sin(2 * Math.PI * e0) / (2 * Math.PI)
                else -> {
                    val e1 = e0.pow(0.82)
                    e1 - 0.2 * sin(2 * Math.PI * e1) / (2 * Math.PI)
                }
            }
            t[i] = e.coerceIn(0.0, 1.0).toFloat()
        }
        return t
    }

    // ---- gaya "Kurva kamera" (file hasil merge YUV) ----
    private const val CAM_MID = 0.2          // abu-abu tengah (nilai piksel 128 di frame tengah) pada domain linear editor
    private const val CAM_GAIN = 5f          // 1 / CAM_MID: domain editor -> radiance relatif
    private const val CAM_XMAX = 6f          // batas tabel kurva (radiance relatif)

    private fun camShoulder(v: Float): Float {
        val x = if (v < 1e-7f) 1e-7f else v
        return if (x < 0.6f) x else 0.6f + 0.4f * (1f - exp(-(x - 0.6f) / 0.4f))
    }

    private fun camLut(t: FloatArray, x: Float): Float {
        val f = (x / CAM_XMAX).coerceIn(0f, 1f) * 4096f
        val i = min(f.toInt(), 4095)
        val fr = f - i
        return t[i] * (1f - fr) + t[i + 1] * fr
    }

    /** Radiance relatif (0..CAM_XMAX) -> nilai terenkode 0..1, per kanal, dari tabel respons 256 titik. */
    private fun buildCamLuts(resp: FloatArray): Array<FloatArray> = Array(3) { c ->
        val xs = DoubleArray(257)
        xs[0] = 0.0
        var prev = 0.0
        for (v in 0..255) {
            var r = resp[c * 256 + v].toDouble()
            if (!(r > prev)) r = prev + 1e-6
            xs[v + 1] = r
            prev = r
        }
        val t = FloatArray(4097)
        var j = 0
        for (i in 0..4096) {
            val x = i / 4096.0 * CAM_XMAX
            while (j < 256 && x >= xs[j + 1]) j++
            val e = if (j >= 256) 1.0 else {
                val e0 = if (j == 0) 0.0 else (j - 1) / 255.0
                val e1 = j / 255.0
                e0 + (e1 - e0) * ((x - xs[j]) / (xs[j + 1] - xs[j]))
            }
            t[i] = e.coerceIn(0.0, 1.0).toFloat()
        }
        t
    }

    private fun lut(t: FloatArray, x: Float, n: Int): Float {
        val f = x.coerceIn(0f, 1f) * n
        val i = min(f.toInt(), n - 1)
        val fr = f - i
        return t[i] * (1f - fr) + t[i + 1] * fr
    }

    // ----------------------------------------------------------- sumber / awal

    /** Mat float CV_32FC3 relatif (1,0 = white level) pada sisi terpanjang <= longSide (<=0 = resolusi penuh). */
    fun prepare(src: Source, longSide: Int): Mat {
        val w = src.cam16.cols()
        val h = src.cam16.rows()
        val m16: Mat
        if (longSide > 0 && max(w, h) > longSide) {
            val s = longSide.toDouble() / max(w, h)
            m16 = Mat()
            Imgproc.resize(src.cam16, m16, Size(), s, s, Imgproc.INTER_AREA)
        } else {
            m16 = src.cam16
        }
        val f = Mat()
        m16.convertTo(f, CvType.CV_32FC3, src.scale, src.offset)
        if (m16 !== src.cam16) m16.release()
        return f
    }

    private fun lumTransform(): Mat {
        val m = Mat(1, 3, CvType.CV_32F)
        m.put(0, 0, floatArrayOf(0.2126f, 0.7152f, 0.0722f))
        return m
    }

    private fun matToT(a: DoubleArray): Mat {
        val t = Mat(3, 3, CvType.CV_32F)
        t.put(0, 0, FloatArray(9) { a[it].toFloat() })
        return t
    }

    /** EV otomatis: P90 luminans -> 0,12 (tidak terlalu terang), p99.5 dijaga <= 2,5. */
    fun autoEv(camSmall: Mat, src: Source): Float {
        val a = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) a[i * 3 + j] = src.m[i * 3 + j] / src.neutral[j]
        val t = matToT(a)
        val lin = Mat()
        Core.transform(camSmall, lin, t)
        val y = Mat()
        val lt = lumTransform()
        Core.transform(lin, y, lt)
        val n = y.rows() * y.cols()
        val arr = FloatArray(n)
        y.get(0, 0, arr)
        for (i in 0 until n) if (arr[i] < 1e-6f) arr[i] = 1e-6f
        arr.sort()
        val p90 = arr[(n * 0.90).toInt().coerceAtMost(n - 1)]
        val p995 = arr[(n * 0.995).toInt().coerceAtMost(n - 1)]
        t.release()
        lin.release()
        y.release()
        lt.release()
        val ev = min(ln((0.12f / p90).toDouble()) / LN2, ln((2.5f / p995).toDouble()) / LN2)
        return ev.toFloat().coerceIn(-2f, 6f)
    }

    private fun ln(x: Double): Double = Math.log(x)

    // ----------------------------------------------------------------- render

    /**
     * camF: CV_32FC3 relatif dari prepare(). Mengembalikan CV_32FC3 RGB terenkode sRGB 0..1 (belum diputar, belum didither).
     * sc: skala resolusi terhadap 3200 px (radius penajaman/derau mengikuti).
     */
    fun render(camF: Mat, src: Source, p: Map<String, Float>, autoEv: Float): Mat {
        val h = camF.rows()
        val w = camF.cols()
        val sc = max(w, h) / 3200.0
        fun g(k: String): Float = p[k] ?: DevelopParams.byKey.getValue(k).def

        // 1. WB + matriks warna + eksposur
        // gaya "Kurva kamera": eksposur dasar = eksposur frame tengah (abu-abu tengah -> 0,2 linear), bukan EV otomatis
        val camStyle = g("style").toInt() == 4 && src.camResp != null && src.camKn > 0.0
        val evBase = if (camStyle) (Math.log(CAM_MID / src.camKn) / LN2).toFloat() else autoEv
        val ev = evBase + g("exposure")
        val t = g("temp") / 100f
        val ti = g("tint") / 100f
        val ug = doubleArrayOf(2.0.pow(0.8 * t), 2.0.pow(-0.5 * ti), 2.0.pow(-0.8 * t))
        val k = 2.0.pow(ev.toDouble())
        val tm = DoubleArray(9)
        for (i in 0..2) for (j in 0..2) tm[i * 3 + j] = k * src.m[i * 3 + j] * ug[j] / src.neutral[j]
        val tMat = matToT(tm)
        var lin = Mat()
        Core.transform(camF, lin, tMat)
        tMat.release()

        // dehaze (dark channel pada resolusi 1/4)
        val dz = g("dehaze") / 100f
        if (abs(dz) > 0.01f) {
            lin = dehaze(lin, dz, sc)
        }

        // 2. nada lokal
        val lt = lumTransform()
        val yMat = Mat()
        Core.transform(lin, yMat, lt)
        lt.release()
        Core.max(yMat, Scalar(1e-6), yMat)
        val logL = Mat()
        Core.log(yMat, logL)
        Core.multiply(logL, Scalar(1.0 / LN2), logL)
        yMat.release()

        val sw = max(32, w / 4)
        val sh = max(24, h / 4)
        val small = Mat()
        Imgproc.resize(logL, small, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        val rr = max(2, (min(sw, sh) * 0.045).toInt())
        val baseS = guided(small, small, rr, 0.05)
        small.release()
        val nS = sw * sh
        val arr = FloatArray(nS)
        baseS.get(0, 0, arr)
        val sorted = arr.copyOf()
        sorted.sort()
        val med = sorted[nS / 2]
        val cShadows = g("shadows") / 100f
        val cHighlights = g("highlights") / 100f
        val cWhites = g("whites") / 100f
        val cBlacks = g("blacks") / 100f
        val cMid = g("midtones") / 100f
        val cHdr = g("hdr") / 100f
        val cContrast = g("contrast") / 100f
        // zona kecerahan relatif terhadap isi foto (p99.5 -> 0,92), seperti histogram Lightroom
        val zArr = FloatArray(nS)
        for (i in 0 until nS) {
            val b = arr[i]
            zArr[i] = (oetfF(min(2f.pow(b), 1f)) + 0.25f * max(b, 0f)).coerceIn(0f, 1.5f)
        }
        val zs = zArr.copyOf()
        zs.sort()
        val zRef = max(zs[(nS * 0.995).toInt().coerceAtMost(nS - 1)], 0.35f)
        val zScale = 0.92f / zRef
        val ctFactor = if (cContrast > 0f) 0.9f else 0.5f
        val dArr = FloatArray(nS)
        for (i in 0 until nS) {
            val b = arr[i]
            val z = (zArr[i] * zScale).coerceIn(0f, 1.5f)
            val wB = 1f - smooth(z, 0.02f, 0.16f)
            val wS = smooth(z, 0.04f, 0.2f) * (1f - smooth(z, 0.35f, 0.6f))
            val wM = smooth(z, 0.2f, 0.4f) * (1f - smooth(z, 0.6f, 0.8f))
            val wH = smooth(z, 0.5f, 0.75f) * (1f - 0.5f * smooth(z, 1.0f, 1.4f))
            val wW = smooth(z, 0.72f, 1.02f)
            var d = 2.5f * cShadows * wS + 2.5f * cHighlights * wH + 1.5f * cWhites * wW + 2.0f * cBlacks * wB + 1.5f * cMid * wM
            d += -0.65f * cHdr * (b - med)
            d += ctFactor * cContrast * (b + 2.4739312f)     // pivot: abu-abu 18% (log2 0,18 = -2,474)
            dArr[i] = d.coerceIn(-6f, 6f)
        }
        val dS = Mat(sh, sw, CvType.CV_32FC1)
        dS.put(0, 0, dArr)
        val dF = Mat()
        Imgproc.resize(dS, dF, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
        dS.release()
        val bF = Mat()
        Imgproc.resize(baseS, bF, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_CUBIC)
        baseS.release()
        val blurS = Mat()
        Imgproc.GaussianBlur(logL, blurS, Size(0.0, 0.0), max(0.8, 2.5 * sc))

        val gm = max(0f, 1f + 1.5f * g("clarity") / 100f + 0.35f * cHdr)
        val gt = max(0f, 1f + 1.5f * g("texture") / 100f)
        run {
            var lb: FloatArray? = null
            var bb: FloatArray? = null
            var db: FloatArray? = null
            var sb: FloatArray? = null
            var rb: FloatArray? = null
            var y0 = 0
            while (y0 < h) {
                val rows = min(BLOCK, h - y0)
                lb = rd(logL, y0, rows, 1, lb)
                bb = rd(bF, y0, rows, 1, bb)
                db = rd(dF, y0, rows, 1, db)
                sb = rd(blurS, y0, rows, 1, sb)
                rb = rd(lin, y0, rows, 3, rb)
                val l = lb!!
                val bs = bb!!
                val ds = db!!
                val ss = sb!!
                val rgb = rb!!
                for (q in 0 until rows * w) {
                    val dd = ds[q]
                    val gmap = 1f + 0.30f * dd.coerceIn(-3f, 0f).let { -it } + 0.12f * dd.coerceIn(0f, 3f)
                    val newL = bs[q] + dd + (ss[q] - bs[q]) * gm * gmap + (l[q] - ss[q]) * gt * (1f + 0.5f * (gmap - 1f))
                    val ratio = exp(LN2.toFloat() * (newL - l[q]))
                    rgb[3 * q] *= ratio
                    rgb[3 * q + 1] *= ratio
                    rgb[3 * q + 2] *= ratio
                }
                lin.put(y0, 0, rgb)
                y0 += rows
            }
        }
        logL.release()
        bF.release()
        dF.release()
        blurS.release()

        // 3. bahu highlight + kurva gaya + warna
        val enc = colorStage(lin, w, h, p, if (camStyle) buildCamLuts(src.camResp!!) else null)
        lin.release()

        // 4. detail
        return detailStage(enc, p, sc)
    }

    private fun dehaze(lin: Mat, amt: Float, sc: Double): Mat {
        val w = lin.cols()
        val h = lin.rows()
        val sw = max(16, w / 4)
        val sh = max(12, h / 4)
        val ch = ArrayList<Mat>()
        Core.split(lin, ch)
        val mn = Mat()
        Core.min(ch[0], ch[1], mn)
        Core.min(mn, ch[2], mn)
        val mx = Mat()
        Core.max(ch[0], ch[1], mx)
        Core.max(mx, ch[2], mx)
        for (c in ch) c.release()
        val mnS = Mat()
        Imgproc.resize(mn, mnS, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        mn.release()
        val mxS = Mat()
        Imgproc.resize(mx, mxS, Size(sw.toDouble(), sh.toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        mx.release()
        val r = max(2, (6 * sc).toInt())
        val ker = Mat.ones(2 * r + 1, 2 * r + 1, CvType.CV_8U)
        val dcS = Mat()
        Imgproc.erode(mnS, dcS, ker)
        ker.release()
        mnS.release()
        Imgproc.GaussianBlur(dcS, dcS, Size(0.0, 0.0), max(1.0, 3 * sc))
        val dc = Mat()
        Imgproc.resize(dcS, dc, Size(w.toDouble(), h.toDouble()), 0.0, 0.0, Imgproc.INTER_LINEAR)
        dcS.release()
        val n = sw * sh
        val arr = FloatArray(n)
        mxS.get(0, 0, arr)
        mxS.release()
        arr.sort()
        val a = arr[(n * 0.995).toInt().coerceAtMost(n - 1)].coerceIn(0.4f, 3.0f)
        var rb: FloatArray? = null
        var db: FloatArray? = null
        var y0 = 0
        while (y0 < h) {
            val rows = min(BLOCK, h - y0)
            rb = rd(lin, y0, rows, 3, rb)
            db = rd(dc, y0, rows, 1, db)
            val rgb = rb!!
            val d = db!!
            for (q in 0 until rows * w) {
                if (amt > 0f) {
                    val tt = (1f - 0.9f * amt * d[q] / a).coerceIn(0.25f, 1f)
                    for (c in 0..2) rgb[3 * q + c] = max((rgb[3 * q + c] - a) / tt + a, 0f)
                } else {
                    val s = -amt * 0.5f
                    for (c in 0..2) rgb[3 * q + c] = rgb[3 * q + c] * (1f - s) + 0.12f * s
                }
            }
            lin.put(y0, 0, rgb)
            y0 += rows
        }
        dc.release()
        return lin
    }

    // --- konversi warna OKLab ---
    private fun gamutMap(r: Float, g: Float, b: Float, yl: Float, out: FloatArray) {
        var rr = r
        var gg = g
        var bb = b
        val mn = min(rr, min(gg, bb))
        if (mn < 0f) {
            val t = yl / max(yl - mn, 1e-9f)
            rr = yl + (rr - yl) * t
            gg = yl + (gg - yl) * t
            bb = yl + (bb - yl) * t
        }
        val mx = max(rr, max(gg, bb))
        if (mx > 1f) {
            val t = ((1f - yl) / max(mx - yl, 1e-9f)).coerceIn(0f, 1f)
            rr = yl + (rr - yl) * t
            gg = yl + (gg - yl) * t
            bb = yl + (bb - yl) * t
        }
        out[0] = rr
        out[1] = gg
        out[2] = bb
    }

    private fun cbrtF(x: Float): Float = Math.cbrt(x.toDouble()).toFloat()

    private fun colorStage(lin: Mat, w: Int, h: Int, p: Map<String, Float>, cam: Array<FloatArray>?): Mat {
        fun g(k: String): Float = p[k] ?: DevelopParams.byKey.getValue(k).def
        val styleIdx = g("style").toInt()
        val styleTable = buildStyleLut(if (styleIdx > 3) 0 else styleIdx.coerceIn(0, 3))
        val eotfLut = FloatArray(4097) { eotfF(it / 4096f) }
        val oetfLut = FloatArray(8193) { oetfF(it / 8192f) }

        // parameter warna
        val nB = DevelopParams.BANDS.size
        val hueB = FloatArray(nB) { g("hue_" + DevelopParams.BANDS[it].first) / 100f * 30f }
        val satB = FloatArray(nB) { g("sat_" + DevelopParams.BANDS[it].first) / 100f }
        val lumB = FloatArray(nB) { g("lum_" + DevelopParams.BANDS[it].first) / 100f * 0.20f }
        var hasHsl = false
        for (i in 0 until nB) if (hueB[i] != 0f || satB[i] != 0f || lumB[i] != 0f) hasHsl = true
        val cen = FloatArray(nB) { DevelopParams.BANDS[it].third }
        val vib = g("vibrance") / 100f
        val sat = g("saturation") / 100f
        val shDamp = 0.9f * g("shadow_chroma") / 100f
        val hlNeu = 0.9f * g("hl_neutral") / 100f
        val bal = g("grade_balance") / 100f
        val tsh = 0.35f - 0.15f * bal
        val thi = 0.65f - 0.15f * bal
        val gSat = floatArrayOf(g("grade_sh_sat") / 100f * 0.05f, g("grade_mid_sat") / 100f * 0.05f, g("grade_hi_sat") / 100f * 0.05f)
        val gHue = floatArrayOf(
            Math.toRadians(g("grade_sh_hue").toDouble()).toFloat(),
            Math.toRadians(g("grade_mid_hue").toDouble()).toFloat(),
            Math.toRadians(g("grade_hi_hue").toDouble()).toFloat()
        )
        val hasGrade = gSat[0] > 0f || gSat[1] > 0f || gSat[2] > 0f
        val c45 = cos(Math.toRadians(45.0)).toFloat()
        val s45 = sin(Math.toRadians(45.0)).toFloat()
        val wts = FloatArray(nB)
        val tmp = FloatArray(3)

        val enc = Mat(h, w, CvType.CV_32FC3)
        var rb: FloatArray? = null
        var y0 = 0
        while (y0 < h) {
            val rows = min(BLOCK, h - y0)
            rb = rd(lin, y0, rows, 3, rb)
            val px = rb!!
            for (q in 0 until rows * w) {
                val r = px[3 * q]
                val gr = px[3 * q + 1]
                val b = px[3 * q + 2]
                var y = 0.2126f * r + 0.7152f * gr + 0.0722f * b
                if (y < 1e-7f) y = 1e-7f
                if (cam != null) {
                    // kurva kamera per kanal: mengembalikan kontras dan saturasi render kamera yang hilang saat respons dilinearkan
                    tmp[0] = lut(eotfLut, camLut(cam[0], camShoulder(r) * CAM_GAIN), 4096)
                    tmp[1] = lut(eotfLut, camLut(cam[1], camShoulder(gr) * CAM_GAIN), 4096)
                    tmp[2] = lut(eotfLut, camLut(cam[2], camShoulder(b) * CAM_GAIN), 4096)
                } else {
                    val ysh = if (y < 0.6f) y else 0.6f + 0.4f * (1f - exp(-(y - 0.6f) / 0.4f))
                    val e = lut(styleTable, ysh, 4096)
                    val yt = lut(eotfLut, e, 4096)
                    val kk = yt / y
                    gamutMap(r * kk, gr * kk, b * kk, yt, tmp)
                }

                // ke OKLab
                val rr = max(tmp[0], 0f)
                val gg = max(tmp[1], 0f)
                val bb = max(tmp[2], 0f)
                val l_ = cbrtF(0.4122214708f * rr + 0.5363325363f * gg + 0.0514459929f * bb)
                val m_ = cbrtF(0.2119034982f * rr + 0.6806995451f * gg + 0.1073969566f * bb)
                val s_ = cbrtF(0.0883024619f * rr + 0.2817188376f * gg + 0.6299787005f * bb)
                val bigL = 0.2104542553f * l_ + 0.7936177850f * m_ - 0.0040720468f * s_
                val a0 = 1.9779984951f * l_ - 2.4285922050f * m_ + 0.4505937099f * s_
                val b0 = 0.0259040371f * l_ + 0.7827717662f * m_ - 0.8086757660f * s_
                val c0 = sqrt(a0 * a0 + b0 * b0) + 1e-9f
                val cf = smooth(c0, 0.005f, 0.04f)

                var ang = atan2(b0, a0)
                var cNew = c0
                var lNew = bigL
                if (hasHsl) {
                    var hd = Math.toDegrees(ang.toDouble()).toFloat()
                    if (hd < 0f) hd += 360f
                    var sumW = 0f
                    for (i in 0 until nB) {
                        var dd = abs(hd - cen[i])
                        if (dd > 180f) dd = 360f - dd
                        val wv = exp(-0.5f * (dd / 26f) * (dd / 26f))
                        wts[i] = wv
                        sumW += wv
                    }
                    var hs = 0f
                    var sg = 0f
                    var ls = 0f
                    if (sumW > 1e-9f) {
                        for (i in 0 until nB) {
                            val nw = wts[i] / sumW
                            hs += nw * hueB[i]
                            sg += nw * satB[i]
                            ls += nw * lumB[i]
                        }
                    }
                    ang += Math.toRadians((hs * cf).toDouble()).toFloat()
                    cNew *= max(0f, 1f + sg * cf * 1.2f)
                    lNew += ls * min(1f, c0 / 0.1f)
                }
                val skin = 1f - 0.5f * smooth((a0 * c45 + b0 * s45) / c0, 0.7f, 0.95f)
                cNew *= 1f + vib * (1f - min(c0 / 0.25f, 1f)) * skin
                cNew *= 1f + sat
                if (cNew < 0f) cNew = 0f
                cNew *= 1f - shDamp * (1f - smooth(bigL, 0.08f, 0.35f))
                cNew *= 1f - hlNeu * smooth(bigL, 0.9f, 0.99f)
                var a2 = cNew * cos(ang)
                var b2 = cNew * sin(ang)
                if (hasGrade) {
                    val wS = 1f - smooth(bigL, tsh - 0.2f, tsh + 0.2f)
                    val wH = smooth(bigL, thi - 0.2f, thi + 0.2f)
                    val wM = (1f - wS - wH).coerceIn(0f, 1f)
                    val zw = floatArrayOf(wS, wM, wH)
                    for (z in 0..2) {
                        if (gSat[z] > 0f) {
                            a2 += gSat[z] * cos(gHue[z]) * zw[z]
                            b2 += gSat[z] * sin(gHue[z]) * zw[z]
                        }
                    }
                }
                // kembali ke RGB linear
                val l2 = lNew + 0.3963377774f * a2 + 0.2158037573f * b2
                val m2 = lNew - 0.1055613458f * a2 - 0.0638541728f * b2
                val s2 = lNew - 0.0894841775f * a2 - 1.2914855480f * b2
                val l3 = l2 * l2 * l2
                val m3 = m2 * m2 * m2
                val s3 = s2 * s2 * s2
                val ro = 4.0767416621f * l3 - 3.3077115913f * m3 + 0.2309699292f * s3
                val go = -1.2684380046f * l3 + 2.6097574011f * m3 - 0.3413193965f * s3
                val bo = -0.0041960863f * l3 - 0.7034186147f * m3 + 1.7076147010f * s3
                val yo = (0.2126f * ro + 0.7152f * go + 0.0722f * bo).coerceIn(0f, 1f)
                gamutMap(ro, go, bo, yo, tmp)
                px[3 * q] = lut(oetfLut, tmp[0], 8192)
                px[3 * q + 1] = lut(oetfLut, tmp[1], 8192)
                px[3 * q + 2] = lut(oetfLut, tmp[2], 8192)
            }
            enc.put(y0, 0, px)
            y0 += rows
        }
        return enc
    }

    private fun detailStage(enc: Mat, p: Map<String, Float>, sc: Double): Mat {
        fun g(k: String): Float = p[k] ?: DevelopParams.byKey.getValue(k).def
        val w = enc.cols()
        val h = enc.rows()
        val ycc = Mat()
        Imgproc.cvtColor(enc, ycc, Imgproc.COLOR_RGB2YCrCb)
        enc.release()
        val ch = ArrayList<Mat>()
        Core.split(ycc, ch)
        ycc.release()
        var yD = ch[0]
        val nl = g("nr_luma") / 100f
        if (nl > 0f) {
            val t = Mat()
            Imgproc.bilateralFilter(yD, t, 5, 0.01 + 0.06 * nl, 1.5 + 1.5 * nl)
            yD.release()
            yD = t
        }
        val yg = Mat()
        Imgproc.GaussianBlur(yD, yg, Size(0.0, 0.0), 0.8)

        // derau warna (guided, dipandu luma)
        val nc = g("nr_chroma") / 100f
        var cr = ch[1]
        var cb = ch[2]
        if (nc > 0f) {
            val gx = Mat()
            val gy = Mat()
            Imgproc.Sobel(yg, gx, CvType.CV_32F, 1, 0)
            Imgproc.Sobel(yg, gy, CvType.CV_32F, 0, 1)
            val mag = Mat()
            Core.magnitude(gx, gy, mag)
            gx.release()
            gy.release()
            Imgproc.GaussianBlur(mag, mag, Size(0.0, 0.0), 1.5)
            val cd = g("chroma_detail") / 100f
            val kk = 1.6f - 1.2f * cd
            val wc = Mat(h, w, CvType.CV_32FC1)
            var mb: FloatArray? = null
            var yb: FloatArray? = null
            var ob: FloatArray? = null
            var y0 = 0
            while (y0 < h) {
                val rows = min(BLOCK, h - y0)
                mb = rd(mag, y0, rows, 1, mb)
                yb = rd(yD, y0, rows, 1, yb)
                ob = if (ob != null && ob.size == rows * w) ob else FloatArray(rows * w)
                val m = mb!!
                val yv = yb!!
                val o = ob!!
                for (q in 0 until rows * w) {
                    val edge = smooth(m[q], 0.02f * kk, 0.10f * kk)
                    val dark = 1f - smooth(yv[q], 0.10f, 0.40f)
                    o[q] = ((dark * (1f - edge) + (1f - dark) * (1f - edge) * 0.55f).coerceIn(0f, 1f)) * nc
                }
                wc.put(y0, 0, o)
                y0 += rows
            }
            mag.release()
            val r1 = max(1, Math.round(3 * sc).toInt())
            val r2 = max(2, Math.round(9 * sc).toInt())
            val crm = Mat()
            val cbm = Mat()
            Core.subtract(cr, Scalar(0.5), crm)
            Core.subtract(cb, Scalar(0.5), cbm)
            val crF = guided(yg, crm, r1, 2.5e-4)
            val crC = guided(yg, crm, r2, 2.5e-3)
            val cbF = guided(yg, cbm, r1, 2.5e-4)
            val cbC = guided(yg, cbm, r2, 2.5e-3)
            crm.release()
            cbm.release()
            val crO = Mat(h, w, CvType.CV_32FC1)
            val cbO = Mat(h, w, CvType.CV_32FC1)
            var a1: FloatArray? = null
            var a2: FloatArray? = null
            var a3: FloatArray? = null
            var a4: FloatArray? = null
            var a5: FloatArray? = null
            y0 = 0
            while (y0 < h) {
                val rows = min(BLOCK, h - y0)
                a1 = rd(crF, y0, rows, 1, a1)
                a2 = rd(crC, y0, rows, 1, a2)
                a3 = rd(cbF, y0, rows, 1, a3)
                a4 = rd(cbC, y0, rows, 1, a4)
                a5 = rd(wc, y0, rows, 1, a5)
                val f1 = a1!!
                val c1 = a2!!
                val f2 = a3!!
                val c2 = a4!!
                val wv = a5!!
                for (q in 0 until rows * w) {
                    f1[q] = f1[q] * (1f - wv[q]) + c1[q] * wv[q] + 0.5f
                    f2[q] = f2[q] * (1f - wv[q]) + c2[q] * wv[q] + 0.5f
                }
                crO.put(y0, 0, f1)
                cbO.put(y0, 0, f2)
                y0 += rows
            }
            for (m in arrayOf(crF, crC, cbF, cbC, wc)) m.release()
            cr.release()
            cb.release()
            cr = crO
            cb = cbO
        }

        // penajaman
        val sa = g("sharp_amount") / 100f * 1.3f
        var yOut = yD
        if (sa > 0f) {
            val sg = max(0.3, g("sharp_radius") * sc)
            val det = g("sharp_detail") / 100f
            val mk = g("sharp_mask") / 100f
            val blur = Mat()
            Imgproc.GaussianBlur(yD, blur, Size(0.0, 0.0), sg)
            val gx = Mat()
            val gy = Mat()
            Imgproc.Sobel(yD, gx, CvType.CV_32F, 1, 0)
            Imgproc.Sobel(yD, gy, CvType.CV_32F, 0, 1)
            val eg = Mat()
            Core.magnitude(gx, gy, eg)
            gx.release()
            gy.release()
            Imgproc.GaussianBlur(eg, eg, Size(0.0, 0.0), 1.0 * sc + 0.5)
            val thr = 0.004f + 0.02f * (1f - det)
            yOut = Mat(h, w, CvType.CV_32FC1)
            var yb: FloatArray? = null
            var bb: FloatArray? = null
            var eb: FloatArray? = null
            var y0 = 0
            while (y0 < h) {
                val rows = min(BLOCK, h - y0)
                yb = rd(yD, y0, rows, 1, yb)
                bb = rd(blur, y0, rows, 1, bb)
                eb = rd(eg, y0, rows, 1, eb)
                val yv = yb!!
                val bl = bb!!
                val ev = eb!!
                val o = FloatArray(rows * w)
                for (q in 0 until rows * w) {
                    val d1 = yv[q] - bl[q]
                    val gate = smooth(abs(d1), thr * 0.5f, thr * 2f)
                    val mask = (1f - mk) + mk * smooth(ev[q], 0.01f, 0.06f)
                    val v = yv[q] + d1.coerceIn(-0.08f, 0.08f) * sa * gate * mask
                    o[q] = v.coerceIn(0f, 1f)
                }
                yOut.put(y0, 0, o)
                y0 += rows
            }
            blur.release()
            eg.release()
            yD.release()
        }
        yg.release()
        val merged = Mat()
        Core.merge(listOf(yOut, cr, cb), merged)
        yOut.release()
        cr.release()
        cb.release()
        val rgb = Mat()
        Imgproc.cvtColor(merged, rgb, Imgproc.COLOR_YCrCb2RGB)
        merged.release()
        // Scalar(1.0) saja = (1,0,0,0): pada Mat 3 kanal itu menjepit G dan B ke 0 (penyebab hasil merah di v0.16)
        Core.max(rgb, Scalar(0.0, 0.0, 0.0), rgb)
        Core.min(rgb, Scalar(1.0, 1.0, 1.0), rgb)
        return rgb
    }

    /** Vinyet, grain, dither (opsional) pada hasil render. In-place. */
    fun finish(rgb: Mat, p: Map<String, Float>, dither: Boolean) {
        fun g(k: String): Float = p[k] ?: DevelopParams.byKey.getValue(k).def
        val vg = g("vignette") / 100f
        val feather = g("vignette_feather") / 100f
        val grain = g("grain") / 100f * 0.04f
        if (abs(vg) < 0.001f && grain <= 0f && !dither) return
        val w = rgb.cols()
        val h = rgb.rows()
        val mid = 0.25f + 0.5f * (1f - feather)
        val rnd = java.util.Random(12345L)
        var rb: FloatArray? = null
        var y0 = 0
        while (y0 < h) {
            val rows = min(BLOCK, h - y0)
            rb = rd(rgb, y0, rows, 3, rb)
            val px = rb!!
            for (yy in 0 until rows) {
                val ny = ((y0 + yy) - h / 2f) / (h / 2f)
                for (x in 0 until w) {
                    val q = (yy * w + x) * 3
                    var f = 1f
                    if (abs(vg) >= 0.001f) {
                        val nx = (x - w / 2f) / (w / 2f)
                        val rn = sqrt(nx * nx + ny * ny) / 1.4142135f
                        f = 1f + vg * 0.9f * smooth(rn, mid, 1f)
                    }
                    var noise = 0f
                    if (grain > 0f) noise += (rnd.nextGaussian().toFloat()) * grain
                    if (dither) noise += (rnd.nextFloat() - 0.5f) * (0.8f / 255f)
                    px[q] = (px[q] * f + noise).coerceIn(0f, 1f)
                    px[q + 1] = (px[q + 1] * f + noise).coerceIn(0f, 1f)
                    px[q + 2] = (px[q + 2] * f + noise).coerceIn(0f, 1f)
                }
            }
            rgb.put(y0, 0, px)
            y0 += rows
        }
    }

    // ----------------------------------------------------------------- keluaran

    private fun rotateByOrientation(m: Mat, orientation: Int): Mat {
        val code = when (orientation) {
            6 -> Core.ROTATE_90_CLOCKWISE
            3 -> Core.ROTATE_180
            8 -> Core.ROTATE_90_COUNTERCLOCKWISE
            else -> -1
        }
        if (code < 0) return m
        val r = Mat()
        Core.rotate(m, r, code)
        m.release()
        return r
    }

    /** CV_32FC3 RGB 0..1 -> Bitmap (diputar sesuai orientasi). Merilis rgb. */
    fun toBitmap(rgb: Mat, orientation: Int): Bitmap {
        val m8 = Mat()
        rgb.convertTo(m8, CvType.CV_8UC3, 255.0)
        rgb.release()
        val rot = rotateByOrientation(m8, orientation)
        val bmp = Bitmap.createBitmap(rot.cols(), rot.rows(), Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rot, bmp)
        rot.release()
        return bmp
    }

    /** JPEG 8-bit. Merilis rgb. */
    fun encodeJpeg(rgb: Mat, orientation: Int, quality: Int): ByteArray {
        val m8 = Mat()
        rgb.convertTo(m8, CvType.CV_8UC3, 255.0)
        rgb.release()
        val rot = rotateByOrientation(m8, orientation)
        val bgr = Mat()
        Imgproc.cvtColor(rot, bgr, Imgproc.COLOR_RGB2BGR)
        rot.release()
        val buf = MatOfByte()
        Imgcodecs.imencode(".jpg", bgr, buf, MatOfInt(Imgcodecs.IMWRITE_JPEG_QUALITY, quality))
        bgr.release()
        val bytes = buf.toArray()
        buf.release()
        return bytes
    }

    /** PNG 16-bit. Merilis rgb. */
    fun encodePng16(rgb: Mat, orientation: Int): ByteArray {
        val m16 = Mat()
        rgb.convertTo(m16, CvType.CV_16UC3, 65535.0)
        rgb.release()
        val rot = rotateByOrientation(m16, orientation)
        val bgr = Mat()
        Imgproc.cvtColor(rot, bgr, Imgproc.COLOR_RGB2BGR)
        rot.release()
        val buf = MatOfByte()
        Imgcodecs.imencode(".png", bgr, buf)
        bgr.release()
        val bytes = buf.toArray()
        buf.release()
        return bytes
    }
}
