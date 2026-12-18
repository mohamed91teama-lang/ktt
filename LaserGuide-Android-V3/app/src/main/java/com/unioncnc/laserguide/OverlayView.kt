package com.unioncnc.laserguide

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class OverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var det: DetectionResult? = null
    private var settings: AppSettings? = null
    private var statusText: String = "Waiting for USB OTG camera..."
    private var showStatusOverlay: Boolean = true

    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val paintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true }

    fun updateState(newDet: DetectionResult?, newSettings: AppSettings, status: String, showStatus: Boolean) {
        det = newDet
        settings = newSettings
        statusText = status
        showStatusOverlay = showStatus
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val s = settings ?: return
        val W = AppSettings.LOGICAL_W.toFloat()
        val H = AppSettings.LOGICAL_H.toFloat()
        val scaleX = w / W
        val scaleY = h / H
        val scale = kotlin.math.min(scaleX, scaleY)
        val offsetX = (w - W * scale) * 0.5f
        val offsetY = (h - H * scale) * 0.5f

        canvas.save()
        canvas.translate(offsetX, offsetY)
        canvas.scale(scale, scale)

        val zoomActive = s.enlargeCircle
        val zoomFactor = if (zoomActive) 2.0f else 1.0f
        val cxOrig = s.centerX.toFloat()
        val cyOrig = s.centerY.toFloat()

        val cx: Float
        val cy: Float
        val roiR: Float
        val tol: Float

        if (zoomActive) {
            val cropW = W / zoomFactor
            val cropH = H / zoomFactor
            val x1 = (cxOrig - cropW * 0.5f).coerceIn(0f, W - cropW)
            val y1 = (cyOrig - cropH * 0.5f).coerceIn(0f, H - cropH)
            cx = (cxOrig - x1) * zoomFactor
            cy = (cyOrig - y1) * zoomFactor
            roiR = s.roiRadius * zoomFactor
            tol = s.centerTol * zoomFactor
        } else {
            cx = cxOrig
            cy = cyOrig
            roiR = s.roiRadius.toFloat()
            tol = s.centerTol.toFloat()
        }

        // True circular ROI & deadband
        paintStroke.color = if (zoomActive) Color.rgb(0, 200, 255) else Color.rgb(60, 180, 180)
        paintStroke.strokeWidth = if (zoomActive) 3f else 2f
        canvas.drawCircle(cx, cy, roiR, paintStroke)

        paintStroke.color = Color.CYAN
        paintStroke.strokeWidth = 2.5f
        canvas.drawCircle(cx, cy, tol, paintStroke)
        canvas.drawLine(cx - 12f, cy, cx + 12f, cy, paintStroke)
        canvas.drawLine(cx, cy - 12f, cx, cy + 12f, paintStroke)

        val d = det
        if (d != null) {
            // FPS badge (top-left)
            paintText.color = Color.rgb(0, 230, 160)
            paintText.textSize = 22f
            canvas.drawText("${"%.0f".format(d.fps)} FPS", 16f, 32f, paintText)
        }

        if (zoomActive) {
            paintText.color = Color.rgb(0, 200, 255)
            paintText.textSize = 24f
            canvas.drawText("ZOOM 2x", 16f, 62f, paintText)
        }

        if (showStatusOverlay) {
            paintFill.color = Color.argb(190, 0, 0, 0)
            canvas.drawRect(0f, H * 0.42f, W, H * 0.58f, paintFill)
            paintText.color = Color.rgb(255, 200, 0)
            paintText.textSize = 28f
            paintText.textAlign = Paint.Align.CENTER
            canvas.drawText(statusText, W * 0.5f, H * 0.51f, paintText)
            paintText.textAlign = Paint.Align.LEFT
        } else if (d != null && d.found) {
            val dotColor = if (d.centered) Color.rgb(0, 220, 0) else Color.rgb(255, 60, 0)
            if (d.coreFound || s.useWhiteCore) {
                paintStroke.color = dotColor
                paintStroke.strokeWidth = 3f
                canvas.drawCircle(d.bx, d.by, 14f, paintStroke)
                paintStroke.color = Color.WHITE
                paintStroke.strokeWidth = 2f
                canvas.drawCircle(d.bx, d.by, 6f, paintStroke)
                paintFill.color = Color.WHITE
                canvas.drawCircle(d.bx, d.by, 3f, paintFill)
                paintStroke.color = Color.CYAN
                paintStroke.strokeWidth = 1.5f
                canvas.drawLine(d.bx - 12f, d.by, d.bx + 12f, d.by, paintStroke)
                canvas.drawLine(d.bx, d.by - 12f, d.bx, d.by + 12f, paintStroke)
            } else {
                paintFill.color = dotColor
                canvas.drawCircle(d.bx, d.by, 6f, paintFill)
            }

            if (s.useWhiteCore && d.coreFound) {
                paintText.color = Color.rgb(0, 220, 0)
                paintText.textSize = 18f
                canvas.drawText("Halo ${d.coverage.toInt()}%", d.bx + 16f, d.by - 10f, paintText)
            }

            if (!d.centered) {
                drawArrowLine(canvas, d.bx, d.by, cx, cy, Color.rgb(255, 200, 0))
            }

            // Bottom HUD only (top-right blue direction box REMOVED per user request!)
            val hudW = 480f
            val hudH = 92f
            val hudX = (W - hudW) * 0.5f
            val hudY = H - hudH - 12f
            paintFill.color = Color.argb(215, 18, 18, 18)
            canvas.drawRect(hudX, hudY, hudX + hudW, hudY + hudH, paintFill)
            paintStroke.color = Color.rgb(110, 110, 110)
            paintStroke.strokeWidth = 1.5f
            canvas.drawRect(hudX, hudY, hudX + hudW, hudY + hudH, paintStroke)

            if (d.centered) {
                paintText.color = Color.rgb(0, 220, 0)
                paintText.textSize = 40f
                canvas.drawText("CENTERED OK", hudX + 86f, hudY + 60f, paintText)
            } else {
                paintText.color = Color.rgb(255, 70, 40)
                paintText.textSize = 26f
                canvas.drawText(dirLabel(d.dirState), hudX + 20f, hudY + 36f, paintText)

                val dTxt = buildString {
                    if (d.ex < -tol) append("LEFT ")
                    else if (d.ex > tol) append("RIGHT ")
                    if (d.ey < -tol) append("UP ")
                    else if (d.ey > tol) append("DOWN ")
                }.trim()
                paintText.color = Color.rgb(255, 200, 0)
                paintText.textSize = 21f
                canvas.drawText("$dTxt  |  ${"%.1f".format(d.dist)} px", hudX + 20f, hudY + 74f, paintText)
            }
        } else if (d != null) {
            val msg = if (s.useWhiteCore && d.nArea > 0) "NO WHITE DOT IN RED" else "NO LASER IN ROI"
            paintText.color = Color.rgb(255, 70, 40)
            paintText.textSize = 24f
            canvas.drawText(msg, 16f, 92f, paintText)
        }

        // Subtle footer credit
        paintText.color = Color.rgb(190, 190, 190)
        paintText.textSize = 15f
        canvas.drawText("union |  01093087546", 12f, H - 12f, paintText)

        canvas.restore()
    }

    private fun drawArrowLine(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int) {
        paintStroke.color = color
        paintStroke.strokeWidth = 3f
        canvas.drawLine(x1, y1, x2, y2, paintStroke)
        val angle = atan2(y2 - y1, x2 - x1)
        val len = 18f
        val spread = 0.45f
        canvas.drawLine(x2, y2, x2 - len * cos(angle - spread), y2 - len * sin(angle - spread), paintStroke)
        canvas.drawLine(x2, y2, x2 - len * cos(angle + spread), y2 - len * sin(angle + spread), paintStroke)
    }

    private fun dirLabel(state: String): String = when (state) {
        "center" -> "CENTERED OK"
        "tl" -> "TOP-LEFT"
        "tr" -> "TOP-RIGHT"
        "up" -> "TOP / UP"
        "left" -> "LEFT"
        "right" -> "RIGHT"
        "down" -> "BOTTOM / DOWN"
        "bl" -> "BOTTOM-LEFT"
        "br" -> "BOTTOM-RIGHT"
        else -> "CENTERED OK"
    }
}
