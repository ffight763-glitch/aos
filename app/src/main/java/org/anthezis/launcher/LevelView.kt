package org.anthezis.launcher

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Camera level: a horizon line that tilts against the phone when it is held upright (turns to the accent colour at 0 degrees), and two
 * crosses that meet when the phone is held flat for shots from above. Fed with gravity / accelerometer values.
 */
class LevelView(ctx: Context, private val accent: Int) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var ax = 0f; private var ay = 9.8f; private var az = 0f
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 2.5f * d; setShadowLayer(3f * d, 0f, 0f, 0x99000000.toInt())
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = 13f * d; isFakeBoldText = true; setShadowLayer(3f * d, 0f, 0f, 0x99000000.toInt())
    }

    fun feed(x: Float, y: Float, z: Float) {
        ax += (x - ax) * 0.25f; ay += (y - ay) * 0.25f; az += (z - az) * 0.25f
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val cx = w / 2f; val cy = height / 2f
        val pitch = Math.toDegrees(atan2(az, hypot(ax, ay)).toDouble()).toFloat()
        val white = 0xFFFFFFFF.toInt(); val dim = 0x88FFFFFF.toInt()
        if (abs(pitch) > 70f) {
            // Flat: the fixed cross is where the phone should be, the ring moves like the bubble of a spirit level.
            val reach = w * 0.4f
            val dx = (ax / 2.5f * w * 0.3f).coerceIn(-reach, reach); val dy = (-ay / 2.5f * w * 0.3f).coerceIn(-reach, reach)
            val level = hypot(ax, ay) < 0.2f
            line.color = dim
            val a = 22f * d
            c.drawLine(cx - a, cy, cx + a, cy, line); c.drawLine(cx, cy - a, cx, cy + a, line)
            line.color = if (level) accent else white
            c.drawCircle(cx + dx, cy + dy, 20f * d, line)
            val tilt = Math.toDegrees(Math.asin((hypot(ax, ay) / 9.81f).coerceIn(0f, 1f).toDouble())).roundToInt()
            label.color = line.color
            c.drawText("$tilt°", cx, cy - 34f * d, label)
        } else {
            var roll = Math.toDegrees(atan2(ax, ay).toDouble()).toFloat()
            roll -= 90f * Math.round(roll / 90f)   // also level when the phone is held sideways
            val level = abs(roll) < 1f
            line.color = dim
            c.drawLine(cx - w * 0.46f, cy, cx - w * 0.36f, cy, line); c.drawLine(cx + w * 0.36f, cy, cx + w * 0.46f, cy, line)
            line.color = if (level) accent else white
            c.save(); c.rotate(roll, cx, cy)
            c.drawLine(cx - w * 0.31f, cy, cx - 22f * d, cy, line); c.drawLine(cx + 22f * d, cy, cx + w * 0.31f, cy, line)
            c.restore()
            label.color = line.color
            c.drawText("${abs(roll).roundToInt()}°", cx, cy - 16f * d, label)
        }
    }
}
