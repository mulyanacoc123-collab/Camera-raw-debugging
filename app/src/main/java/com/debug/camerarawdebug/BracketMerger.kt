package com.debug.camerarawdebug

import org.opencv.core.Core
import org.opencv.core.CvException
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.core.TermCriteria
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.min

/**
 * Merge bracket RAW10 -> DNG linear 16-bit (rentang cahaya lebar, warna tetap di ruang kamera).
 * Mengikuti alur yang diuji di Python (v0.14.1 uji 5 frame):
 *   black level per posisi 2x2 -> demosaic EA -> alignment ECC affine terhadap frame tengah (piramida)
 *   -> bobot = validitas (turun mulus antara 80% dan 95% white level, di-erode dan di-blur) x waktu eksposur
 *   -> rata-rata berbobot di domain linear. Frame tergelap punya bobot minimum agar piksel yang jenuh di semua
 *   frame tidak menjadi lubang hitam.
 * Diproses frame demi frame (akumulator num/den) agar memori native tetap sekitar 350 MB untuk 3200x2400.
 */
object BracketMerger {

    class Frame(
        val bayer: ShortArray,           // w*h, nilai mentah 0..1023 (RAW10 tak-terpak)
        val w: Int,
        val h: Int,
        val black: IntArray,             // 4 nilai, urutan baris-demi-baris pola 2x2
        val white: Int,
        val cfa: Int,                    // 0=RGGB 1=GRBG 2=GBRG 3=BGGR
        val expNs: Long,
        val iso: Int,
        val neutral: DoubleArray?,       // AsShotNeutral frame ini (R,G,B)
        val colorMatrix: DoubleArray?,   // ColorMatrix1 dari HAL (XYZ -> kamera), 9 nilai
        val illuminant: Int,
        val orientation: Int
    )

    class Result(val ok: Boolean, val message: String)

    /** Matriks hasil kalibrasi layar v2 untuk OnePlus 8 ultrawide (kamera yang sudah dinormalisasi netral -> sRGB linear). */
    val CALIB_M_V2 = doubleArrayOf(
        1.3678066921, -0.3709683636, 0.0031616715,
        -0.2493894195, 1.6600430635, -0.4106536440,
        -0.0176311701, -0.3473141129, 1.3649452829
    )

    internal val XYZ2SRGB = doubleArrayOf(
        3.2404542, -1.5371385, -0.4985314,
        -0.9692660, 1.8760108, 0.0415560,
        0.0556434, -0.2040259, 1.0572252
    )

    private fun smooth(x: Float, a: Float, b: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    internal fun matMul(a: DoubleArray, b: DoubleArray): DoubleArray {
        val r = DoubleArray(9)
        for (i in 0 until 3) for (j in 0 until 3) {
            var s = 0.0
            for (k in 0 until 3) s += a[i * 3 + k] * b[k * 3 + j]
            r[i * 3 + j] = s
        }
        return r
    }

    internal fun matInv(m: DoubleArray): DoubleArray {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        require(abs(det) > 1e-12) { "Matriks warna singular" }
        val s = 1.0 / det
        return doubleArrayOf(
            (e * i - f * h) * s, (c * h - b * i) * s, (b * f - c * e) * s,
            (f * g - d * i) * s, (a * i - c * g) * s, (c * d - a * f) * s,
            (d * h - e * g) * s, (b * g - a * h) * s, (a * e - b * d) * s
        )
    }

    private fun demosaic(f: Frame): Mat {
        val w = f.w
        val h = f.h
        val scaled = ShortArray(w * h)
        // kurangi black level per posisi 2x2, +64 agar nilai negatif kecil tidak terpotong, x32 untuk presisi demosaic 16-bit
        for (y in 0 until h) {
            val by = (y and 1) * 2
            val row = y * w
            for (x in 0 until w) {
                val v = (f.bayer[row + x].toInt() - f.black[by + (x and 1)] + 64) * 32
                scaled[row + x] = (if (v < 0) 0 else if (v > 65535) 65535 else v).toShort()
            }
        }
        val bayerMat = Mat(h, w, CvType.CV_16UC1)
        bayerMat.put(0, 0, scaled)
        val code = when (f.cfa) {
            1 -> Imgproc.COLOR_BayerGB2RGB_EA   // GRBG
            2 -> Imgproc.COLOR_BayerGR2RGB_EA   // GBRG
            3 -> Imgproc.COLOR_BayerRG2RGB_EA   // BGGR
            else -> Imgproc.COLOR_BayerBG2RGB_EA // RGGB
        }
        val rgb16 = Mat()
        Imgproc.cvtColor(bayerMat, rgb16, code)
        bayerMat.release()
        val rgbf = Mat()
        rgb16.convertTo(rgbf, CvType.CV_32FC3, 1.0 / 32.0, -64.0)
        rgb16.release()
        return rgbf
    }

    /** Fitur untuk alignment: kanal G pada setengah resolusi, dinormalkan eksposur, sqrt(max(blur,0)+4). */
    private fun features(rgb: Mat, expRatio: Double): Mat {
        val g = Mat()
        Core.extractChannel(rgb, g, 1)
        val half = Mat()
        Imgproc.resize(g, half, Size((rgb.cols() / 2).toDouble(), (rgb.rows() / 2).toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        g.release()
        val sc = Mat()
        half.convertTo(sc, CvType.CV_32F, 1.0 / expRatio, 0.0)
        half.release()
        Imgproc.GaussianBlur(sc, sc, Size(0.0, 0.0), 1.0)
        Core.max(sc, Scalar(0.0), sc)
        Core.add(sc, Scalar(4.0), sc)
        Core.sqrt(sc, sc)
        return sc
    }

    private fun scaleTranslation(warp: Mat, factor: Float) {
        val t = FloatArray(1)
        warp.get(0, 2, t)
        warp.put(0, 2, floatArrayOf(t[0] * factor))
        warp.get(1, 2, t)
        warp.put(1, 2, floatArrayOf(t[0] * factor))
    }

    /**
     * ECC affine bertingkat (1/8, 1/4, 1/2 resolusi penuh). Hasil: matriks 2x3 dalam koordinat RESOLUSI PENUH
     * (terjemahan dikali 2 dari koordinat 1/2-resolusi), atau null bila ECC gagal.
     */
    internal fun alignWarp(refFeat: Mat, curFeat: Mat): Mat? {
        val warp = Mat.eye(2, 3, CvType.CV_32F)
        val levels = doubleArrayOf(0.25, 0.5, 1.0)   // relatif terhadap fitur setengah-resolusi
        for (i in levels.indices) {
            val s = levels[i]
            val r = Mat()
            val c = Mat()
            Imgproc.resize(refFeat, r, Size(), s, s, Imgproc.INTER_AREA)
            Imgproc.resize(curFeat, c, Size(), s, s, Imgproc.INTER_AREA)
            if (i > 0) scaleTranslation(warp, 2f)
            var failed = false
            try {
                Video.findTransformECC(
                    r, c, warp, Video.MOTION_AFFINE,
                    TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 60, 1e-5), Mat(), 5
                )
            } catch (e: CvException) {
                failed = true
            }
            r.release()
            c.release()
            if (failed) {
                warp.release()
                return null
            }
        }
        scaleTranslation(warp, 2f)    // koordinat 1/2-resolusi -> resolusi penuh
        return warp
    }

    private fun readBlock(m: Mat, y0: Int, rows: Int, ch: Int, buf: FloatArray): FloatArray {
        val need = rows * m.cols() * ch
        val b = if (buf.size == need) buf else FloatArray(need)
        m.get(y0, 0, b)
        return b
    }

    fun merge(
        frames: List<Frame>,
        calibMatrix: DoubleArray?,          // null -> pakai ColorMatrix1 dari HAL
        make: String,
        model: String,
        software: String,
        os: OutputStream,
        log: (String) -> Unit
    ): Result {
        if (frames.size < 2) return Result(false, "Butuh minimal 2 frame")
        val f0 = frames[0]
        val w = f0.w
        val h = f0.h
        for (f in frames) {
            if (f.w != w || f.h != h || f.cfa != f0.cfa || f.white != f0.white) return Result(false, "Ukuran/pola frame tidak seragam")
            if (f.expNs <= 0L) return Result(false, "Waktu eksposur frame tidak diketahui; merge dibatalkan")
        }
        val n = frames.size
        val t = DoubleArray(n) { frames[it].expNs / 1e9 }
        var darkest = 0
        for (i in 1 until n) if (t[i] < t[darkest]) darkest = i
        val tC = t[0]
        val rMax = tC / t[darkest]
        val blackMean = f0.black.average()
        val wl = (f0.white - blackMean).toFloat()
        log("waktu eksposur (s): ${t.joinToString(", ") { String.format("%.4f", it) }} | tergelap = frame ${darkest + 1} | white=$wl DN")

        val num = Mat(h, w, CvType.CV_32FC3, Scalar(0.0, 0.0, 0.0))
        val den = Mat(h, w, CvType.CV_32FC1, Scalar(0.0))
        val kernel = Mat.ones(5, 5, CvType.CV_8U)
        var refFeat: Mat? = null
        val blockRows = 80
        var okFrames = 0

        try {
            for (k in 0 until n) {
                log("frame ${k + 1}/$n: demosaic")
                var al = demosaic(frames[k])
                if (k == 0) {
                    refFeat = features(al, 1.0)
                } else {
                    val cur = features(al, t[k] / tC)
                    val warp = alignWarp(refFeat!!, cur)
                    cur.release()
                    if (warp == null) {
                        log("frame ${k + 1}: alignment ECC gagal, frame dilewati")
                        al.release()
                        continue
                    }
                    val tx = FloatArray(1)
                    val ty = FloatArray(1)
                    warp.get(0, 2, tx)
                    warp.get(1, 2, ty)
                    log("frame ${k + 1}: geser (${String.format("%.2f", tx[0])}, ${String.format("%.2f", ty[0])}) px resolusi penuh")
                    val warped = Mat()
                    Imgproc.warpAffine(al, warped, warp, Size(w.toDouble(), h.toDouble()),
                        Imgproc.INTER_LINEAR + Imgproc.WARP_INVERSE_MAP, Core.BORDER_REFLECT)
                    warp.release()
                    al.release()
                    al = warped
                }

                // validitas mentah per piksel -> erode 5x5 -> blur 1,5
                val valid = Mat(h, w, CvType.CV_32FC1)
                var y0 = 0
                var rbuf = FloatArray(blockRows * w * 3)
                var vbuf = FloatArray(blockRows * w)
                while (y0 < h) {
                    val rows = min(blockRows, h - y0)
                    rbuf = readBlock(al, y0, rows, 3, rbuf)
                    if (vbuf.size != rows * w) vbuf = FloatArray(rows * w)
                    for (p in 0 until rows * w) {
                        val r = rbuf[3 * p]
                        val g = rbuf[3 * p + 1]
                        val b = rbuf[3 * p + 2]
                        val mx = (if (r > g) (if (r > b) r else b) else (if (g > b) g else b)) / wl
                        vbuf[p] = 1f - smooth(mx, 0.80f, 0.95f)
                    }
                    valid.put(y0, 0, vbuf)
                    y0 += rows
                }
                val v2 = Mat()
                Imgproc.erode(valid, v2, kernel)
                valid.release()
                Imgproc.GaussianBlur(v2, v2, Size(0.0, 0.0), 1.5)

                // akumulasi: num += v * x ; den += v * t   (bobot v*t, nilai x/t -> v*x)
                val tk = t[k].toFloat()
                val floorV = if (k == darkest) 1e-4f else 0f
                y0 = 0
                rbuf = FloatArray(blockRows * w * 3)
                vbuf = FloatArray(blockRows * w)
                var nbuf = FloatArray(blockRows * w * 3)
                var dbuf = FloatArray(blockRows * w)
                while (y0 < h) {
                    val rows = min(blockRows, h - y0)
                    rbuf = readBlock(al, y0, rows, 3, rbuf)
                    vbuf = readBlock(v2, y0, rows, 1, vbuf)
                    nbuf = readBlock(num, y0, rows, 3, nbuf)
                    dbuf = readBlock(den, y0, rows, 1, dbuf)
                    for (p in 0 until rows * w) {
                        var v = vbuf[p]
                        if (v < floorV) v = floorV
                        nbuf[3 * p] += v * rbuf[3 * p]
                        nbuf[3 * p + 1] += v * rbuf[3 * p + 1]
                        nbuf[3 * p + 2] += v * rbuf[3 * p + 2]
                        dbuf[p] += v * tk
                    }
                    num.put(y0, 0, nbuf)
                    den.put(y0, 0, dbuf)
                    y0 += rows
                }
                v2.release()
                al.release()
                okFrames++
            }
            refFeat?.release()
            kernel.release()
            if (okFrames < 2) {
                num.release()
                den.release()
                return Result(false, "Hanya $okFrames frame yang berhasil diproses; merge dibatalkan")
            }

            // skala 16-bit: nilai maks yang mungkin = wl * rMax (satuan frame tengah)
            val toDn = tC.toFloat()                                 // merged (DN/detik) -> DN pada eksposur frame tengah
            val kScale = (63500.0 / (wl * rMax)).toFloat()          // DN frame tengah -> 16-bit
            // histogram G untuk BaselineExposure (p99.5 -> sekitar 0,95)
            val bins = 4096
            val hist = LongArray(bins)
            val gMax = (wl * rMax).toFloat()
            var y0 = 0
            var nbuf = FloatArray(blockRows * w * 3)
            var dbuf = FloatArray(blockRows * w)
            while (y0 < h) {
                val rows = min(blockRows, h - y0)
                nbuf = readBlock(num, y0, rows, 3, nbuf)
                dbuf = readBlock(den, y0, rows, 1, dbuf)
                for (p in 0 until rows * w) {
                    val g = nbuf[3 * p + 1] / dbuf[p] * toDn
                    var bi = (g / gMax * bins).toInt()
                    if (bi < 0) bi = 0
                    if (bi >= bins) bi = bins - 1
                    hist[bi]++
                }
                y0 += rows
            }
            val total = w.toLong() * h
            var acc = 0L
            var p995 = 0
            for (i in 0 until bins) {
                acc += hist[i]
                if (acc >= total * 0.995) {
                    p995 = i
                    break
                }
            }
            val p995Lin = ((p995 + 0.5) / bins * gMax / wl).coerceAtLeast(1e-4)
            val beTot = ln(0.95 / p995Lin) / ln(2.0)
            val be = (beTot - ln(kScale * wl / 65535.0) / ln(2.0)).coerceIn(-2.0, 6.0)
            log("p99.5 G = ${String.format("%.3f", p995Lin)} (relatif white), skala 16-bit x${String.format("%.2f", kScale)}, BaselineExposure ${String.format("%.2f", be)} EV, rentang merge sampai ${String.format("%.2f", rMax)}x batas frame tengah")

            // metadata warna
            val neu = f0.neutral ?: doubleArrayOf(1.0, 1.0, 1.0)
            val cm: DoubleArray
            val illum: Int
            if (calibMatrix != null) {
                // ColorMatrix1 = diag(netral) * inv(M_kalibrasi) * XYZ->sRGB ; putih D65 -> netral frame tengah
                val inv = matInv(calibMatrix)
                val dn = doubleArrayOf(neu[0], 0.0, 0.0, 0.0, neu[1], 0.0, 0.0, 0.0, neu[2])
                cm = matMul(matMul(dn, inv), XYZ2SRGB)
                illum = 21
                log("matriks warna: kalibrasi layar v2")
            } else if (f0.colorMatrix != null) {
                cm = f0.colorMatrix
                illum = f0.illuminant
                log("matriks warna: ColorMatrix1 dari HAL")
            } else {
                cm = XYZ2SRGB
                illum = 21
                log("PERINGATAN: matriks warna tidak tersedia, memakai XYZ->sRGB bawaan (warna bisa meleset)")
            }
            if (f0.neutral == null) log("PERINGATAN: AsShotNeutral tidak tersedia, memakai 1,1,1")

            val hdrBytes = MergeDngWriter.writeHeader(
                os,
                MergeDngWriter.Params(w, h, f0.orientation, make, model, software, 65535, cm, neu, illum, be)
            )
            log("header DNG ${hdrBytes} byte, menulis ${w}x$h RGB 16-bit")

            // tulis piksel: num/den * toDn * kScale -> 16-bit little-endian
            val f = toDn * kScale
            y0 = 0
            var out = ByteBuffer.allocate(blockRows * w * 6).order(ByteOrder.LITTLE_ENDIAN)
            while (y0 < h) {
                val rows = min(blockRows, h - y0)
                nbuf = readBlock(num, y0, rows, 3, nbuf)
                dbuf = readBlock(den, y0, rows, 1, dbuf)
                if (out.capacity() != rows * w * 6) out = ByteBuffer.allocate(rows * w * 6).order(ByteOrder.LITTLE_ENDIAN)
                out.clear()
                for (p in 0 until rows * w) {
                    val s = f / dbuf[p]
                    for (c in 0 until 3) {
                        var v = (nbuf[3 * p + c] * s + 0.5f).toInt()
                        if (v < 0) v = 0
                        if (v > 65535) v = 65535
                        out.putShort(v.toShort())
                    }
                }
                os.write(out.array(), 0, rows * w * 6)
                y0 += rows
            }
            os.flush()
            num.release()
            den.release()
            return Result(true, "OK: ${okFrames}/$n frame digabung")
        } catch (e: Throwable) {
            try { num.release() } catch (_: Throwable) {}
            try { den.release() } catch (_: Throwable) {}
            try { refFeat?.release() } catch (_: Throwable) {}
            throw e
        }
    }
}
