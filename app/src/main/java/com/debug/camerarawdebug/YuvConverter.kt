package com.debug.camerarawdebug

import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.media.Image
import java.io.IOException
import java.io.OutputStream

/**
 * Konversi YUV_420_888 -> RGB / PNG.
 * Setiap akses piksel memakai rowStride dan pixelStride milik plane masing-masing,
 * jadi padding di akhir baris (mis. 32 byte) tidak pernah dibaca sebagai piksel.
 */
object YuvConverter {

    class Planes(
        val w: Int, val h: Int,
        val y: ByteArray, val yRs: Int, val yPs: Int,
        val u: ByteArray, val uRs: Int, val uPs: Int,
        val v: ByteArray, val vRs: Int, val vPs: Int
    )

    fun normalizeRotation(rot: Int): Int = ((rot % 360) + 360) % 360

    /** Salin ketiga plane ke ByteArray (Image bisa langsung ditutup setelah ini). */
    fun readPlanes(image: Image): Planes {
        require(image.format == ImageFormat.YUV_420_888) { "Format gambar bukan YUV_420_888" }
        val p = image.planes
        return Planes(
            image.width, image.height,
            copyPlane(p[0]), p[0].rowStride, p[0].pixelStride,
            copyPlane(p[1]), p[1].rowStride, p[1].pixelStride,
            copyPlane(p[2]), p[2].rowStride, p[2].pixelStride
        )
    }

    private fun copyPlane(pl: Image.Plane): ByteArray {
        val b = pl.buffer.duplicate()
        b.rewind()
        val a = ByteArray(b.remaining())
        b.get(a)
        return a
    }

    /** Piksel sumber (sx, sy) -> 0x00RRGGBB, BT.601 full-range (konvensi JFIF/Camera2). */
    fun rgbAt(pl: Planes, sx: Int, sy: Int): Int {
        val yi = sy * pl.yRs + sx * pl.yPs
        val cy = sy shr 1
        val cx = sx shr 1
        val ui = cy * pl.uRs + cx * pl.uPs
        val vi = cy * pl.vRs + cx * pl.vPs
        val yy = pl.y[yi.coerceAtMost(pl.y.size - 1)].toInt() and 0xFF
        val uu = (pl.u[ui.coerceAtMost(pl.u.size - 1)].toInt() and 0xFF) - 128
        val vv = (pl.v[vi.coerceAtMost(pl.v.size - 1)].toInt() and 0xFF) - 128
        var r = yy + ((1436 * vv) shr 10)
        var g = yy - ((352 * uu + 731 * vv) shr 10)
        var b = yy + ((1815 * uu) shr 10)
        if (r < 0) r = 0 else if (r > 255) r = 255
        if (g < 0) g = 0 else if (g > 255) g = 255
        if (b < 0) b = 0 else if (b > 255) b = 255
        return (r shl 16) or (g shl 8) or b
    }

    /**
     * Koefisien pemetaan tujuan -> sumber: sx = c0*x + c1*y + c2 ; sy = c3*x + c4*y + c5
     * (x,y = koordinat gambar hasil putar searah jarum jam sebesar rot derajat).
     */
    private fun coeffs(rot: Int, w: Int, h: Int): IntArray = when (rot) {
        90 -> intArrayOf(0, 1, 0, -1, 0, h - 1)
        180 -> intArrayOf(-1, 0, w - 1, 0, -1, h - 1)
        270 -> intArrayOf(0, -1, w - 1, 1, 0, 0)
        else -> intArrayOf(1, 0, 0, 0, 1, 0)
    }

    private fun fillRow(pl: Planes, c: IntArray, dstW: Int, dstY: Int, out: IntArray) {
        for (x in 0 until dstW) {
            val sx = c[0] * x + c[1] * dstY + c[2]
            val sy = c[3] * x + c[4] * dstY + c[5]
            out[x] = (0xFF shl 24) or rgbAt(pl, sx, sy)
        }
    }

    /** YUV_420_888 -> PNG penuh resolusi, sudah diputar sesuai orientasi sensor. */
    fun writePng(image: Image, rotation: Int, os: OutputStream) {
        val rot = normalizeRotation(rotation)
        val pl = readPlanes(image)
        val c = coeffs(rot, pl.w, pl.h)
        val swap = rot == 90 || rot == 270
        val dw = if (swap) pl.h else pl.w
        val dh = if (swap) pl.w else pl.h
        val bmp = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888)
        try {
            val row = IntArray(dw)
            for (dy in 0 until dh) {
                fillRow(pl, c, dw, dy, row)
                bmp.setPixels(row, 0, dw, 0, dy, dw, 1)
            }
            if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, os)) {
                throw IOException("Bitmap.compress(PNG) mengembalikan false")
            }
        } finally {
            bmp.recycle()
        }
    }
}
