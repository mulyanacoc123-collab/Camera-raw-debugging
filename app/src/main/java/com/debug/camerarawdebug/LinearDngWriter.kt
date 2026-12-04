package com.debug.camerarawdebug

import android.media.Image
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Penulis Linear DNG (PhotometricInterpretation = LinearRaw, 3 kanal x 16 bit) dari YUV_420_888.
 * DngCreator tidak bisa dipakai di sini karena hanya untuk data sensor Bayer (CFA).
 *
 * Alur: YUV -> RGB 8-bit (BT.601) -> linearisasi sRGB -> 16-bit little-endian, ditulis per baris
 * (hemat memori). Metadata: ColorMatrix1 = XYZ(D65)->sRGB linear, AsShotNeutral = 1,1,1, D65.
 * Orientasi dicatat di tag Orientation (piksel tidak diputar).
 */
object LinearDngWriter {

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

    /** Pasangan (pembilang, penyebut) 32-bit; dipakai untuk RATIONAL maupun SRATIONAL. */
    private fun rationals(vararg nd: Int): ByteArray {
        val b = ByteBuffer.allocate(nd.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (x in nd) b.putInt(x)
        return b.array()
    }

    private fun exifOrientation(rot: Int): Int = when (YuvConverter.normalizeRotation(rot)) {
        90 -> 6
        180 -> 3
        270 -> 8
        else -> 1
    }

    fun write(os: OutputStream, image: Image, rotation: Int, make: String, model: String, software: String) {
        val pl = YuvConverter.readPlanes(image)
        val w = pl.w
        val h = pl.h
        val byteCount = w.toLong() * h * 6L
        require(byteCount < 0x7FFFFFFFL) { "Gambar terlalu besar untuk satu strip DNG" }

        val e = ArrayList<Entry>()
        e.add(Entry(254, 4, 1, longs(0)))                       // NewSubfileType
        e.add(Entry(256, 4, 1, longs(w.toLong())))              // ImageWidth
        e.add(Entry(257, 4, 1, longs(h.toLong())))              // ImageLength
        e.add(Entry(258, 3, 3, shorts(16, 16, 16)))             // BitsPerSample
        e.add(Entry(259, 3, 1, shorts(1)))                      // Compression: none
        e.add(Entry(262, 3, 1, shorts(34892)))                  // Photometric: LinearRaw
        val mk = ascii(make)
        e.add(Entry(271, 2, mk.size, mk))                       // Make
        val md = ascii(model)
        e.add(Entry(272, 2, md.size, md))                       // Model
        e.add(Entry(273, 4, 1, longs(0)))                       // StripOffsets (diisi nanti)
        e.add(Entry(274, 3, 1, shorts(exifOrientation(rotation)))) // Orientation
        e.add(Entry(277, 3, 1, shorts(3)))                      // SamplesPerPixel
        e.add(Entry(278, 4, 1, longs(h.toLong())))              // RowsPerStrip
        e.add(Entry(279, 4, 1, longs(byteCount)))               // StripByteCounts
        e.add(Entry(284, 3, 1, shorts(1)))                      // PlanarConfiguration: chunky
        val sw = ascii(software)
        e.add(Entry(305, 2, sw.size, sw))                       // Software
        e.add(Entry(50706, 1, 4, byteArrayOf(1, 4, 0, 0)))      // DNGVersion 1.4.0.0
        e.add(Entry(50707, 1, 4, byteArrayOf(1, 1, 0, 0)))      // DNGBackwardVersion 1.1.0.0
        val um = ascii("$make $model")
        e.add(Entry(50708, 2, um.size, um))                     // UniqueCameraModel
        e.add(Entry(50717, 3, 1, shorts(65535)))                // WhiteLevel
        e.add(Entry(50721, 10, 9, rationals(                    // ColorMatrix1: XYZ(D65) -> sRGB linear
            324045, 100000, -153714, 100000, -49853, 100000,
            -96927, 100000, 187601, 100000, 4156, 100000,
            5564, 100000, -20403, 100000, 105723, 100000)))
        e.add(Entry(50728, 5, 3, rationals(1, 1, 1, 1, 1, 1))) // AsShotNeutral
        e.add(Entry(50778, 3, 1, shorts(21)))                   // CalibrationIlluminant1: D65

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
        for (en in e) if (en.tag == 273) en.data = longs(imageOffset)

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
        os.write(hdr.array(), 0, hdr.capacity())

        // sRGB 8-bit -> linear 16-bit
        val lut = IntArray(256) { c ->
            val s = c / 255.0
            val lin = if (s <= 0.04045) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
            (lin * 65535.0).roundToInt().coerceIn(0, 65535)
        }
        val row = ByteArray(w * 6)
        val out = BufferedOutputStream(os, 1 shl 16)
        for (y in 0 until h) {
            var o = 0
            for (x in 0 until w) {
                val rgb = YuvConverter.rgbAt(pl, x, y)
                val r = lut[(rgb shr 16) and 0xFF]
                val g = lut[(rgb shr 8) and 0xFF]
                val b = lut[rgb and 0xFF]
                row[o] = r.toByte(); row[o + 1] = (r shr 8).toByte()
                row[o + 2] = g.toByte(); row[o + 3] = (g shr 8).toByte()
                row[o + 4] = b.toByte(); row[o + 5] = (b shr 8).toByte()
                o += 6
            }
            out.write(row, 0, row.size)
        }
        out.flush() // tidak ditutup: stream dimiliki pemanggil
    }
}
