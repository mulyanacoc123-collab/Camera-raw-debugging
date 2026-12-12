package com.debug.camerarawdebug

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Penulis DNG "LinearRaw" (16-bit, 3 kanal RGB interleaved, tanpa tone/gaya) untuk hasil merge bracket.
 * Hanya menulis header TIFF/DNG; pemanggil lalu menulis w*h*3 nilai 16-bit little-endian (baris demi baris).
 * Data tetap di ruang warna kamera; ColorMatrix1 + AsShotNeutral yang membuat Lightroom bisa menafsirkan warnanya.
 */
object MergeDngWriter {

    class Params(
        val w: Int,
        val h: Int,
        val orientation: Int,          // nilai EXIF 1..8
        val make: String,
        val model: String,
        val software: String,
        val whiteLevel: Int,           // 65535
        val colorMatrix: DoubleArray,  // ColorMatrix1: 9 nilai (XYZ -> kamera), baris demi baris
        val neutral: DoubleArray,      // AsShotNeutral: 3 nilai (R,G,B)
        val illuminant: Int,           // kode EXIF LightSource (21 = D65)
        val baselineExposureEv: Double,
        val privateData: ByteArray? = null   // DNGPrivateData (50740): kurva respons kamera untuk editor aplikasi; pembaca lain mengabaikannya
    )

    private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

    private fun shorts(vararg v: Int): ByteArray {
        val b = ByteBuffer.allocate(v.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (x in v) b.putShort(x.toShort())
        return b.array()
    }

    private fun longs(vararg v: Long): ByteArray {
        val b = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (x in v) b.putInt(x.toInt())
        return b.array()
    }

    private fun ints(v: IntArray): ByteArray {
        val b = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (x in v) b.putInt(x)
        return b.array()
    }

    private fun ascii(s: String): ByteArray = (s + "\u0000").toByteArray(Charsets.US_ASCII)

    /** Menulis header dan mengembalikan ukurannya dalam byte (data piksel dimulai tepat sesudahnya). */
    fun writeHeader(os: OutputStream, p: Params): Int {
        val bytesPerImage = p.w.toLong() * p.h * 3L * 2L
        require(bytesPerImage < 0x7FFFFFFFL) { "Gambar terlalu besar untuk satu strip DNG" }
        require(p.colorMatrix.size == 9 && p.neutral.size == 3) { "Matriks/netral tidak lengkap" }

        val cmND = IntArray(18)
        for (i in 0 until 9) {
            cmND[2 * i] = (p.colorMatrix[i] * 100000.0).roundToInt()
            cmND[2 * i + 1] = 100000
        }
        val nvND = IntArray(6)
        for (i in 0 until 3) {
            nvND[2 * i] = (p.neutral[i] * 1000000.0).roundToInt().coerceAtLeast(1)
            nvND[2 * i + 1] = 1000000
        }
        val beND = intArrayOf((p.baselineExposureEv * 1000.0).roundToInt(), 1000)

        val e = ArrayList<Entry>()
        e.add(Entry(254, 4, 1, longs(0)))                              // NewSubfileType
        e.add(Entry(256, 4, 1, longs(p.w.toLong())))                   // ImageWidth
        e.add(Entry(257, 4, 1, longs(p.h.toLong())))                   // ImageLength
        e.add(Entry(258, 3, 3, shorts(16, 16, 16)))                    // BitsPerSample
        e.add(Entry(259, 3, 1, shorts(1)))                             // Compression: tanpa
        e.add(Entry(262, 3, 1, shorts(34892)))                         // PhotometricInterpretation: LinearRaw
        e.add(Entry(271, 2, ascii(p.make).size, ascii(p.make)))        // Make
        e.add(Entry(272, 2, ascii(p.model).size, ascii(p.model)))      // Model
        e.add(Entry(273, 4, 1, longs(0)))                              // StripOffsets (diisi nanti)
        e.add(Entry(274, 3, 1, shorts(p.orientation.coerceIn(1, 8)))) // Orientation
        e.add(Entry(277, 3, 1, shorts(3)))                             // SamplesPerPixel
        e.add(Entry(278, 4, 1, longs(p.h.toLong())))                   // RowsPerStrip
        e.add(Entry(279, 4, 1, longs(bytesPerImage)))                  // StripByteCounts
        e.add(Entry(284, 3, 1, shorts(1)))                             // PlanarConfiguration: contig
        e.add(Entry(305, 2, ascii(p.software).size, ascii(p.software))) // Software
        e.add(Entry(50706, 1, 4, byteArrayOf(1, 4, 0, 0)))             // DNGVersion
        e.add(Entry(50707, 1, 4, byteArrayOf(1, 4, 0, 0)))             // DNGBackwardVersion
        val uniq = ascii("${p.make} ${p.model}")
        e.add(Entry(50708, 2, uniq.size, uniq))                        // UniqueCameraModel
        e.add(Entry(50714, 3, 3, shorts(0, 0, 0)))                     // BlackLevel (per kanal)
        e.add(Entry(50717, 4, 1, longs(p.whiteLevel.toLong())))        // WhiteLevel
        e.add(Entry(50721, 10, 9, ints(cmND)))                         // ColorMatrix1 (SRATIONAL)
        e.add(Entry(50728, 5, 3, ints(nvND)))                          // AsShotNeutral (RATIONAL)
        e.add(Entry(50730, 10, 1, ints(beND)))                         // BaselineExposure (SRATIONAL)
        if (p.privateData != null) e.add(Entry(50740, 1, p.privateData.size, p.privateData))   // DNGPrivateData
        e.add(Entry(50778, 3, 1, shorts(p.illuminant)))                // CalibrationIlluminant1

        val n = e.size
        val ifdSize = 2 + n * 12 + 4
        var extra = (8 + ifdSize).toLong()
        val offsets = LongArray(n)
        for (i in 0 until n) {
            val d = e[i].data
            if (d.size > 4) {
                offsets[i] = extra
                extra += ((d.size + 1) and 1.inv()).toLong()
            }
        }
        val imageOffset = extra

        val hdr = ByteBuffer.allocate(imageOffset.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put(0x49.toByte()).put(0x49.toByte())
        hdr.putShort(42.toShort())
        hdr.putInt(8)
        hdr.putShort(n.toShort())
        for (i in 0 until n) {
            val en = e[i]
            val data = if (en.tag == 273) longs(imageOffset) else en.data
            hdr.putShort(en.tag.toShort())
            hdr.putShort(en.type.toShort())
            hdr.putInt(en.count)
            if (data.size <= 4) {
                hdr.put(data)
                for (k in data.size until 4) hdr.put(0)
            } else {
                hdr.putInt(offsets[i].toInt())
            }
        }
        hdr.putInt(0)
        for (i in 0 until n) {
            if (e[i].data.size > 4) {
                hdr.position(offsets[i].toInt())
                hdr.put(e[i].data)
            }
        }
        os.write(hdr.array(), 0, hdr.capacity())
        return hdr.capacity()
    }
}
