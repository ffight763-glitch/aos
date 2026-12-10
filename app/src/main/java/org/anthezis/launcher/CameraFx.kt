package org.anthezis.launcher

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Software filters and HDR for the AOS camera. Many phones list no colour effects and no HDR scene mode for their cameras
 * (the buttons then did nothing), so both are done here instead: the filter is a colour matrix, HDR merges three exposures.
 */
object CameraFx {
    val filterNames = listOf("Filter", "Mono", "Sepia", "Warm", "Cool", "Vivid", "Fade", "Noir")

    private fun contrast(c: Float) = ColorMatrix(floatArrayOf(
        c, 0f, 0f, 0f, 128f * (1f - c),
        0f, c, 0f, 0f, 128f * (1f - c),
        0f, 0f, c, 0f, 128f * (1f - c),
        0f, 0f, 0f, 1f, 0f))

    fun filterMatrix(i: Int): ColorMatrix? = when (i) {
        1 -> ColorMatrix().apply { setSaturation(0f) }
        2 -> ColorMatrix(floatArrayOf(0.393f, 0.769f, 0.189f, 0f, 0f, 0.349f, 0.686f, 0.168f, 0f, 0f, 0.272f, 0.534f, 0.131f, 0f, 0f, 0f, 0f, 0f, 1f, 0f))
        3 -> ColorMatrix(floatArrayOf(1.08f, 0f, 0f, 0f, 8f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 0.88f, 0f, -6f, 0f, 0f, 0f, 1f, 0f))
        4 -> ColorMatrix(floatArrayOf(0.9f, 0f, 0f, 0f, -4f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1.12f, 0f, 8f, 0f, 0f, 0f, 1f, 0f))
        5 -> ColorMatrix().apply { setSaturation(1.5f); postConcat(contrast(1.12f)) }
        6 -> ColorMatrix(contrast(0.82f)).apply { postConcat(ColorMatrix(floatArrayOf(1f, 0f, 0f, 0f, 22f, 0f, 1f, 0f, 0f, 22f, 0f, 0f, 1f, 0f, 22f, 0f, 0f, 0f, 1f, 0f))) }
        7 -> ColorMatrix().apply { setSaturation(0f); postConcat(contrast(1.35f)) }
        else -> null
    }

    fun exifDegrees(b: ByteArray): Int = try {
        when (ExifInterface(ByteArrayInputStream(b)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    } catch (_: Exception) { 0 }

    /** Draws [src] turned upright by [deg] through the colour matrix and returns it as a JPEG (the pixels are rotated, so it carries no EXIF turn). */
    fun render(src: Bitmap, deg: Int, cm: ColorMatrix?): ByteArray {
        val swap = deg == 90 || deg == 270
        val rw = if (swap) src.height else src.width
        val rh = if (swap) src.width else src.height
        val out = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
        val mat = Matrix().apply { postTranslate(-src.width / 2f, -src.height / 2f); postRotate(deg.toFloat()); postTranslate(rw / 2f, rh / 2f) }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        if (cm != null) paint.colorFilter = ColorMatrixColorFilter(cm)
        Canvas(out).drawBitmap(src, mat, paint)
        val bos = ByteArrayOutputStream()
        out.compress(Bitmap.CompressFormat.JPEG, 95, bos)
        out.recycle()
        return bos.toByteArray()
    }

    fun filterJpeg(bytes: ByteArray, cm: ColorMatrix): ByteArray? {
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, b)
        var s = 1
        while ((b.outWidth / s) * (b.outHeight / s) > 20_000_000) s *= 2
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = s }) ?: return null
        return try { render(src, exifDegrees(bytes), cm) } finally { src.recycle() }
    }

    // ---- HDR: three exposures (dark, normal, bright) -> one picture -------------------------------------------------------

    private fun lumaOf(a: IntArray): ByteArray {
        val l = ByteArray(a.size)
        for (i in a.indices) { val c = a[i]; l[i] = ((((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8).toByte() }
        return l
    }

    /** Block-averaged gradient map of a luminance image, normalised so frames of different brightness can be compared. */
    private fun gradients(l: ByteArray, w: Int, h: Int, f: Int): Triple<FloatArray, Int, Int> {
        val sw = w / f; val sh = h / f
        val s = FloatArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            var sum = 0
            for (yy in 0 until f) { val o = (y * f + yy) * w + x * f; for (xx in 0 until f) sum += l[o + xx].toInt() and 255 }
            s[y * sw + x] = sum.toFloat() / (f * f)
        }
        val g = FloatArray(sw * sh)
        var total = 0f
        for (y in 0 until sh - 1) for (x in 0 until sw - 1) {
            val v = abs(s[y * sw + x + 1] - s[y * sw + x]) + abs(s[(y + 1) * sw + x] - s[y * sw + x])
            g[y * sw + x] = v; total += v
        }
        val mean = max(total / (sw * sh), 0.001f)
        for (i in g.indices) g[i] /= mean
        return Triple(g, sw, sh)
    }

    /** How far [a] has to be read from to line up with [ref]: (dx, dy) in pixels, so a(x + dx, y + dy) matches ref(x, y). */
    private fun alignShift(a: ByteArray, ref: ByteArray, w: Int, h: Int, f: Int, cx: Int, cy: Int, r: Int): IntArray {
        val (ga, sw, sh) = gradients(a, w, h, f)
        val (gr, _, _) = gradients(ref, w, h, f)
        val ccx = (cx.toFloat() / f).roundToInt(); val ccy = (cy.toFloat() / f).roundToInt()
        val m = r + 2
        var best = Float.MAX_VALUE; var bx = 0; var by = 0
        for (dy in -r..r) for (dx in -r..r) {
            val ox = ccx + dx; val oy = ccy + dy
            var sum = 0f; var cnt = 0
            var y = m
            while (y < sh - m - 1) {
                var x = m
                while (x < sw - m - 1) {
                    val ay = y + oy; val ax = x + ox
                    if (ay in 0 until sh && ax in 0 until sw) { sum += abs(ga[ay * sw + ax] - gr[y * sw + x]); cnt++ }
                    x++
                }
                y++
            }
            if (cnt > 0) { val v = sum / cnt; if (v < best) { best = v; bx = ox; by = oy } }
        }
        return intArrayOf(bx * f, by * f)
    }

    private fun shiftTo(a: ByteArray, ref: ByteArray, w: Int, h: Int): IntArray {
        val coarse = alignShift(a, ref, w, h, max(2, w / 220), 0, 0, 7)
        return alignShift(a, ref, w, h, max(1, w / 700), coarse[0], coarse[1], 6)
    }

    private fun blur(a: FloatArray, w: Int, h: Int, r: Int, tmp: FloatArray) {
        val inv = 1f / (2 * r + 1)
        for (y in 0 until h) {
            val o = y * w
            var sum = 0f
            for (x in -r..r) sum += a[o + x.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[o + x] = sum * inv
                sum += a[o + (x + r + 1).coerceAtMost(w - 1)] - a[o + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (y in -r..r) sum += tmp[y.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                a[y * w + x] = sum * inv
                sum += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
    }

    /**
     * Exposure fusion: [frames] are three JPEGs (darker, normal, brighter). Each pixel is mixed from the frames in proportion to how
     * well exposed it is there (smoothed, so the blend has no hard seams); frames are first lined up against small hand shake.
     * Works at up to ~4 MP to stay inside the app's memory. Returns an upright JPEG or null.
     */
    fun fuseHdr(frames: List<ByteArray>, userCm: ColorMatrix?): ByteArray? {
        if (frames.size < 3) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frames[0], 0, frames[0].size, bounds)
        var sample = 1
        while ((bounds.outWidth / sample) * (bounds.outHeight / sample) > 4_000_000) sample *= 2
        var w = 0; var h = 0
        val px = ArrayList<IntArray>()
        for (k in 0 until 3) {
            val f = frames[k]
            val bmp = BitmapFactory.decodeByteArray(f, 0, f.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            if (w == 0) { w = bmp.width; h = bmp.height }
            if (bmp.width != w || bmp.height != h) { bmp.recycle(); return null }
            val a = IntArray(w * h); bmp.getPixels(a, 0, w, 0, 0, w, h); bmp.recycle(); px.add(a)
        }
        val n = w * h
        val lum = px.map { lumaOf(it) }
        val shifts = arrayOf(shiftTo(lum[0], lum[1], w, h), intArrayOf(0, 0), shiftTo(lum[2], lum[1], w, h))

        val table = FloatArray(256) { v -> val d = v / 255f - 0.5f; exp(-d * d / 0.08f) + 0.001f }
        val wt = Array(3) { FloatArray(n) }
        for (k in 0 until 3) {
            val dx = shifts[k][0]; val dy = shifts[k][1]; val a = px[k]; val wk = wt[k]
            for (y in 0 until h) {
                val sy = (y + dy).coerceIn(0, h - 1) * w
                for (x in 0 until w) {
                    val c = a[sy + (x + dx).coerceIn(0, w - 1)]
                    wk[y * w + x] = table[((((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8)]
                }
            }
        }
        val tmp = FloatArray(n)
        val r = max(3, w / 120)
        for (k in 0 until 3) { blur(wt[k], w, h, r, tmp); blur(wt[k], w, h, r, tmp) }

        val out = IntArray(n)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val ws = wt[0][i] + wt[1][i] + wt[2][i]
                var rr = 0f; var gg = 0f; var bb = 0f
                for (k in 0 until 3) {
                    val c = px[k][(y + shifts[k][1]).coerceIn(0, h - 1) * w + (x + shifts[k][0]).coerceIn(0, w - 1)]
                    val wk = wt[k][i]
                    rr += wk * ((c shr 16) and 255); gg += wk * ((c shr 8) and 255); bb += wk * (c and 255)
                }
                val r8 = (rr / ws).toInt().coerceIn(0, 255); val g8 = (gg / ws).toInt().coerceIn(0, 255); val b8 = (bb / ws).toInt().coerceIn(0, 255)
                out[i] = (255 shl 24) or (r8 shl 16) or (g8 shl 8) or b8
            }
        }
        val bmp = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        // A little punch back: fusion flattens contrast and colour.
        val cm = ColorMatrix().apply { setSaturation(1.12f); postConcat(contrast(1.08f)); if (userCm != null) postConcat(userCm) }
        return try { render(bmp, exifDegrees(frames[1]), cm) } finally { bmp.recycle() }
    }
}
