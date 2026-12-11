package org.anthezis.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Draws a rounded frame around every face the camera finds; the biggest one (the one that is focused) is in the accent colour. */
class FaceOverlay(ctx: Context, private val accent: Int) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var rects: List<RectF> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2f * d; setShadowLayer(3f * d, 0f, 0f, 0x88000000.toInt())
    }

    /** [list] is sorted so the biggest face comes first. */
    fun set(list: List<RectF>) {
        val sorted = list.sortedByDescending { it.width() * it.height() }
        if (sorted.isEmpty() && rects.isEmpty()) return
        rects = sorted; invalidate()
    }

    override fun onDraw(c: Canvas) {
        for ((i, r) in rects.withIndex()) {
            paint.color = if (i == 0) accent else 0xCCFFFFFF.toInt()
            val pad = 4f * d
            c.drawRoundRect(r.left - pad, r.top - pad, r.right + pad, r.bottom + pad, 10f * d, 10f * d, paint)
        }
    }
}

/** Thin frames around whole people (also seen from behind), found by the person detector; the face frames are drawn separately. */
class PeopleOverlay(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var rects: List<RectF> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * d; color = 0xAAFFFFFF.toInt(); setShadowLayer(2f * d, 0f, 0f, 0x88000000.toInt())
    }

    fun set(list: List<RectF>) {
        if (list.isEmpty() && rects.isEmpty()) return
        rects = list; invalidate()
    }

    override fun onDraw(c: Canvas) {
        for (r in rects) c.drawRoundRect(r, 8f * d, 8f * d, paint)
    }
}
