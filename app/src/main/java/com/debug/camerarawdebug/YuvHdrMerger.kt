package com.debug.camerarawdebug

import android.media.Image
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import org.opencv.photo.Photo
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Merge bracket jalur YUV (v0.17): untuk HP tanpa RAW (mis. Sony XZ2) atau bila RAW tidak dipakai.
 * Alur: YUV_420_888 -> RGB 8-bit (BT.601 full-range) -> alignment ECC affine (sama seperti merge RAW) -> kurva respons kamera
 * diperkirakan dari rasio eksposur (Debevec, OpenCV photo) -> radiance HDR -> DNG LinearRaw 16-bit.
 * Data keluaran dianggap sRGB linear: ColorMatrix1 = XYZ->sRGB, AsShotNeutral = 1,1,1, jadi editor dan Lightroom
 * membacanya tanpa koreksi warna tambahan. Kualitas dibatasi oleh 8-bit + pemrosesan ISP HP (derau, ketajaman).
 */
object YuvHdrMerger {

    class Frame(val rgb: ByteArray, val w: Int, val h: Int, val expNs: Long, val iso: Int)

    /** Salin YUV_420_888 ke RGB 8-bit interleaved (R,G,B). Image boleh ditutup setelah ini. */
    fun toFrame(image: Image, expNs: Long, iso: Int): Frame {
        val pl = YuvConverter.readPlanes(image)
        val w = pl.w
        val h = pl.h
        val out = ByteArray(w * h * 3)
        var o = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val c = YuvConverter.rgbAt(pl, x, y)
                out[o++] = (c shr 16).toByte()
                out[o++] = (c shr 8).toByte()
                out[o++] = c.toByte()
            }
        }
        return Frame(out, w, h, expNs, iso)
    }

    private fun readBlock(m: Mat, y0: Int, rows: Int, ch: Int, buf: FloatArray): FloatArray {
        val need = rows * m.cols() * ch
        val b = if (buf.size == need) buf else FloatArray(need)
        m.get(y0, 0, b)
        return b
    }

    /** Fitur alignment dari RGB 8-bit: kanal G setengah resolusi, dilinearkan kasar (gamma 2,2), dinormalkan eksposur. */
    private fun features8(rgb8: Mat, expRatio: Double): Mat {
        val g = Mat()
        Core.extractChannel(rgb8, g, 1)
        val half = Mat()
        Imgproc.resize(g, half, Size((rgb8.cols() / 2).toDouble(), (rgb8.rows() / 2).toDouble()), 0.0, 0.0, Imgproc.INTER_AREA)
        g.release()
        val f1 = Mat()
        half.convertTo(f1, CvType.CV_32F, 1.0 / 255.0, 0.0)
        half.release()
        val f2 = Mat()
        Core.pow(f1, 2.2, f2)
        f1.release()
        val sc = Mat()
        f2.convertTo(sc, CvType.CV_32F, 1000.0 / expRatio, 0.0)
        f2.release()
        Imgproc.GaussianBlur(sc, sc, Size(0.0, 0.0), 1.0)
        Core.max(sc, Scalar(0.0), sc)
        Core.add(sc, Scalar(4.0), sc)
        Core.sqrt(sc, sc)
        return sc
    }

    /** frames[0] harus frame tengah (acuan alignment). orientation = nilai EXIF 1..8. */
    fun merge(
        frames: List<Frame>,
        orientation: Int,
        make: String,
        model: String,
        software: String,
        os: OutputStream,
        log: (String) -> Unit
    ): BracketMerger.Result {
        if (frames.size < 2) return BracketMerger.Result(false, "Butuh minimal 2 frame")
        val w0 = frames[0].w
        val h0 = frames[0].h
        for (f in frames) {
            if (f.w != w0 || f.h != h0) return BracketMerger.Result(false, "Ukuran frame tidak seragam")
            if (f.expNs <= 0L || f.iso <= 0) return BracketMerger.Result(false, "ISO/waktu eksposur frame tidak diketahui; merge dibatalkan")
        }
        val n = frames.size
        val eff = DoubleArray(n) { frames[it].expNs / 1e9 * frames[it].iso / 100.0 }
        log("eksposur efektif (ISO/100 x detik): ${eff.joinToString(", ") { String.format("%.4f", it) }}")

        val src = ArrayList<Mat>()
        val aligned = ArrayList<Mat>()
        var times = Mat()
        val resp = Mat()
        val hdr = Mat()
        try {
            for (f in frames) {
                val m = Mat(h0, w0, CvType.CV_8UC3)
                m.put(0, 0, f.rgb)
                src.add(m)
            }
            log("alignment ECC affine terhadap frame 1")
            val usedEff = ArrayList<Float>()
            aligned.add(src[0])
            usedEff.add(eff[0].toFloat())
            val refFeat = features8(src[0], 1.0)
            for (k in 1 until n) {
                val cur = features8(src[k], eff[k] / eff[0])
                val warp = BracketMerger.alignWarp(refFeat, cur)
                cur.release()
                if (warp == null) {
                    log("frame ${k + 1}: alignment ECC gagal, frame dilewati")
                    src[k].release()
                    continue
                }
                val tx = FloatArray(1)
                val ty = FloatArray(1)
                warp.get(0, 2, tx)
                warp.get(1, 2, ty)
                log("frame ${k + 1}: geser (${String.format("%.2f", tx[0])}, ${String.format("%.2f", ty[0])}) px")
                val warped = Mat()
                Imgproc.warpAffine(src[k], warped, warp, Size(w0.toDouble(), h0.toDouble()),
                    Imgproc.INTER_LINEAR + Imgproc.WARP_INVERSE_MAP, Core.BORDER_REFLECT)
                warp.release()
                src[k].release()
                aligned.add(warped)
                usedEff.add(eff[k].toFloat())
            }
            refFeat.release()
            src.clear()   // src[0] kini dimiliki daftar aligned
            if (aligned.size < 2) return BracketMerger.Result(false, "Hanya ${aligned.size} frame lolos alignment; merge dibatalkan")
            val w = w0
            val h = h0
            val nUsed = aligned.size

            times.release()
            times = Mat(nUsed, 1, CvType.CV_32FC1)
            times.put(0, 0, FloatArray(nUsed) { usedEff[it] })
            log("memperkirakan kurva respons kamera (Debevec)")
            Photo.createCalibrateDebevec().process(aligned, resp, times)
            // v0.17.3: samakan kurva respons R, G, B (rata-rata geometrik). Kurva per kanal hasil estimasi berbeda beberapa persen,
            // sehingga piksel netral mendapat radiance berbeda per kanal (kemerahan di midtone terang, kebiruan di bayangan).
            val rf = FloatArray(256 * 3)
            resp.get(0, 0, rf)
            var spread = 0.0
            for (v in 0..255) {
                var s = 0.0
                var mn = Double.MAX_VALUE
                var mx = 0.0
                for (c in 0 until 3) {
                    val x = max(rf[3 * v + c].toDouble(), 1e-6)
                    s += ln(x)
                    if (x < mn) mn = x
                    if (x > mx) mx = x
                }
                if (mx / mn - 1.0 > spread) spread = mx / mn - 1.0
                val gm = exp(s / 3.0).toFloat()
                rf[3 * v] = gm
                rf[3 * v + 1] = gm
                rf[3 * v + 2] = gm
            }
            resp.put(0, 0, rf)
            log("kurva respons disamakan untuk R/G/B (selisih terbesar antar kanal sebelumnya ${String.format("%.1f", spread * 100)}%)")
            val rv = FloatArray(3)
            val sb = StringBuilder("respons (radiance relatif R/G/B):")
            for (v in intArrayOf(16, 64, 128, 192, 240)) {
                resp.get(v, 0, rv)
                sb.append(" [$v] ${String.format("%.3f", rv[0])}/${String.format("%.3f", rv[1])}/${String.format("%.3f", rv[2])}")
            }
            log(sb.toString())
            // kurva respons per kanal (radiance relatif untuk nilai piksel 0..255), dipaksa naik, untuk gaya "Kurva kamera" di editor
            val camResp = FloatArray(3 * 256)
            for (v in 0..255) {
                resp.get(v, 0, rv)
                for (c in 0 until 3) camResp[c * 256 + v] = rv[c]
            }
            for (c in 0 until 3) {
                var prev = 0f
                for (v in 0..255) {
                    var x = camResp[c * 256 + v]
                    if (!(x > prev)) x = prev * 1.0001f + 1e-6f
                    camResp[c * 256 + v] = x
                    prev = x
                }
            }

            log("menggabungkan menjadi radiance HDR")
            Photo.createMergeDebevec().process(aligned, hdr, times, resp)
            for (m in aligned) m.release()
            aligned.clear()
            if (hdr.empty() || hdr.cols() != w || hdr.rows() != h) return BracketMerger.Result(false, "Hasil merge kosong atau ukurannya tidak cocok")

            val blockRows = 80
            // lintasan 1: nilai maksimum (abaikan NaN/tak hingga)
            var maxAll = 0f
            var y0 = 0
            var buf = FloatArray(0)
            while (y0 < h) {
                val rows = min(blockRows, h - y0)
                buf = readBlock(hdr, y0, rows, 3, buf)
                for (i in 0 until rows * w * 3) {
                    val v = buf[i]
                    if (v > maxAll && v < 1e30f) maxAll = v
                }
                y0 += rows
            }
            if (!(maxAll > 0f)) return BracketMerger.Result(false, "Hasil merge tidak punya nilai positif")
            // lintasan 2: histogram G untuk BaselineExposure
            val bins = 4096
            val hist = LongArray(bins)
            y0 = 0
            while (y0 < h) {
                val rows = min(blockRows, h - y0)
                buf = readBlock(hdr, y0, rows, 3, buf)
                for (p in 0 until rows * w) {
                    val g = buf[3 * p + 1]
                    var bi = if (g >= 0f && g < 1e30f) (g / maxAll * bins).toInt() else 0
                    if (bi < 0) bi = 0
                    if (bi >= bins) bi = bins - 1
                    hist[bi]++
                }
                y0 += rows
            }
            val total = w.toLong() * h
            var acc = 0L
            var p995 = bins - 1
            for (i in 0 until bins) {
                acc += hist[i]
                if (acc >= total * 0.995) {
                    p995 = i
                    break
                }
            }
            val k = 60000f / maxAll                                   // radiance -> 16-bit (tanpa pemotongan)
            val p995Frac = (((p995 + 0.5) / bins) * 60000.0 / 65535.0).coerceAtLeast(1e-4)
            val be = (ln(0.9 / p995Frac) / ln(2.0)).coerceIn(-2.0, 6.0)
            log("radiance maks=${String.format("%.3f", maxAll)}, p99.5 G = ${String.format("%.3f", p995Frac)} dari 16-bit, BaselineExposure ${String.format("%.2f", be)} EV")

            val neu = doubleArrayOf(1.0, 1.0, 1.0)
            // data pribadi: "CRV1" + kn (nilai DNG per satuan radiance) + 3x256 radiance (R,G,B)
            val kn = k / 65535f
            val pd = ByteBuffer.allocate(8 + 3 * 256 * 4).order(ByteOrder.LITTLE_ENDIAN)
            pd.put("CRV1".toByteArray(Charsets.US_ASCII))
            pd.putFloat(kn)
            for (x in camResp) pd.putFloat(x)
            val hdrBytes = MergeDngWriter.writeHeader(
                os,
                MergeDngWriter.Params(w, h, orientation, make, model, software, 65535, BracketMerger.XYZ2SRGB, neu, 21, be, pd.array())
            )
            log("header DNG $hdrBytes byte, menulis ${w}x$h RGB 16-bit (sRGB linear)")

            y0 = 0
            var out = ByteBuffer.allocate(blockRows * w * 6).order(ByteOrder.LITTLE_ENDIAN)
            while (y0 < h) {
                val rows = min(blockRows, h - y0)
                buf = readBlock(hdr, y0, rows, 3, buf)
                if (out.capacity() != rows * w * 6) out = ByteBuffer.allocate(rows * w * 6).order(ByteOrder.LITTLE_ENDIAN)
                out.clear()
                for (i in 0 until rows * w * 3) {
                    val x = buf[i]
                    var v = if (x >= 0f && x < 1e30f) (x * k + 0.5f).toInt() else 0
                    if (v < 0) v = 0
                    if (v > 65535) v = 65535
                    out.putShort(v.toShort())
                }
                os.write(out.array(), 0, rows * w * 6)
                y0 += rows
            }
            os.flush()
            return BracketMerger.Result(true, "OK: $nUsed/$n frame YUV digabung (${w}x$h)")
        } finally {
            for (m in src) try { m.release() } catch (_: Throwable) {}
            for (m in aligned) try { m.release() } catch (_: Throwable) {}
            try { times.release() } catch (_: Throwable) {}
            try { resp.release() } catch (_: Throwable) {}
            try { hdr.release() } catch (_: Throwable) {}
        }
    }
}
