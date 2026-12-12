package com.debug.camerarawdebug

import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Pembaca DNG minimal untuk berkas buatan aplikasi ini:
 *  - LinearRaw 16-bit RGB (hasil merge, MergeDngWriter), tanpa kompresi, satu strip
 *  - CFA Bayer 16-bit (hasil BayerDngWriter), tanpa kompresi, satu strip
 * Mengembalikan DevelopEngine.Source. Melempar IllegalArgumentException bila formatnya tidak didukung.
 */
object MiniDng {

    private val D65 = doubleArrayOf(0.95047, 1.0, 1.08883)

    private class Tag(val type: Int, val count: Int, val value: Int, val entryPos: Int)

    fun parse(bytes: ByteArray, label: String): DevelopEngine.Source {
        require(bytes.size > 64) { "File terlalu kecil" }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bb.getShort(0).toInt() == 0x4949 && bb.getShort(2).toInt() == 42) { "Bukan TIFF/DNG little-endian" }
        val ifd = bb.getInt(4)
        require(ifd in 8 until bytes.size - 2) { "IFD tidak valid" }
        val n = bb.getShort(ifd).toInt() and 0xFFFF
        val tags = HashMap<Int, Tag>()
        for (i in 0 until n) {
            val p = ifd + 2 + i * 12
            val tag = bb.getShort(p).toInt() and 0xFFFF
            tags[tag] = Tag(bb.getShort(p + 2).toInt() and 0xFFFF, bb.getInt(p + 4), bb.getInt(p + 8), p)
        }

        fun typeSize(t: Int): Int = when (t) {
            1, 2, 6, 7 -> 1
            3, 8 -> 2
            4, 9, 11 -> 4
            5, 10, 12 -> 8
            else -> 1
        }

        fun pos(t: Tag): Int = if (typeSize(t.type) * t.count <= 4) t.entryPos + 8 else t.value

        fun ints(tag: Int): IntArray? {
            val t = tags[tag] ?: return null
            val p = pos(t)
            return IntArray(t.count) {
                when (t.type) {
                    3 -> bb.getShort(p + 2 * it).toInt() and 0xFFFF
                    4, 9 -> bb.getInt(p + 4 * it)
                    1, 7 -> bb.get(p + it).toInt() and 0xFF
                    else -> bb.getInt(p + 4 * it)
                }
            }
        }

        fun rats(tag: Int): DoubleArray? {
            val t = tags[tag] ?: return null
            if (t.type != 5 && t.type != 10) return null
            val p = pos(t)
            return DoubleArray(t.count) {
                val num = bb.getInt(p + 8 * it).toDouble()
                val den = bb.getInt(p + 8 * it + 4).toDouble()
                if (t.type == 5) {
                    (num.toLong() and 0xFFFFFFFFL).toDouble() / (den.toLong() and 0xFFFFFFFFL).toDouble()
                } else {
                    num / den
                }
            }
        }

        val w = ints(256)?.get(0) ?: throw IllegalArgumentException("Lebar tidak ada")
        val h = ints(257)?.get(0) ?: throw IllegalArgumentException("Tinggi tidak ada")
        val photometric = ints(262)?.get(0) ?: 0
        val compression = ints(259)?.get(0) ?: 1
        val off = ints(273)?.get(0) ?: throw IllegalArgumentException("StripOffsets tidak ada")
        val orientation = ints(274)?.get(0) ?: 1
        require(compression == 1) { "Hanya DNG tanpa kompresi yang didukung" }
        val neu = rats(50728)?.takeIf { it.size == 3 } ?: doubleArrayOf(1.0, 1.0, 1.0)
        val cm = rats(50721)?.takeIf { it.size == 9 }
        val m: DoubleArray = if (cm != null) {
            val cmD65 = DoubleArray(3) { i -> cm[i * 3] * D65[0] + cm[i * 3 + 1] * D65[1] + cm[i * 3 + 2] * D65[2] }
            val dg = doubleArrayOf(cmD65[0], 0.0, 0.0, 0.0, cmD65[1], 0.0, 0.0, 0.0, cmD65[2])
            BracketMerger.matMul(BracketMerger.matMul(BracketMerger.XYZ2SRGB, BracketMerger.matInv(cm)), dg)
        } else {
            doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        }

        if (photometric == 34892) {
            val spp = ints(277)?.get(0) ?: 3
            require(spp == 3) { "LinearRaw harus 3 kanal" }
            require(off.toLong() + w.toLong() * h * 6L <= bytes.size) { "Data piksel terpotong" }
            val sb = ByteBuffer.wrap(bytes, off, w * h * 6).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val mat = Mat(h, w, CvType.CV_16UC3)
            val blk = 100
            var buf = ShortArray(blk * w * 3)
            var y = 0
            while (y < h) {
                val r = min(blk, h - y)
                if (buf.size != r * w * 3) buf = ShortArray(r * w * 3)
                sb.get(buf)
                mat.put(y, 0, buf)
                y += r
            }
            // kurva respons kamera dari merge YUV (DNGPrivateData "CRV1"), bila ada
            var camResp: FloatArray? = null
            var camKn = 0.0
            val pd = tags[50740]
            if (pd != null && pd.type == 1 && pd.count >= 8 + 3 * 256 * 4) {
                val pp = pos(pd)
                if (pp >= 0 && pp + pd.count <= bytes.size && String(bytes, pp, 4, Charsets.US_ASCII) == "CRV1") {
                    val kn = bb.getFloat(pp + 4).toDouble()
                    if (kn > 0.0 && !kn.isNaN() && !kn.isInfinite()) {
                        camKn = kn
                        camResp = FloatArray(3 * 256) { bb.getFloat(pp + 8 + 4 * it) }
                    }
                }
            }
            return DevelopEngine.Source(mat, 1.0 / 65535.0, 0.0, neu, m, orientation, label, camResp, camKn)
        }

        if (photometric == 32803) {
            require(off.toLong() + w.toLong() * h * 2L <= bytes.size) { "Data piksel terpotong" }
            val bl = ints(50714) ?: intArrayOf(64)
            val black = IntArray(4) { bl[if (bl.size >= 4) it else 0] }
            val white = ints(50717)?.get(0) ?: 1023
            val pat = ints(33422) ?: intArrayOf(0, 1, 1, 2)
            val cfa = when {
                pat[0] == 0 && pat[3] == 2 -> 0
                pat[0] == 1 && pat[1] == 0 -> 1
                pat[0] == 1 && pat[1] == 2 -> 2
                pat[0] == 2 && pat[3] == 0 -> 3
                else -> 0
            }
            val wl = (white - black.average()).coerceAtLeast(1.0)
            val sb = ByteBuffer.wrap(bytes, off, w * h * 2).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val scaled = ShortArray(w * h)
            sb.get(scaled)
            for (y in 0 until h) {
                val by = (y and 1) * 2
                val row = y * w
                for (x in 0 until w) {
                    val v = ((scaled[row + x].toInt() and 0xFFFF) - black[by + (x and 1)] + 64) * 32
                    scaled[row + x] = (if (v < 0) 0 else if (v > 65535) 65535 else v).toShort()
                }
            }
            val bayer = Mat(h, w, CvType.CV_16UC1)
            bayer.put(0, 0, scaled)
            val code = when (cfa) {
                1 -> Imgproc.COLOR_BayerGB2RGB_EA
                2 -> Imgproc.COLOR_BayerGR2RGB_EA
                3 -> Imgproc.COLOR_BayerRG2RGB_EA
                else -> Imgproc.COLOR_BayerBG2RGB_EA
            }
            val rgb16 = Mat()
            Imgproc.cvtColor(bayer, rgb16, code)
            bayer.release()
            // u16 = (raw - black + 64) * 32  =>  relatif = u16 / (32 * wl) - 64 / wl
            return DevelopEngine.Source(rgb16, 1.0 / (32.0 * wl), -64.0 / wl, neu, m, orientation, label)
        }
        throw IllegalArgumentException("Jenis DNG tidak didukung (photometric=$photometric)")
    }
}
