package com.debug.camerarawdebug

import android.media.Image
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.photo.Photo
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ln
import kotlin.math.min

/**
 * Merge bracket jalur YUV (v0.17): untuk HP tanpa RAW (mis. Sony XZ2) atau bila RAW tidak dipakai.
 * Alur: YUV_420_888 -> RGB 8-bit (BT.601 full-range) -> alignment MTB (geser saja) -> kurva respons kamera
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
        val times = Mat(n, 1, CvType.CV_32FC1)
        val resp = Mat()
        val hdr = Mat()
        try {
            for (f in frames) {
                val m = Mat(h0, w0, CvType.CV_8UC3)
                m.put(0, 0, f.rgb)
                src.add(m)
            }
            log("alignment MTB (geser saja) terhadap frame 1")
            Photo.createAlignMTB().process(src, aligned)
            for (m in src) m.release()
            src.clear()
            if (aligned.size != n) return BracketMerger.Result(false, "Alignment menghasilkan ${aligned.size} gambar, seharusnya $n")
            val w = aligned[0].cols()
            val h = aligned[0].rows()
            log("ukuran setelah alignment: ${w}x$h")

            times.put(0, 0, FloatArray(n) { eff[it].toFloat() })
            log("memperkirakan kurva respons kamera (Debevec)")
            Photo.createCalibrateDebevec().process(aligned, resp, times)
            val rv = FloatArray(3)
            val sb = StringBuilder("respons (radiance relatif R/G/B):")
            for (v in intArrayOf(16, 64, 128, 192, 240)) {
                resp.get(v, 0, rv)
                sb.append(" [$v] ${String.format("%.3f", rv[0])}/${String.format("%.3f", rv[1])}/${String.format("%.3f", rv[2])}")
            }
            log(sb.toString())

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
            val hdrBytes = MergeDngWriter.writeHeader(
                os,
                MergeDngWriter.Params(w, h, orientation, make, model, software, 65535, BracketMerger.XYZ2SRGB, neu, 21, be)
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
            return BracketMerger.Result(true, "OK: $n frame YUV digabung (${w}x$h)")
        } finally {
            for (m in src) try { m.release() } catch (_: Throwable) {}
            for (m in aligned) try { m.release() } catch (_: Throwable) {}
            try { times.release() } catch (_: Throwable) {}
            try { resp.release() } catch (_: Throwable) {}
            try { hdr.release() } catch (_: Throwable) {}
        }
    }
}
