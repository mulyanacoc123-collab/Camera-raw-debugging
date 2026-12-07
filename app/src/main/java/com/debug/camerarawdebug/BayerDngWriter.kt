package com.debug.camerarawdebug

import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Penulis DNG Bayer (CFA, 16-bit tak-terpak) dari buffer RAW10 dengan ukuran/stride bebas.
 *
 * DngCreator tidak bisa dipakai bila ukuran data (mis. 3200x2400) berbeda dari ukuran array aktif sensor
 * (4656x3496), karena ia menolak ukuran yang tidak cocok. Penulis ini membuat TIFF/DNG sendiri.
 * Tidak ada OpcodeList (koreksi lens shading / distorsi bawaan DngCreator tidak ikut).
 */
object BayerDngWriter {

    class Meta(
        val cfa: Int,                 // SENSOR_INFO_COLOR_FILTER_ARRANGEMENT: 0=RGGB 1=GRBG 2=GBRG 3=BGGR
        val black: IntArray,          // 4 nilai, urutan baris-demi-baris pola 2x2
        val white: Int,
        val colorMatrix: IntArray?,   // 9 pasang (pembilang, penyebut) = 18 Int; null -> pakai bawaan
        val neutral: IntArray?,       // 3 pasang = 6 Int; null -> 1,1,1
        val illuminant: Int,          // kode EXIF LightSource (21 = D65)
        val orientation: Int,         // nilai EXIF 1..8
        val make: String,
        val model: String,
        val software: String,
        val exposureNs: Long = 0L,    // v0.14: > 0 -> tulis Exif IFD (ExposureTime + ISO) agar merge bisa membaca eksposur dari file
        val iso: Int = 0
    )

    private class Entry(val tag: Int, val type: Int, val count: Int, var data: ByteArray)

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

    private fun ascii(s: String): ByteArray = (s + "\u0000").toByteArray(Charsets.US_ASCII)

    private fun rationalsOf(nd: IntArray): ByteArray {
        val b = ByteBuffer.allocate(nd.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (x in nd) b.putInt(x)
        return b.array()
    }

    fun writeRaw10(os: OutputStream, data: ByteArray, lay: Raw10Layout.Layout, m: Meta) {
        val w = lay.width
        val h = lay.height
        val byteCount = w.toLong() * h * 2L
        require(byteCount < 0x7FFFFFFFL) { "Gambar terlalu besar untuk satu strip DNG" }
        require(lay.stride.toLong() * h <= data.size) { "Data lebih pendek dari layout yang terdeteksi" }

        val pattern = when (m.cfa) {
            1 -> byteArrayOf(1, 0, 2, 1)   // GRBG
            2 -> byteArrayOf(1, 2, 0, 1)   // GBRG
            3 -> byteArrayOf(2, 1, 1, 0)   // BGGR
            else -> byteArrayOf(0, 1, 1, 2) // RGGB
        }
        val black = if (m.black.size >= 4) m.black else IntArray(4)
        val cm = m.colorMatrix ?: intArrayOf(
            324045, 100000, -153714, 100000, -49853, 100000,
            -96927, 100000, 187601, 100000, 4156, 100000,
            5564, 100000, -20403, 100000, 105723, 100000)
        val neutral = m.neutral ?: intArrayOf(1, 1, 1, 1, 1, 1)

        val e = ArrayList<Entry>()
        e.add(Entry(254, 4, 1, longs(0)))                          // NewSubfileType
        e.add(Entry(256, 4, 1, longs(w.toLong())))                 // ImageWidth
        e.add(Entry(257, 4, 1, longs(h.toLong())))                 // ImageLength
        e.add(Entry(258, 3, 1, shorts(16)))                        // BitsPerSample
        e.add(Entry(259, 3, 1, shorts(1)))                         // Compression: none
        e.add(Entry(262, 3, 1, shorts(32803)))                     // Photometric: CFA
        val mk = ascii(m.make)
        e.add(Entry(271, 2, mk.size, mk))                          // Make
        val md = ascii(m.model)
        e.add(Entry(272, 2, md.size, md))                          // Model
        e.add(Entry(273, 4, 1, longs(0)))                          // StripOffsets (diisi nanti)
        e.add(Entry(274, 3, 1, shorts(m.orientation)))             // Orientation
        e.add(Entry(277, 3, 1, shorts(1)))                         // SamplesPerPixel
        e.add(Entry(278, 4, 1, longs(h.toLong())))                 // RowsPerStrip
        e.add(Entry(279, 4, 1, longs(byteCount)))                  // StripByteCounts
        e.add(Entry(284, 3, 1, shorts(1)))                         // PlanarConfiguration
        val sw = ascii(m.software)
        e.add(Entry(305, 2, sw.size, sw))                          // Software
        e.add(Entry(33421, 3, 2, shorts(2, 2)))                    // CFARepeatPatternDim
        e.add(Entry(33422, 1, 4, pattern))                         // CFAPattern
        val hasExif = m.exposureNs > 0L
        if (hasExif) e.add(Entry(34665, 4, 1, longs(0)))           // ExifIFD (offset diisi nanti)
        e.add(Entry(50706, 1, 4, byteArrayOf(1, 4, 0, 0)))         // DNGVersion
        e.add(Entry(50707, 1, 4, byteArrayOf(1, 1, 0, 0)))         // DNGBackwardVersion
        val um = ascii("${m.make} ${m.model}")
        e.add(Entry(50708, 2, um.size, um))                        // UniqueCameraModel
        e.add(Entry(50710, 1, 3, byteArrayOf(0, 1, 2)))            // CFAPlaneColor: R,G,B
        e.add(Entry(50711, 3, 1, shorts(1)))                       // CFALayout: rectangular
        e.add(Entry(50713, 3, 2, shorts(2, 2)))                    // BlackLevelRepeatDim
        e.add(Entry(50714, 3, 4, shorts(black[0], black[1], black[2], black[3]))) // BlackLevel
        e.add(Entry(50717, 3, 1, shorts(m.white)))                 // WhiteLevel
        e.add(Entry(50721, 10, 9, rationalsOf(cm)))                // ColorMatrix1
        e.add(Entry(50728, 5, 3, rationalsOf(neutral)))            // AsShotNeutral
        e.add(Entry(50778, 3, 1, shorts(m.illuminant)))            // CalibrationIlluminant1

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
        var exifOff = 0L
        var exifRatOff = 0L
        if (hasExif) {
            if (extra % 2L != 0L) extra += 1L
            exifOff = extra
            extra += (2 + 3 * 12 + 4).toLong()   // IFD Exif: 3 entri
            exifRatOff = extra
            extra += 8L                          // nilai RATIONAL ExposureTime
        }
        val imageOffset = extra
        for (en in e) {
            if (en.tag == 273) en.data = longs(imageOffset)
            if (en.tag == 34665) en.data = longs(exifOff)
        }

        val hdr = ByteBuffer.allocate(imageOffset.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put(0x49.toByte()).put(0x49.toByte())   // "II" = little-endian
        hdr.putShort(42.toShort())
        hdr.putInt(8)                               // offset IFD0
        hdr.putShort(n.toShort())
        for (i in 0 until n) {
            val en = e[i]
            hdr.putShort(en.tag.toShort())
            hdr.putShort(en.type.toShort())
            hdr.putInt(en.count)
            if (en.data.size <= 4) {
                hdr.put(en.data)
                for (k in en.data.size until 4) hdr.put(0)
            } else {
                hdr.putInt(offsets[i].toInt())
            }
        }
        hdr.putInt(0)                               // tidak ada IFD berikutnya
        for (i in 0 until n) {
            if (e[i].data.size > 4) {
                hdr.position(offsets[i].toInt())
                hdr.put(e[i].data)
            }
        }
        if (hasExif) {
            hdr.position(exifOff.toInt())
            hdr.putShort(3.toShort())                                   // jumlah entri
            hdr.putShort(33434.toShort()); hdr.putShort(5.toShort())    // ExposureTime, RATIONAL
            hdr.putInt(1); hdr.putInt(exifRatOff.toInt())
            hdr.putShort(34855.toShort()); hdr.putShort(3.toShort())    // ISOSpeedRatings, SHORT
            hdr.putInt(1)
            hdr.putShort(m.iso.coerceIn(0, 65535).toShort()); hdr.putShort(0.toShort())
            hdr.putShort(36864.toShort()); hdr.putShort(7.toShort())    // ExifVersion, UNDEFINED x4
            hdr.putInt(4)
            hdr.put('0'.code.toByte()); hdr.put('2'.code.toByte()); hdr.put('3'.code.toByte()); hdr.put('0'.code.toByte())
            hdr.putInt(0)                                               // tidak ada IFD berikutnya
            hdr.position(exifRatOff.toInt())
            val us = (m.exposureNs / 1000L).coerceAtLeast(1L)           // pembilang dalam mikrodetik, penyebut 1.000.000
            hdr.putInt(us.toInt()); hdr.putInt(1_000_000)
        }
        os.write(hdr.array(), 0, hdr.capacity())

        // piksel: RAW10 terpak (5 byte per 4 piksel) -> 16-bit little-endian, per baris
        val out = BufferedOutputStream(os, 1 shl 16)
        val row = ByteArray(w * 2)
        for (y in 0 until h) {
            val rb = y * lay.stride
            var x = 0
            var o = 0
            while (x < w) {
                val b = rb + (x / 4) * 5
                val lsb = data[b + 4].toInt() and 0xFF
                for (i in 0 until 4) {
                    val v = ((data[b + i].toInt() and 0xFF) shl 2) or ((lsb shr (2 * i)) and 3)
                    row[o] = v.toByte()
                    row[o + 1] = (v shr 8).toByte()
                    o += 2
                }
                x += 4
            }
            out.write(row, 0, row.size)
        }
        out.flush() // tidak ditutup: stream dimiliki pemanggil
    }
}
