package org.anthezis.launcher

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.ExifInterface
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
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


    // ---- "Look": phone-style processing (local tone mapping, S-curve, colour-noise smoothing in the shadows) --------------------

    @Volatile var lookOn = true
    /** RTX: a light cinematic glow around bright lights and windows plus a little more contrast. */
    @Volatile var rtxOn = false
    /** 0 = Vivid (the standard Look), 1 = Pro: travel-photo grade with deep blue sky, warm stone and roofs, strong detail contrast and a light vignette. */
    @Volatile var preset = 0

    /** Runs [body] on row ranges split over a few threads (the phone has 8 cores; one thread used only one). */
    private fun parRows(h: Int, body: (Int, Int) -> Unit) {
        val n = minOf(3, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)
        val chunk = (h + n - 1) / n
        val err = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val ts = (0 until n).map { i ->
            Thread { try { val a = i * chunk; val b = minOf(h, a + chunk); if (a < b) body(a, b) } catch (t: Throwable) { err.set(t) } }.also { it.start() }
        }
        ts.forEach { it.join() }
        err.get()?.let { throw it }
    }

    private fun smooth(a: Float, b: Float, x: Float): Float { val t = ((x - a) / (b - a)).coerceIn(0f, 1f); return t * t * (3f - 2f * t) }

    /** Returns a new bitmap: dark areas lifted and cleaned of colour speckle, bright areas held back, gentle contrast and colour. */
    fun look(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val sw = max(2, w / 12); val sh = max(2, h / 12)
        val sm = Bitmap.createScaledBitmap(src, sw, sh, true)
        val sp = IntArray(sw * sh); sm.getPixels(sp, 0, sw, 0, 0, sw, sh); if (sm !== src) sm.recycle()
        val n = sw * sh
        val sr = FloatArray(n) { ((sp[it] shr 16) and 255) / 255f }
        val sg = FloatArray(n) { ((sp[it] shr 8) and 255) / 255f }
        val sb = FloatArray(n) { (sp[it] and 255) / 255f }
        val tmp = FloatArray(n)
        blur(sr, sw, sh, 1, tmp); blur(sg, sw, sh, 1, tmp); blur(sb, sw, sh, 1, tmp)
        val sy = FloatArray(n) { 0.299f * sr[it] + 0.587f * sg[it] + 0.114f * sb[it] }
        val base = sy.copyOf(); blur(base, sw, sh, 3, tmp); blur(base, sw, sh, 3, tmp)
        val x0 = IntArray(w); val x1 = IntArray(w); val xt = FloatArray(w)
        for (x in 0 until w) {
            val f = ((x + 0.5f) * sw / w - 0.5f).coerceIn(0f, sw - 1f)
            x0[x] = f.toInt(); x1[x] = minOf(sw - 1, x0[x] + 1); xt[x] = f - x0[x]
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        parRows(h) { ys, ye ->
        val row = IntArray(w)
        for (y in ys until ye) {
            src.getPixels(row, 0, w, 0, y, w, 1)
            val fy = ((y + 0.5f) * sh / h - 0.5f).coerceIn(0f, sh - 1f)
            val y0 = fy.toInt(); val y1 = minOf(sh - 1, y0 + 1); val yt = fy - y0
            for (x in 0 until w) {
                val a = y0 * sw + x0[x]; val b = y0 * sw + x1[x]; val c = y1 * sw + x0[x]; val d = y1 * sw + x1[x]
                val tx = xt[x]
                fun at(m: FloatArray): Float { val top = m[a] + (m[b] - m[a]) * tx; val bot = m[c] + (m[d] - m[c]) * tx; return top + (bot - top) * yt }
                val bs = at(base)
                val px = row[x]
                val r = ((px shr 16) and 255) / 255f; val g = ((px shr 8) and 255) / 255f; val bl = (px and 255) / 255f
                val ly = 0.299f * r + 0.587f * g + 0.114f * bl
                val gl = Math.pow((0.5f / (bs + 0.08f)).toDouble(), 0.3).toFloat().coerceIn(0.82f, 1.8f)
                val y1v = (ly * gl).coerceIn(0f, 1f)
                val y2 = y1v + 0.25f * (y1v * y1v * (3f - 2f * y1v) - y1v)
                val gain = (y2 / max(ly, 0.004f)).coerceAtMost(4f)
                val wgt = 0.65f * (1f - smooth(0.08f, 0.45f, ly))
                val sY = at(sy)
                var cr = r - ly; var cg = g - ly; var cb = bl - ly
                cr += ((at(sr) - sY) - cr) * wgt; cg += ((at(sg) - sY) - cg) * wgt; cb += ((at(sb) - sY) - cb) * wgt
                cr *= 1.1f; cg *= 1.1f; cb *= 1.1f
                val ro = ((ly + cr) * gain).coerceIn(0f, 1f); val go = ((ly + cg) * gain).coerceIn(0f, 1f); val bo = ((ly + cb) * gain).coerceIn(0f, 1f)
                row[x] = (255 shl 24) or ((ro * 255f + 0.5f).toInt() shl 16) or ((go * 255f + 0.5f).toInt() shl 8) or (bo * 255f + 0.5f).toInt()
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        }
        return out
    }

    // ---- Sharpening, Portrait (background blur), Document ---------------------------------------------------------------------------

    /** How much brightness noise to remove before Look lifts the shadows (0 none .. 1 strong); the camera sets it from the ISO it measured. */
    @Volatile var noise = 0.35f

    /** Edge-aware smoothing of brightness in dark areas: neighbours that look alike are averaged, edges and texture above the noise level are kept. */
    fun denoise(src: Bitmap, amount: Float): Bitmap {
        val w = src.width; val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val thr = 14f + 26f * amount   // how different (0..255) a neighbour may be and still count as the same surface
        parRows(h) { ys, ye ->
            var prev = IntArray(w); var cur = IntArray(w); var next = IntArray(w)
            val res = IntArray(w)
            src.getPixels(cur, 0, w, 0, ys, w, 1); src.getPixels(prev, 0, w, 0, max(0, ys - 1), w, 1)
            for (y in ys until ye) {
                if (y + 1 < h) src.getPixels(next, 0, w, 0, y + 1, w, 1) else System.arraycopy(cur, 0, next, 0, w)
                for (x in 0 until w) {
                    val c = cur[x]
                    val cl = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
                    val dark = 1f - smooth(40f, 150f, cl)
                    val k = amount * (0.35f + 0.65f * dark)
                    if (k < 0.05f) { res[x] = c; continue }
                    var sl = 0f; var sw2 = 0f
                    for (dy in -1..1) {
                        val row = if (dy < 0) prev else if (dy == 0) cur else next
                        for (dx in -1..1) {
                            val xx = (x + dx).coerceIn(0, w - 1); val q = row[xx]
                            val l = 0.299f * ((q shr 16) and 255) + 0.587f * ((q shr 8) and 255) + 0.114f * (q and 255)
                            val d = Math.abs(l - cl)
                            val wt = if (d >= thr) 0f else 1f - d / thr
                            sl += l * wt; sw2 += wt
                        }
                    }
                    if (sw2 <= 0f) { res[x] = c; continue }
                    // Only the brightness moves toward the smoothed value; every pixel keeps its own colour.
                    val dl = (sl / sw2 - cl) * k
                    val r0 = (c shr 16) and 255; val g0 = (c shr 8) and 255; val b0 = c and 255
                    val ro = (r0 + dl).toInt().coerceIn(0, 255)
                    val go = (g0 + dl).toInt().coerceIn(0, 255)
                    val bo = (b0 + dl).toInt().coerceIn(0, 255)
                    res[x] = (255 shl 24) or (ro shl 16) or (go shl 8) or bo
                }
                out.setPixels(res, 0, w, 0, y, w, 1)
                val t = prev; prev = cur; cur = next; next = t
            }
        }
        return out
    }

    /** Sharpening strength for the next photo: gentle normally, stronger for zoomed shots (set by the camera before shooting). */
    @Volatile var sharp = 0.3f
    @Volatile var portraitOn = false
    @Volatile var docOn = false

    /** Unsharp mask on brightness only (so colour speckle is not boosted); returns a new bitmap. */
    fun sharpen(src: Bitmap, amount: Float): Bitmap {
        val w = src.width; val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        fun lum(c: Int) = 0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)
        parRows(h) { ys, ye ->
            var prev = IntArray(w); var cur = IntArray(w); var next = IntArray(w)
            val res = IntArray(w)
            src.getPixels(cur, 0, w, 0, ys, w, 1); src.getPixels(prev, 0, w, 0, max(0, ys - 1), w, 1)
            for (y in ys until ye) {
                if (y + 1 < h) src.getPixels(next, 0, w, 0, y + 1, w, 1) else System.arraycopy(cur, 0, next, 0, w)
                for (x in 0 until w) {
                    val c = cur[x]; val l = lum(c)
                    val bl = (l + lum(cur[max(0, x - 1)]) + lum(cur[minOf(w - 1, x + 1)]) + lum(prev[x]) + lum(next[x])) / 5f
                    val dd = ((l - bl) * amount).coerceIn(-30f, 30f)
                    val r = (((c shr 16) and 255) + dd).toInt().coerceIn(0, 255)
                    val g = (((c shr 8) and 255) + dd).toInt().coerceIn(0, 255)
                    val b = ((c and 255) + dd).toInt().coerceIn(0, 255)
                    res[x] = (255 shl 24) or (r shl 16) or (g shl 8) or b
                }
                out.setPixels(res, 0, w, 0, y, w, 1)
                val t = prev; prev = cur; cur = next; next = t
            }
        }
        return out
    }

    private var streamSeg: com.google.mlkit.vision.segmentation.Segmenter? = null

    /**
     * Finds every person in a small copy of the viewfinder (faces, backs, whole bodies) and returns one frame per person as fractions
     * of the picture (0..1). Slow-ish: call it from a background thread, a couple of times a second at most.
     */
    @Synchronized
    fun findPeople(bmp: Bitmap): List<RectF> {
        val seg = streamSeg ?: Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build()).also { streamSeg = it }
        val mask = Tasks.await(seg.process(InputImage.fromBitmap(bmp, 0)), 5, TimeUnit.SECONDS)
        val mw = mask.width; val mh = mask.height
        val bb = mask.buffer; bb.rewind()
        val m = FloatArray(mw * mh); bb.asFloatBuffer().get(m)
        val seen = BooleanArray(mw * mh); val stack = IntArray(mw * mh)
        val out = ArrayList<RectF>()
        val minArea = mw * mh * 0.004f
        for (start in 0 until mw * mh) {
            if (m[start] < 0.5f || seen[start]) continue
            var sp = 0; stack[sp++] = start; seen[start] = true
            var area = 0; var x0 = mw; var y0 = mh; var x1 = 0; var y1 = 0
            while (sp > 0) {
                val i = stack[--sp]; val x = i % mw; val y = i / mw; area++
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                if (x > 0 && m[i - 1] >= 0.5f && !seen[i - 1]) { seen[i - 1] = true; stack[sp++] = i - 1 }
                if (x < mw - 1 && m[i + 1] >= 0.5f && !seen[i + 1]) { seen[i + 1] = true; stack[sp++] = i + 1 }
                if (y > 0 && m[i - mw] >= 0.5f && !seen[i - mw]) { seen[i - mw] = true; stack[sp++] = i - mw }
                if (y < mh - 1 && m[i + mw] >= 0.5f && !seen[i + mw]) { seen[i + mw] = true; stack[sp++] = i + mw }
            }
            if (area >= minArea) out.add(RectF(x0.toFloat() / mw, y0.toFloat() / mh, (x1 + 1f) / mw, (y1 + 1f) / mh))
        }
        return out
    }

    /** Portrait: finds the people (ML Kit selfie segmentation, runs on the phone) and blurs everything else. Does nothing if nobody is found. */
    private fun portraitBlur(img: Bitmap) {
        try {
            val w = img.width; val h = img.height
            val k = 512f / max(w, h)
            val small = Bitmap.createScaledBitmap(img, max(2, (w * k).roundToInt()), max(2, (h * k).roundToInt()), true)
            val seg = Segmentation.getClient(SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE).build())
            val mask = try { Tasks.await(seg.process(InputImage.fromBitmap(small, 0)), 25, TimeUnit.SECONDS) } finally { seg.close(); small.recycle() }
            val mw = mask.width; val mh = mask.height
            val bb = mask.buffer; bb.rewind()
            val m = FloatArray(mw * mh); bb.asFloatBuffer().get(m)
            var cover = 0; for (v in m) if (v > 0.5f) cover++
            if (cover < m.size * 0.02f) return
            val tiny = Bitmap.createScaledBitmap(img, max(2, w / 12), max(2, h / 12), true)
            val bg = Bitmap.createScaledBitmap(tiny, w, h, true); tiny.recycle()
            val x0 = IntArray(w); val x1 = IntArray(w); val xt = FloatArray(w)
            for (x in 0 until w) {
                val f = ((x + 0.5f) * mw / w - 0.5f).coerceIn(0f, mw - 1f)
                x0[x] = f.toInt(); x1[x] = minOf(mw - 1, x0[x] + 1); xt[x] = f - x0[x]
            }
            val fr = IntArray(w); val br = IntArray(w)
            for (y in 0 until h) {
                img.getPixels(fr, 0, w, 0, y, w, 1); bg.getPixels(br, 0, w, 0, y, w, 1)
                val fy = ((y + 0.5f) * mh / h - 0.5f).coerceIn(0f, mh - 1f)
                val ya = fy.toInt(); val yb = minOf(mh - 1, ya + 1); val yt = fy - ya
                for (x in 0 until w) {
                    val top = m[ya * mw + x0[x]] + (m[ya * mw + x1[x]] - m[ya * mw + x0[x]]) * xt[x]
                    val bot = m[yb * mw + x0[x]] + (m[yb * mw + x1[x]] - m[yb * mw + x0[x]]) * xt[x]
                    val a = smooth(0.3f, 0.7f, top + (bot - top) * yt)
                    if (a >= 0.999f) continue
                    val f = fr[x]; val g = br[x]
                    val r = (((f shr 16) and 255) * a + ((g shr 16) and 255) * (1f - a)).toInt()
                    val gg = (((f shr 8) and 255) * a + ((g shr 8) and 255) * (1f - a)).toInt()
                    val b = ((f and 255) * a + (g and 255) * (1f - a)).toInt()
                    fr[x] = (255 shl 24) or (r shl 16) or (gg shl 8) or b
                }
                img.setPixels(fr, 0, w, 0, y, w, 1)
            }
            bg.recycle()
        } catch (_: Throwable) { }
    }


    /**
     * Finds the sheet of paper (the biggest bright area) and straightens it into a flat rectangle. Returns null when no clear
     * sheet is found, so the photo is then left as it is.
     */
    private fun docWarp(img: Bitmap): Bitmap? {
        val w = img.width; val h = img.height
        val k = 480f / max(w, h)
        val sw = max(8, (w * k).roundToInt()); val sh = max(8, (h * k).roundToInt())
        val sm = Bitmap.createScaledBitmap(img, sw, sh, true)
        val sp = IntArray(sw * sh); sm.getPixels(sp, 0, sw, 0, 0, sw, sh); sm.recycle()
        val lum = FloatArray(sw * sh) { (0.299f * ((sp[it] shr 16) and 255) + 0.587f * ((sp[it] shr 8) and 255) + 0.114f * (sp[it] and 255)) / 255f }
        val tmp = FloatArray(sw * sh); blur(lum, sw, sh, 3, tmp)
        // Otsu threshold: separates the light page from the darker table.
        val hist = IntArray(256); for (v in lum) hist[(v * 255f).toInt().coerceIn(0, 255)]++
        val total = lum.size; var sumAll = 0L; for (i in 0 until 256) sumAll += i.toLong() * hist[i]
        var wB = 0; var sumB = 0L; var best = 0.0; var thr = 128
        for (t in 0 until 256) {
            wB += hist[t]; if (wB == 0) continue
            val wF = total - wB; if (wF == 0) break
            sumB += t.toLong() * hist[t]
            val mB = sumB.toDouble() / wB; val mF = (sumAll - sumB).toDouble() / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; thr = t }
        }
        val mask = BooleanArray(sw * sh) { lum[it] * 255f > thr }
        // Biggest connected bright area (flood fill).
        val seen = BooleanArray(sw * sh); val stack = IntArray(sw * sh)
        var bestSize = 0; var bestMinSum = 0; var bestMaxSum = 0; var bestMinDiff = 0; var bestMaxDiff = 0
        var bx = intArrayOf(0, 0, 0, 0); var by = intArrayOf(0, 0, 0, 0)   // TL, TR, BR, BL
        for (start in 0 until sw * sh) {
            if (!mask[start] || seen[start]) continue
            var sp2 = 0; stack[sp2++] = start; seen[start] = true
            var size = 0
            var minS = Int.MAX_VALUE; var maxS = Int.MIN_VALUE; var minD = Int.MAX_VALUE; var maxD = Int.MIN_VALUE
            val cx = IntArray(4); val cy = IntArray(4)
            while (sp2 > 0) {
                val i = stack[--sp2]; val x = i % sw; val y = i / sw; size++
                val sum = x + y; val diff = x - y
                if (sum < minS) { minS = sum; cx[0] = x; cy[0] = y }
                if (sum > maxS) { maxS = sum; cx[2] = x; cy[2] = y }
                if (diff > maxD) { maxD = diff; cx[1] = x; cy[1] = y }
                if (diff < minD) { minD = diff; cx[3] = x; cy[3] = y }
                if (x > 0 && mask[i - 1] && !seen[i - 1]) { seen[i - 1] = true; stack[sp2++] = i - 1 }
                if (x < sw - 1 && mask[i + 1] && !seen[i + 1]) { seen[i + 1] = true; stack[sp2++] = i + 1 }
                if (y > 0 && mask[i - sw] && !seen[i - sw]) { seen[i - sw] = true; stack[sp2++] = i - sw }
                if (y < sh - 1 && mask[i + sw] && !seen[i + sw]) { seen[i + sw] = true; stack[sp2++] = i + sw }
            }
            if (size > bestSize) { bestSize = size; bx = cx; by = cy }
        }
        if (bestSize < sw * sh * 0.15f || bestSize > sw * sh * 0.97f) return null
        fun dist(a: Int, b: Int) = Math.hypot((bx[a] - bx[b]).toDouble(), (by[a] - by[b]).toDouble()).toFloat()
        val top = dist(0, 1); val bottom = dist(3, 2); val left = dist(0, 3); val right = dist(1, 2)
        if (minOf(top, bottom, left, right) < 0.15f * min(sw, sh)) return null
        // A real page is close to its quadrilateral; a blob (e.g. a bright wall) is not.
        val quadArea = 0.5f * abs((bx[0] * by[1] - bx[1] * by[0]) + (bx[1] * by[2] - bx[2] * by[1]) + (bx[2] * by[3] - bx[3] * by[2]) + (bx[3] * by[0] - bx[0] * by[3]))
        if (bestSize < quadArea * 0.8f) return null
        val inv = 1f / k
        val src = floatArrayOf(bx[0] * inv, by[0] * inv, bx[1] * inv, by[1] * inv, bx[2] * inv, by[2] * inv, bx[3] * inv, by[3] * inv)
        var ow = (max(top, bottom) * inv).roundToInt(); var oh = (max(left, right) * inv).roundToInt()
        val longSide = max(ow, oh); if (longSide > 4000) { val f = 4000f / longSide; ow = (ow * f).roundToInt(); oh = (oh * f).roundToInt() }
        if (ow < 200 || oh < 200) return null
        val dst = floatArrayOf(0f, 0f, ow.toFloat(), 0f, ow.toFloat(), oh.toFloat(), 0f, oh.toFloat())
        val m = Matrix()
        if (!m.setPolyToPoly(src, 0, dst, 0, 4)) return null
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(img, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** Document: evens out the lighting (paper becomes white) and turns the page into clean grey text. */
    private fun docFlatten(img: Bitmap) {
        try {
            val w = img.width; val h = img.height
            val sw = max(2, w / 16); val sh = max(2, h / 16)
            val sm = Bitmap.createScaledBitmap(img, sw, sh, true)
            val sp = IntArray(sw * sh); sm.getPixels(sp, 0, sw, 0, 0, sw, sh); sm.recycle()
            val bgl = FloatArray(sw * sh) { (0.299f * ((sp[it] shr 16) and 255) + 0.587f * ((sp[it] shr 8) and 255) + 0.114f * (sp[it] and 255)) / 255f }
            val tmp = FloatArray(sw * sh); blur(bgl, sw, sh, 2, tmp)
            val row = IntArray(w)
            for (y in 0 until h) {
                img.getPixels(row, 0, w, 0, y, w, 1)
                val fy = ((y + 0.5f) * sh / h - 0.5f).coerceIn(0f, sh - 1f); val ya = fy.toInt(); val yb = minOf(sh - 1, ya + 1); val yt = fy - ya
                for (x in 0 until w) {
                    val fx = ((x + 0.5f) * sw / w - 0.5f).coerceIn(0f, sw - 1f); val xa = fx.toInt(); val xb = minOf(sw - 1, xa + 1); val xt = fx - xa
                    val t = bgl[ya * sw + xa] + (bgl[ya * sw + xb] - bgl[ya * sw + xa]) * xt
                    val b = bgl[yb * sw + xa] + (bgl[yb * sw + xb] - bgl[yb * sw + xa]) * xt
                    val bg = max(0.05f, t + (b - t) * yt)
                    val c = row[x]
                    val l = (0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)) / 255f
                    val v = (((l / bg) - 0.62f) / 0.34f).coerceIn(0f, 1f)
                    val g = (v * 255f + 0.5f).toInt()
                    row[x] = (255 shl 24) or (g shl 16) or (g shl 8) or g
                }
                img.setPixels(row, 0, w, 0, y, w, 1)
            }
        } catch (_: Throwable) { }
    }

    /**
     * Repairs an existing photo (from the gallery): levels and brightness evened out, brightness noise removed, shadows lifted (Look),
     * gentle sharpening. Uses the chosen Look preset but never Doc, Portrait or RTX. Returns an upright JPEG.
     */
    fun enhance(src: Bitmap, deg: Int): ByteArray {
        var cur: Bitmap = src; var own = false
        fun next(b: Bitmap?) { if (b != null) { if (own) cur.recycle(); cur = b; own = true } }
        try { next(autoLevels(cur)) } catch (_: Throwable) { }
        try { next(denoise(cur, 0.7f)) } catch (_: Throwable) { }
        try { next(look(cur)) } catch (_: Throwable) { }
        try { next(sharpen(cur, 0.5f)) } catch (_: Throwable) { }
        try { return renderRaw(cur, deg, null, pro = preset == 1, rtx = false, extras = false) } finally { if (own) cur.recycle() }
    }

    /** Stretches the tones of a flat or dark photo: black and white points from the histogram, and a gamma that brings the average to a pleasant level. */
    private fun autoLevels(src: Bitmap): Bitmap? {
        val w = src.width; val h = src.height
        val sm = Bitmap.createScaledBitmap(src, max(2, w / max(1, w / 160)), max(2, h / max(1, w / 160)), true)
        val sp = IntArray(sm.width * sm.height); sm.getPixels(sp, 0, sm.width, 0, 0, sm.width, sm.height); if (sm !== src) sm.recycle()
        val hist = IntArray(256); var sum = 0L
        for (c in sp) { val l = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8; hist[l]++; sum += l }
        val n = sp.size; val mean = sum.toFloat() / n / 255f
        var acc = 0; var lo = 0; var hi = 255
        for (i in 0..255) { acc += hist[i]; if (acc >= n * 0.005f) { lo = i; break } }
        acc = 0
        for (i in 255 downTo 0) { acc += hist[i]; if (acc >= n * 0.005f) { hi = i; break } }
        val lo2 = lo.coerceAtMost(30) / 255f; val hi2 = hi.coerceAtLeast(215) / 255f
        val stretchedMean = ((mean - lo2) / (hi2 - lo2)).coerceIn(0.02f, 0.98f)
        val gamma = (Math.log(0.42) / Math.log(stretchedMean.toDouble())).toFloat().coerceIn(0.6f, 1.15f)
        if (lo2 < 0.015f && hi2 > 0.98f && Math.abs(gamma - 1f) < 0.05f) return null   // already fine
        val lut = IntArray(256) { v -> (Math.pow(((v / 255f - lo2) / (hi2 - lo2)).coerceIn(0f, 1f).toDouble(), gamma.toDouble()) * 255.0 + 0.5).toInt().coerceIn(0, 255) }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        parRows(h) { ys, ye ->
            val row = IntArray(w)
            for (y in ys until ye) {
                src.getPixels(row, 0, w, 0, y, w, 1)
                for (x in 0 until w) { val c = row[x]; row[x] = (255 shl 24) or (lut[(c shr 16) and 255] shl 16) or (lut[(c shr 8) and 255] shl 8) or lut[c and 255] }
                out.setPixels(row, 0, w, 0, y, w, 1)
            }
        }
        return out
    }

    /** Draws [src] turned upright by [deg] through the colour matrix and returns it as a JPEG (the pixels are rotated, so it carries no EXIF turn). */
    fun render(src: Bitmap, deg: Int, cm: ColorMatrix?): ByteArray {
        var lit: Bitmap? = null
        if (lookOn) {
            val clean = if (noise > 0.08f) (try { denoise(src, noise) } catch (_: Throwable) { null }) else null
            lit = try { look(clean ?: src) } catch (_: Throwable) { null }
            clean?.recycle()
            if (lit != null && sharp > 0.02f) {
                val sh = try { sharpen(lit, sharp) } catch (_: Throwable) { null }
                if (sh != null) { lit.recycle(); lit = sh }
            }
        }
        try { return renderRaw(lit ?: src, deg, cm) } finally { lit?.recycle() }
    }

    /** Bright spots (lamps, windows, sun on roofs) get a soft halo: bright pass at 1/10 size, blurred by scaling down and up, then screened on. */
    private fun rtxGlow(img: Bitmap) {
        val sw = (img.width / 10).coerceAtLeast(8); val sh = (img.height / 10).coerceAtLeast(8)
        val small = Bitmap.createScaledBitmap(img, sw, sh, true)
        val px = IntArray(sw * sh); small.getPixels(px, 0, sw, 0, 0, sw, sh)
        for (i in px.indices) {
            val c = px[i]; val r = (c shr 16) and 255; val g = (c shr 8) and 255; val b = c and 255
            val l = (r * 77 + g * 150 + b * 29) shr 8
            val k = ((l - 190).coerceAtLeast(0) * 255 / 65)
            px[i] = (255 shl 24) or ((r * k / 255) shl 16) or ((g * k / 255) shl 8) or (b * k / 255)
        }
        small.setPixels(px, 0, sw, 0, 0, sw, sh)
        val tiny = Bitmap.createScaledBitmap(small, (sw / 4).coerceAtLeast(2), (sh / 4).coerceAtLeast(2), true)
        val glow = Bitmap.createScaledBitmap(tiny, img.width, img.height, true)
        val p = Paint(Paint.FILTER_BITMAP_FLAG).apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SCREEN); alpha = 150 }
        Canvas(img).drawBitmap(glow, 0f, 0f, p)
        small.recycle(); tiny.recycle(); glow.recycle()
    }

    /**
     * Pro grade, in place: local contrast ("clarity") from a heavily blurred copy, blue sky pushed deeper and a touch darker,
     * warm tones (stone, plaster, lit windows) warmer, and a light vignette.
     */
    private fun proGrade(img: Bitmap) {
        val w = img.width; val h = img.height
        val small = Bitmap.createScaledBitmap(img, max(2, w / 16), max(2, h / 16), true)
        val blur = Bitmap.createScaledBitmap(small, w, h, true); small.recycle()
        parRows(h) { ys, ye ->
            val row = IntArray(w); val bl = IntArray(w)
            for (y in ys until ye) {
                img.getPixels(row, 0, w, 0, y, w, 1); blur.getPixels(bl, 0, w, 0, y, w, 1)
                val vy = (y + 0.5f) / h * 2f - 1f
                for (x in 0 until w) {
                    val c = row[x]
                    var r = ((c shr 16) and 255) / 255f; var g = ((c shr 8) and 255) / 255f; var b = (c and 255) / 255f
                    val bc = bl[x]; val bly = (0.299f * ((bc shr 16) and 255) + 0.587f * ((bc shr 8) and 255) + 0.114f * (bc and 255)) / 255f
                    var ly = 0.299f * r + 0.587f * g + 0.114f * b
                    // clarity, fading out at the very dark and very bright ends so shadows stay clean and highlights do not clip
                    val edge = (ly * (1f - ly) * 4f).coerceIn(0f, 1f)
                    val ny = (ly + (ly - bly) * 0.45f * edge).coerceIn(0f, 1f)
                    val k = ny / max(ly, 0.004f)
                    r *= k; g *= k; b *= k; ly = ny
                    // sky: blue clearly above red, deeper and slightly darker
                    val blueness = ((b - r) / max(b, 0.05f) - 0.12f).coerceIn(0f, 0.5f) * 2f * ((b - g) / max(b, 0.05f) + 0.15f).coerceIn(0f, 1f)
                    if (blueness > 0f) {
                        val sat = 1f + 0.38f * blueness; val dim = 1f - 0.07f * blueness
                        r = (ly + (r - ly) * sat) * dim; g = (ly + (g - ly) * sat) * dim; b = (ly + (b - ly) * sat) * dim
                    }
                    // warm tones: red above blue, a little warmer and richer
                    val warm = ((r - b) / max(r, 0.05f) - 0.2f).coerceIn(0f, 0.5f) * 2f
                    if (warm > 0f) {
                        val sat = 1f + 0.14f * warm
                        r = (ly + (r - ly) * sat) * (1f + 0.025f * warm); g = ly + (g - ly) * sat; b = (ly + (b - ly) * sat) * (1f - 0.03f * warm)
                    }
                    val vx = (x + 0.5f) / w * 2f - 1f
                    val vig = 1f - 0.13f * ((vx * vx + vy * vy) / 2f).coerceIn(0f, 1f)
                    r *= vig; g *= vig; b *= vig
                    row[x] = (255 shl 24) or ((r.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 16) or ((g.coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 8) or (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                }
                img.setPixels(row, 0, w, 0, y, w, 1)
            }
        }
        blur.recycle()
    }

    private fun renderRaw(src: Bitmap, deg: Int, cm: ColorMatrix?, pro: Boolean = lookOn && preset == 1, rtx: Boolean = rtxOn, extras: Boolean = true): ByteArray {
        val swap = deg == 90 || deg == 270
        val rw = if (swap) src.height else src.width
        val rh = if (swap) src.width else src.height
        val out = Bitmap.createBitmap(rw, rh, Bitmap.Config.ARGB_8888)
        val mat = Matrix().apply { postTranslate(-src.width / 2f, -src.height / 2f); postRotate(deg.toFloat()); postTranslate(rw / 2f, rh / 2f) }
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val use = if (rtx) ColorMatrix().apply {
            val c = 1.07f; val t = 128f * (1f - c)
            set(floatArrayOf(c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f))
            cm?.let { postConcat(it) }
        } else cm
        if (use != null) paint.colorFilter = ColorMatrixColorFilter(use)
        Canvas(out).drawBitmap(src, mat, paint)
        if (pro) try { proGrade(out) } catch (_: Throwable) { }
        if (rtx) try { rtxGlow(out) } catch (_: Throwable) { }
        var fin = out
        if (extras && docOn) {
            val flat = try { docWarp(out) } catch (_: Throwable) { null }
            if (flat != null) { out.recycle(); fin = flat }
            docFlatten(fin)
        } else if (extras && portraitOn) portraitBlur(out)
        val bos = ByteArrayOutputStream()
        fin.compress(Bitmap.CompressFormat.JPEG, 95, bos)
        fin.recycle()
        return bos.toByteArray()
    }

    fun filterJpeg(bytes: ByteArray, cm: ColorMatrix?): ByteArray? {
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

    // ---- Clean shot: people who move through the frame disappear -----------------------------------------------------------

    private fun median(t: IntArray): Int {
        for (i in 1 until t.size) { val v = t[i]; var j = i - 1; while (j >= 0 && t[j] > v) { t[j + 1] = t[j]; j-- }; t[j + 1] = v }
        return t[t.size / 2]
    }

    /** A rectangle in the upright picture (0..1) expressed in the sensor-oriented pixels of the JPEG, which EXIF says to turn by [deg]. */
    private fun toDecoded(r: RectF, deg: Int): RectF = when (deg) {
        90 -> RectF(r.top, 1f - r.right, r.bottom, 1f - r.left)
        270 -> RectF(1f - r.bottom, r.left, 1f - r.top, r.right)
        180 -> RectF(1f - r.right, 1f - r.bottom, 1f - r.left, 1f - r.top)
        else -> r
    }

    /**
     * Several shots of the same scene a moment apart: every pixel takes the median of the shots, so whatever was only in one or two
     * of them (people walking past) vanishes and the empty background shows. [protect] (0..1, upright) is the main person, which is
     * taken from the middle shot instead so they are not smeared. People who stand still in every shot cannot be removed this way.
     */
    fun cleanMedian(frames: List<ByteArray>, protect: RectF?, userCm: ColorMatrix?): ByteArray? {
        val k = frames.size
        if (k < 3) return null
        val ref = k / 2
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frames[0], 0, frames[0].size, bounds)
        var sample = 1
        while ((bounds.outWidth / sample) * (bounds.outHeight / sample) > 4_000_000) sample *= 2
        var w = 0; var h = 0
        val px = ArrayList<IntArray>()
        for (f in frames) {
            val bmp = BitmapFactory.decodeByteArray(f, 0, f.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            if (w == 0) { w = bmp.width; h = bmp.height }
            if (bmp.width != w || bmp.height != h) { bmp.recycle(); return null }
            val a = IntArray(w * h); bmp.getPixels(a, 0, w, 0, 0, w, h); bmp.recycle(); px.add(a)
        }
        val lum = px.map { lumaOf(it) }
        val shifts = Array(k) { if (it == ref) intArrayOf(0, 0) else shiftTo(lum[it], lum[ref], w, h) }
        val deg = exifDegrees(frames[ref])
        val pr = protect?.let { toDecoded(it, deg) }
        val feather = max(4f, w * 0.03f)
        val out = IntArray(w * h)
        val tr = IntArray(k); val tg = IntArray(k); val tb = IntArray(k)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val rc = px[ref][i]
                var alpha = 0f
                if (pr != null) {
                    val dx = max(max(pr.left * w - x, x - pr.right * w), 0f); val dy = max(max(pr.top * h - y, y - pr.bottom * h), 0f)
                    alpha = (1f - Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat() / feather).coerceIn(0f, 1f)
                }
                if (alpha >= 1f) { out[i] = rc; continue }
                for (j in 0 until k) {
                    val c = px[j][(y + shifts[j][1]).coerceIn(0, h - 1) * w + (x + shifts[j][0]).coerceIn(0, w - 1)]
                    tr[j] = (c shr 16) and 255; tg[j] = (c shr 8) and 255; tb[j] = c and 255
                }
                var r8 = median(tr); var g8 = median(tg); var b8 = median(tb)
                if (alpha > 0f) {
                    r8 = (r8 + ((rc shr 16 and 255) - r8) * alpha).toInt(); g8 = (g8 + ((rc shr 8 and 255) - g8) * alpha).toInt(); b8 = (b8 + ((rc and 255) - b8) * alpha).toInt()
                }
                out[i] = (255 shl 24) or (r8 shl 16) or (g8 shl 8) or b8
            }
        }
        val bmp = Bitmap.createBitmap(out, w, h, Bitmap.Config.ARGB_8888)
        return try { render(bmp, deg, userCm) } finally { bmp.recycle() }
    }

    // ---- Night / noise: average several shots ------------------------------------------------------------------------------------

    /**
     * Averages several shots of the same scene (lined up first): the picture stays the same and the noise drops by about the square
     * root of the number of shots. Works strip by strip at full resolution, so it needs little memory.
     */
    fun stackMean(frames: List<ByteArray>, userCm: ColorMatrix?): ByteArray? {
        val k = frames.size
        if (k < 2) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frames[k / 2], 0, frames[k / 2].size, bounds)
        val w = bounds.outWidth; val h = bounds.outHeight
        if (w <= 0 || h <= 0) return null
        var sample = 1
        while ((w / sample) * (h / sample) > 900_000) sample *= 2
        var sw = 0; var sh = 0
        val lum = ArrayList<ByteArray>()
        for (f in frames) {
            val bmp = BitmapFactory.decodeByteArray(f, 0, f.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            if (sw == 0) { sw = bmp.width; sh = bmp.height }
            if (bmp.width != sw || bmp.height != sh) { bmp.recycle(); return null }
            val a = IntArray(sw * sh); bmp.getPixels(a, 0, sw, 0, 0, sw, sh); bmp.recycle(); lum.add(lumaOf(a))
        }
        // The sharpest shot becomes the reference: in dim light the hand shakes, and the others are lined up to it.
        val ref = (0 until k).maxByOrNull { i ->
            val l = lum[i]; var acc = 0L
            var y = 1
            while (y < sh - 1) { var x = 1; while (x < sw - 1) { val o = y * sw + x; val c = l[o].toInt() and 255; acc += Math.abs(c - (l[o + 1].toInt() and 255)) + Math.abs(c - (l[o + sw].toInt() and 255)); x += 2 }; y += 2 }
            acc
        } ?: (k / 2)
        val scale = w.toFloat() / sw
        val shifts = Array(k) {
            if (it == ref) intArrayOf(0, 0) else shiftTo(lum[it], lum[ref], sw, sh).let { s -> intArrayOf((s[0] * scale).roundToInt(), (s[1] * scale).roundToInt()) }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val strip = 192
        val nextStrip = java.util.concurrent.atomic.AtomicInteger(0)
        val strips = (h + strip - 1) / strip
        val err = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val workers = (0 until minOf(3, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1)).map {
            Thread {
                var decoders: List<BitmapRegionDecoder> = emptyList()
                try {
                    decoders = frames.map { BitmapRegionDecoder.newInstance(it, 0, it.size) }
                    val sr = IntArray(w * strip); val sg = IntArray(w * strip); val sb = IntArray(w * strip); val cnt = ByteArray(w * strip)
                    val row = IntArray(w * strip)
                    val rr = IntArray(w * strip); val rg = IntArray(w * strip); val rb2 = IntArray(w * strip)
                    while (true) {
                        val si = nextStrip.getAndIncrement(); if (si >= strips) break
                        val y0 = si * strip; val y1 = minOf(h, y0 + strip); val hh = y1 - y0
                        java.util.Arrays.fill(sr, 0); java.util.Arrays.fill(sg, 0); java.util.Arrays.fill(sb, 0); java.util.Arrays.fill(cnt, 0)
                        // The reference shot goes in first and decides what is real: another shot only counts at a pixel where it
                        // agrees with the reference (so moved, blurred or misaligned parts never smear into the picture).
                        run {
                            val rbm = decoders[ref].decodeRegion(Rect(0, y0, w, y1), null) ?: throw IllegalStateException("decode")
                            val rw = rbm.width; val rh = minOf(rbm.height, hh)
                            val px = IntArray(rbm.width * rbm.height); rbm.getPixels(px, 0, rbm.width, 0, 0, rbm.width, rbm.height); rbm.recycle()
                            for (yy in 0 until rh) for (xx in 0 until minOf(rw, w)) {
                                val c = px[yy * rbm.width + xx]; val i = yy * w + xx
                                rr[i] = (c shr 16) and 255; rg[i] = (c shr 8) and 255; rb2[i] = c and 255
                                sr[i] = rr[i]; sg[i] = rg[i]; sb[i] = rb2[i]; cnt[i] = 1
                            }
                        }
                        for (j in 0 until k) {
                            if (j == ref) continue
                            val dx = shifts[j][0]; val dy = shifts[j][1]
                            val l = max(0, dx); val r = minOf(w, w + dx); val t = max(0, y0 + dy); val bt = minOf(h, y1 + dy)
                            if (r <= l || bt <= t) continue
                            val rb = decoders[j].decodeRegion(Rect(l, t, r, bt), null) ?: continue
                            val rw = rb.width; val rh = rb.height
                            val px = IntArray(rw * rh); rb.getPixels(px, 0, rw, 0, 0, rw, rh); rb.recycle()
                            for (yy in 0 until rh) {
                                val oy = t + yy - dy - y0
                                if (oy < 0 || oy >= hh) continue
                                for (xx in 0 until rw) {
                                    val ox = l + xx - dx
                                    if (ox < 0 || ox >= w) continue
                                    val c = px[yy * rw + xx]; val i = oy * w + ox
                                    val cr = (c shr 16) and 255; val cg = (c shr 8) and 255; val cb = c and 255
                                    if (abs(cr - rr[i]) + abs(cg - rg[i]) + abs(cb - rb2[i]) > 70) continue
                                    sr[i] += cr; sg[i] += cg; sb[i] += cb; cnt[i]++
                                }
                            }
                        }
                        for (i in 0 until w * hh) {
                            val n = max(1, cnt[i].toInt())
                            row[i] = (255 shl 24) or ((sr[i] / n) shl 16) or ((sg[i] / n) shl 8) or (sb[i] / n)
                        }
                        out.setPixels(row, 0, w, 0, y0, w, hh)
                    }
                } catch (t: Throwable) { err.set(t) } finally { decoders.forEach { it.recycle() } }
            }.also { it.start() }
        }
        workers.forEach { it.join() }
        err.get()?.let { out.recycle(); throw it }
        return try { render(out, exifDegrees(frames[ref]), userCm) } finally { out.recycle() }
    }
}
