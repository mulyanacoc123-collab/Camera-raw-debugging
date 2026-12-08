package com.debug.camerarawdebug

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Deteksi layout SEBENARNYA dari buffer RAW10.
 *
 * Temuan dari log nyata (OnePlus 8, id=0): Image menyatakan 4656x3496 dengan rowStride 5824, tetapi
 * isi buffer hanyalah satu frame mode-sensor 3200x2400 (stride 4000 byte/baris, 9,6 MB) dan sisanya nol.
 * Membaca dengan stride 5824 menghasilkan gambar bergeser/bergaris. Objek ini mencari akhir data
 * (byte bukan-nol terakhir), lalu mencocokkannya dengan ukuran yang diumumkan kamera.
 */
object Raw10Layout {

    class Layout(
        val stride: Int,          // byte per baris pada data sebenarnya
        val width: Int,           // piksel per baris pada data sebenarnya
        val height: Int,          // jumlah baris pada data sebenarnya
        val nominal: Boolean,     // true = sama dengan yang diumumkan Image
        val method: String,       // cara penentuan (untuk log)
        val declaredW: Int,
        val declaredH: Int,
        val declaredStride: Int,
        val dataEnd: Int          // indeks (eksklusif) byte bukan-nol terakhir
    ) {
        fun describe(): String {
            val sb = StringBuilder("--- LAYOUT RAW10 ---\n")
            sb.append("  diumumkan Image : ${declaredW}x$declaredH rowStride=$declaredStride (total ${declaredStride.toLong() * declaredH} byte)\n")
            sb.append("  data bukan-nol  : sampai byte $dataEnd (${dataEnd * 100L / (declaredStride.toLong() * declaredH)}% dari buffer)\n")
            sb.append("  layout dipakai  : ${width}x$height stride=$stride ")
            sb.append(if (nominal) "(SAMA dengan yang diumumkan)\n" else "(BERBEDA dari yang diumumkan)\n")
            sb.append("  metode          : $method")
            return sb.toString()
        }
    }

    fun detect(
        data: ByteArray,
        declaredStride: Int,
        declaredW: Int,
        declaredH: Int,
        sizes: List<IntArray>
    ): Layout {
        var end = data.size
        while (end > 0 && data[end - 1].toInt() == 0) end--
        val declaredTotal = declaredStride.toLong() * declaredH

        fun nominal(note: String) =
            Layout(declaredStride, declaredW, declaredH, true, note, declaredW, declaredH, declaredStride, end)

        if (end == 0) return nominal("buffer kosong (semua nol); layout tidak diubah")
        if (end.toLong() * 100 >= declaredTotal * 97) return nominal("buffer terisi penuh; layout sesuai Image")

        // 1) Cocokkan dengan ukuran yang diumumkan kamera: data berakhir di baris terakhir sebuah ukuran
        val matches = ArrayList<IntArray>()
        for (s in sizes) {
            val w = s[0]
            val h = s[1]
            if (w % 4 != 0 || h < 16) continue
            val stride = ((w * 5 / 4 + 15) / 16) * 16
            val total = stride.toLong() * h
            if (end.toLong() > total - stride && end.toLong() <= total && total <= data.size) {
                matches.add(intArrayOf(w, h, stride))
            }
        }
        if (matches.size == 1) {
            val m = matches[0]
            return Layout(m[2], m[0], m[1], false,
                "cocok dengan satu ukuran yang diumumkan kamera: ${m[0]}x${m[1]} (stride ${m[2]})",
                declaredW, declaredH, declaredStride, end)
        }
        if (matches.size > 1) {
            var best = matches[0]
            var bestScore = Double.MAX_VALUE
            for (m in matches) {
                val sc = rowSimilarity(data, end, m[2])
                if (sc < bestScore) {
                    bestScore = sc
                    best = m
                }
            }
            return Layout(best[2], best[0], best[1], false,
                "${matches.size} ukuran cocok; dipilih ${best[0]}x${best[1]} berdasarkan kemiripan antar-baris",
                declaredW, declaredH, declaredStride, end)
        }

        // 2) Cadangan: tebak stride dari kemiripan antar-baris di sekitar perkiraan rasio aspek (TEBAKAN)
        val est = sqrt(end.toDouble() * 1.25 * declaredW / declaredH)
        val lo = (est * 0.97).toInt()
        val hi = minOf((est * 1.03).toInt(), declaredStride)
        var bestS = -1
        var bestScore = Double.MAX_VALUE
        val scores = HashMap<Int, Double>()
        for (s in lo..hi) {
            if (end / s < 12) continue
            val sc = rowSimilarity(data, end, s)
            scores[s] = sc
            if (sc < bestScore) {
                bestScore = sc
                bestS = s
            }
        }
        if (bestS < 0) return nominal("deteksi gagal; layout tidak diubah")
        val tol = bestScore * 1.10 + 0.5
        var pick = bestS
        var pickScore = Double.MAX_VALUE
        for ((s, sc) in scores) {
            if (s % 16 == 0 && sc <= tol && sc < pickScore) {
                pick = s
                pickScore = sc
            }
        }
        val w = (pick / 5) * 4
        var h = (end + pick - 1) / pick
        h = minOf(h, data.size / pick)
        h -= h % 2
        if (w < 16 || h < 16) return nominal("deteksi gagal; layout tidak diubah")
        return Layout(pick, w, h, false,
            "TEBAKAN dari kemiripan antar-baris (tidak ada ukuran yang cocok): stride $pick",
            declaredW, declaredH, declaredStride, end)
    }

    /** Rata-rata |selisih| byte antara baris y dan y+2 (baris Bayer satu warna). Makin kecil makin cocok. */
    private fun rowSimilarity(data: ByteArray, end: Int, stride: Int): Double {
        val rows = end / stride
        if (rows < 12) return Double.MAX_VALUE
        var sum = 0L
        var cnt = 0
        for (k in 0 until 8) {
            val y = 2 + k * (rows - 6) / 8
            val b0 = y * stride
            val b1 = (y + 2) * stride
            var i = 0
            while (i < stride - 1 && i < 3000) {
                if (i % 5 != 4 && b1 + i < end) {
                    sum += abs((data[b0 + i].toInt() and 0xFF) - (data[b1 + i].toInt() and 0xFF))
                    cnt++
                }
                i += 7
            }
        }
        return if (cnt == 0) Double.MAX_VALUE else sum.toDouble() / cnt
    }

    /** RAW10 terpak -> ShortArray (lebar x tinggi, nilai 0..1023), baris demi baris. Dipakai merge di aplikasi (v0.15). */
    fun unpack(data: ByteArray, lay: Layout): ShortArray {
        val w = lay.width
        val h = lay.height
        require(w % 4 == 0) { "Lebar RAW10 harus kelipatan 4" }
        require(lay.stride.toLong() * h <= data.size) { "Data lebih pendek dari layout" }
        val out = ShortArray(w * h)
        var o = 0
        for (y in 0 until h) {
            val rb = y * lay.stride
            var x = 0
            while (x < w) {
                val b = rb + (x / 4) * 5
                val lsb = data[b + 4].toInt() and 0xFF
                for (k in 0 until 4) {
                    out[o++] = (((data[b + k].toInt() and 0xFF) shl 2) or ((lsb shr (2 * k)) and 3)).toShort()
                }
                x += 4
            }
        }
        return out
    }
}
