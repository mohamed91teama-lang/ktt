package com.unioncnc.laserguide

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import java.util.ArrayDeque
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

data class DetectionResult(
    val found: Boolean,
    val bx: Float = 0f,
    val by: Float = 0f,
    val area: Float = 0f,
    val coreFound: Boolean = false,
    val coverage: Float = 0f,
    val nTotal: Int = 0,
    val nArea: Int = 0,
    val nShape: Int = 0,
    val dirState: String = "center",
    val ex: Float = 0f,
    val ey: Float = 0f,
    val dist: Float = 0f,
    val centered: Boolean = false
)

class LaserDetector {
    // Process on 320x240 grid for fast real-time detection, scale coords back to 960x720
    private val procW = 320
    private val procH = 240
    private val scaleX = AppSettings.LOGICAL_W.toFloat() / procW
    private val scaleY = AppSettings.LOGICAL_H.toFloat() / procH

    private val redMask = ByteArray(procW * procH)
    private val whiteMask = ByteArray(procW * procH)
    private val visited = IntArray(procW * procH)
    private val queue = IntArray(procW * procH)
    private val maskPixels = IntArray(procW * procH)
    private val maskBitmap = Bitmap.createBitmap(procW, procH, Bitmap.Config.ARGB_8888)

    private val cosTable = FloatArray(120) { cos(2.0 * PI * it / 120.0).toFloat() }
    private val sinTable = FloatArray(120) { sin(2.0 * PI * it / 120.0).toFloat() }

    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val paintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        isFakeBoldText = true
    }

    private data class Blob(
        val cx: Float,
        val cy: Float,
        val area: Float,
        val aspect: Float,
        val coverage: Float = 0f,
        val haloOk: Boolean = false
    )

    fun processFrame(
        source: Bitmap,
        settings: AppSettings
    ): Triple<Bitmap, Bitmap, DetectionResult> {
        val W = AppSettings.LOGICAL_W
        val H = AppSettings.LOGICAL_H

        val cxOrig = settings.centerX.toFloat()
        val cyOrig = settings.centerY.toFloat()
        val tolOrig = settings.centerTol.toFloat()
        val roiROrig = settings.roiRadius.toFloat()

        val zoomActive = settings.enlargeCircle
        val zoomFactor = if (zoomActive) 2.0f else 1.0f

        // Build fixed 960x720 output frame
        val outBmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBmp)

        val cx: Float
        val cy: Float
        val roiR: Float
        val tol: Float

        if (zoomActive) {
            val cropW = (W / zoomFactor).toInt()
            val cropH = (H / zoomFactor).toInt()
            val x1 = max(0f, min((W - cropW).toFloat(), cxOrig - cropW / 2f))
            val y1 = max(0f, min((H - cropH).toFloat(), cyOrig - cropH / 2f))

            val srcW = source.width
            val srcH = source.height
            val sRect = android.graphics.Rect(
                (x1 * srcW / W).toInt(),
                (y1 * srcH / H).toInt(),
                ((x1 + cropW) * srcW / W).toInt(),
                ((y1 + cropH) * srcH / H).toInt()
            )
            val dRect = android.graphics.Rect(0, 0, W, H)
            canvas.drawBitmap(source, sRect, dRect, null)

            cx = (cxOrig - x1) * W / cropW
            cy = (cyOrig - y1) * H / cropH
            roiR = roiROrig * zoomFactor
            tol = tolOrig * zoomFactor
        } else {
            val sRect = android.graphics.Rect(0, 0, source.width, source.height)
            val dRect = android.graphics.Rect(0, 0, W, H)
            canvas.drawBitmap(source, sRect, dRect, null)
            cx = cxOrig
            cy = cyOrig
            roiR = roiROrig
            tol = tolOrig
        }

        // Downscale for fast pixel processing
        val small = Bitmap.createScaledBitmap(outBmp, procW, procH, false)
        val pixels = IntArray(procW * procH)
        small.getPixels(pixels, 0, procW, 0, 0, procW, procH)
        small.recycle()

        val pCx = cx / scaleX
        val pCy = cy / scaleY
        val pRoiR2 = (roiR / scaleX) * (roiR / scaleX)

        val sMinNorm = settings.sMin / 255f
        val vMinNorm = settings.vMin / 255f
        val whiteSMinNorm = settings.whiteSMax / 255f
        val whiteVMinNorm = settings.whiteMin / 255f

        for (y in 0 until procH) {
            val dy = y - pCy
            val rowOff = y * procW
            for (x in 0 until procW) {
                val idx = rowOff + x
                val dx = x - pCx
                if (dx * dx + dy * dy > pRoiR2) {
                    redMask[idx] = 0
                    whiteMask[idx] = 0
                    maskPixels[idx] = Color.BLACK
                    continue
                }

                val c = pixels[idx]
                val r = ((c shr 16) and 0xFF)
                val g = ((c shr 8) and 0xFF)
                val b = (c and 0xFF)

                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val delta = mx - mn

                val v = mx / 255f
                val s = if (mx == 0) 0f else delta.toFloat() / mx.toFloat()

                // Hue in 0..180 OpenCV scale
                val h = if (delta == 0) {
                    0f
                } else {
                    val hDeg = when (mx) {
                        r -> 60f * (((g - b).toFloat() / delta) % 6f)
                        g -> 60f * (((b - r).toFloat() / delta) + 2f)
                        else -> 60f * (((r - g).toFloat() / delta) + 4f)
                    }
                    val fixed = if (hDeg < 0f) hDeg + 360f else hDeg
                    fixed / 2f
                }

                val isRed = ((h <= 12f) || (h >= 168f)) && s >= sMinNorm && v >= vMinNorm
                val isWhite = s <= whiteSMinNorm && v >= whiteVMinNorm

                redMask[idx] = if (isRed) 1 else 0
                whiteMask[idx] = if (isWhite) 1 else 0
                maskPixels[idx] = if (isRed) Color.WHITE else Color.BLACK
            }
        }
        maskBitmap.setPixels(maskPixels, 0, procW, 0, 0, procW, procH)

        // Find red blobs (for stats + red-only mode)
        val areaScale = scaleX * scaleY
        val minRedAreaLogical = settings.minArea * zoomFactor * zoomFactor
        val minRedAreaProc = max(1f, minRedAreaLogical / areaScale)
        val redBlobs = findBlobs(redMask, 1)

        var nTotal = redBlobs.size
        var nArea = 0
        var nShape = 0
        var bestRed: Blob? = null

        for (b in redBlobs) {
            if (b.area < minRedAreaProc) continue
            nArea++
            if (settings.filterShape && b.aspect < settings.aspectMin) {
                nShape++
                continue
            }
            if (bestRed == null || b.area > bestRed.area) {
                bestRed = b
            }
        }

        val result: DetectionResult
        if (settings.useWhiteCore) {
            val whiteBlobs = findBlobs(whiteMask, 2)
            val minWhiteProc = max(1f, (4f * zoomFactor * zoomFactor) / areaScale)
            val candidates = ArrayList<Blob>()

            for (wb in whiteBlobs) {
                if (wb.area < minWhiteProc) continue
                val (ok, cov) = verifyHalo(redMask, wb.cx, wb.cy, wb.area, settings, zoomFactor)
                candidates.add(wb.copy(coverage = cov, haloOk = ok))
            }

            if (candidates.isEmpty()) {
                result = DetectionResult(found = false, nTotal = nTotal, nArea = nArea, nShape = nShape)
            } else {
                val valid = candidates.filter { it.haloOk }
                val pool = if (valid.isNotEmpty()) valid else candidates
                val best = pool.maxByOrNull { it.area * 1000f + it.aspect }!!
                val bx = best.cx * scaleX
                val by = best.cy * scaleY
                val ex = bx - cx
                val ey = by - cy
                val dist = sqrt(ex * ex + ey * ey)
                val centered = dist <= tol
                val dirState = getDirectionState(ex, ey, tol)
                result = DetectionResult(
                    found = true,
                    bx = bx,
                    by = by,
                    area = best.area * areaScale,
                    coreFound = true,
                    coverage = best.coverage,
                    nTotal = nTotal,
                    nArea = nArea,
                    nShape = nShape,
                    dirState = dirState,
                    ex = ex,
                    ey = ey,
                    dist = dist,
                    centered = centered
                )
            }
        } else {
            if (bestRed == null) {
                result = DetectionResult(found = false, nTotal = nTotal, nArea = nArea, nShape = nShape)
            } else {
                val bx = bestRed.cx * scaleX
                val by = bestRed.cy * scaleY
                val ex = bx - cx
                val ey = by - cy
                val dist = sqrt(ex * ex + ey * ey)
                val centered = dist <= tol
                val dirState = getDirectionState(ex, ey, tol)
                result = DetectionResult(
                    found = true,
                    bx = bx,
                    by = by,
                    area = bestRed.area * areaScale,
                    coreFound = false,
                    coverage = 0f,
                    nTotal = nTotal,
                    nArea = nArea,
                    nShape = nShape,
                    dirState = dirState,
                    ex = ex,
                    ey = ey,
                    dist = dist,
                    centered = centered
                )
            }
        }

        // Draw overlays onto fixed 960x720 output bitmap
        drawOverlays(canvas, cx, cy, roiR, tol, zoomActive, zoomFactor, settings, result)

        return Triple(outBmp, maskBitmap.copy(Bitmap.Config.ARGB_8888, false), result)
    }

    private fun verifyHalo(
        mask: ByteArray,
        cx: Float,
        cy: Float,
        whiteArea: Float,
        settings: AppSettings,
        zoom: Float
    ): Pair<Boolean, Float> {
        val rWhite = sqrt(max(whiteArea, 1f) / PI.toFloat())
        val cfgIn = settings.haloRMin * zoom / scaleX
        val cfgOut = settings.haloRMax * zoom / scaleX

        val rIn = max(1, min(cfgIn, max(1f, rWhite * 0.7f)).toInt())
        val rOut = max(cfgOut, rWhite * 2.5f + 4f * zoom / scaleX).toInt()
        if (rOut <= rIn) return false to 0f

        var hits = 0
        for (i in 0 until 120) {
            val dx = cosTable[i]
            val dy = sinTable[i]
            var found = false
            for (r in rIn..rOut) {
                val x = (cx + dx * r).roundToInt()
                val y = (cy + dy * r).roundToInt()
                if (x in 0 until procW && y in 0 until procH) {
                    if (mask[y * procW + x].toInt() != 0) {
                        found = true
                        break
                    }
                }
            }
            if (found) hits++
        }
        val cov = 100f * hits / 120f
        return (cov >= settings.haloCoverage) to cov
    }

    private fun findBlobs(mask: ByteArray, stamp: Int): List<Blob> {
        val out = ArrayList<Blob>()
        for (y in 0 until procH) {
            val rowOff = y * procW
            for (x in 0 until procW) {
                val start = rowOff + x
                if (mask[start].toInt() == 0 || visited[start] == stamp) continue

                var head = 0
                var tail = 0
                queue[tail++] = start
                visited[start] = stamp

                var sumX = 0L
                var sumY = 0L
                var count = 0
                var minX = x
                var maxX = x
                var minY = y
                var maxY = y

                while (head < tail) {
                    val idx = queue[head++]
                    val px = idx % procW
                    val py = idx / procW
                    sumX += px
                    sumY += py
                    count++
                    if (px < minX) minX = px
                    if (px > maxX) maxX = px
                    if (py < minY) minY = py
                    if (py > maxY) maxY = py

                    if (px > 0) {
                        val n = idx - 1
                        if (mask[n].toInt() != 0 && visited[n] != stamp) {
                            visited[n] = stamp; queue[tail++] = n
                        }
                    }
                    if (px + 1 < procW) {
                        val n = idx + 1
                        if (mask[n].toInt() != 0 && visited[n] != stamp) {
                            visited[n] = stamp; queue[tail++] = n
                        }
                    }
                    if (py > 0) {
                        val n = idx - procW
                        if (mask[n].toInt() != 0 && visited[n] != stamp) {
                            visited[n] = stamp; queue[tail++] = n
                        }
                    }
                    if (py + 1 < procH) {
                        val n = idx + procW
                        if (mask[n].toInt() != 0 && visited[n] != stamp) {
                            visited[n] = stamp; queue[tail++] = n
                        }
                    }
                }

                val bw = (maxX - minX + 1).toFloat()
                val bh = (maxY - minY + 1).toFloat()
                val aspect = min(bw, bh) / max(bw, bh)
                out.add(
                    Blob(
                        cx = sumX.toFloat() / count,
                        cy = sumY.toFloat() / count,
                        area = count.toFloat(),
                        aspect = aspect
                    )
                )
            }
        }
        return out
    }

    private fun getDirectionState(ex: Float, ey: Float, tol: Float): String {
        if (abs(ex) <= tol && abs(ey) <= tol) return "center"
        if (ex < -tol && ey < -tol) return "tl"
        if (ex > tol && ey < -tol) return "tr"
        if (ex < -tol && ey > tol) return "bl"
        if (ex > tol && ey > tol) return "br"
        if (ey < -tol) return "up"
        if (ey > tol) return "down"
        if (ex < -tol) return "left"
        if (ex > tol) return "right"
        return "center"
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

    private fun drawOverlays(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        roiR: Float,
        tol: Float,
        zoomActive: Boolean,
        zoomFactor: Float,
        settings: AppSettings,
        det: DetectionResult
    ) {
        val W = AppSettings.LOGICAL_W.toFloat()
        val H = AppSettings.LOGICAL_H.toFloat()

        // ROI circle
        paintStroke.color = if (zoomActive) Color.rgb(0, 200, 255) else Color.rgb(60, 180, 180)
        paintStroke.strokeWidth = if (zoomActive) 3f else 2f
        canvas.drawCircle(cx, cy, roiR, paintStroke)

        // Deadband circle + center crosshair
        paintStroke.color = Color.CYAN
        paintStroke.strokeWidth = 2.5f
        canvas.drawCircle(cx, cy, tol, paintStroke)
        canvas.drawLine(cx - 12f, cy, cx + 12f, cy, paintStroke)
        canvas.drawLine(cx, cy - 12f, cx, cy + 12f, paintStroke)

        if (zoomActive) {
            paintText.color = Color.rgb(0, 200, 255)
            paintText.textSize = 26f
            canvas.drawText("ZOOM ${zoomFactor.toInt()}x", 16f, 52f, paintText)
        }

        if (det.found) {
            val dotColor = if (det.centered) Color.rgb(0, 220, 0) else Color.rgb(255, 60, 0)
            if (det.coreFound || settings.useWhiteCore) {
                paintStroke.color = dotColor
                paintStroke.strokeWidth = 3f
                canvas.drawCircle(det.bx, det.by, 14f, paintStroke)
                paintStroke.color = Color.WHITE
                paintStroke.strokeWidth = 2f
                canvas.drawCircle(det.bx, det.by, 6f, paintStroke)
                paintFill.color = Color.WHITE
                canvas.drawCircle(det.bx, det.by, 3f, paintFill)
                paintStroke.color = Color.CYAN
                paintStroke.strokeWidth = 1.5f
                canvas.drawLine(det.bx - 12f, det.by, det.bx + 12f, det.by, paintStroke)
                canvas.drawLine(det.bx, det.by - 12f, det.bx, det.by + 12f, paintStroke)
            } else {
                paintFill.color = dotColor
                canvas.drawCircle(det.bx, det.by, 6f, paintFill)
            }

            if (settings.useWhiteCore && det.coreFound) {
                paintText.color = Color.rgb(0, 220, 0)
                paintText.textSize = 18f
                canvas.drawText("Halo ${det.coverage.toInt()}%", det.bx + 16f, det.by - 10f, paintText)
            }

            if (!det.centered) {
                drawArrowLine(canvas, det.bx, det.by, cx, cy, Color.rgb(255, 200, 0))
            }

            // Direction box (top-right)
            drawDirectionBox(canvas, det.dirState, det.ex, det.ey)

            // Bottom HUD
            val hudW = 480f
            val hudH = 98f
            val hudX = (W - hudW) / 2f
            val hudY = H - hudH - 12f
            paintFill.color = Color.argb(220, 20, 20, 20)
            canvas.drawRect(hudX, hudY, hudX + hudW, hudY + hudH, paintFill)
            paintStroke.color = Color.rgb(120, 120, 120)
            paintStroke.strokeWidth = 1.5f
            canvas.drawRect(hudX, hudY, hudX + hudW, hudY + hudH, paintStroke)

            if (det.centered) {
                paintText.color = Color.rgb(0, 220, 0)
                paintText.textSize = 42f
                canvas.drawText("CENTERED OK", hudX + 82f, hudY + 62f, paintText)
            } else {
                paintText.color = Color.rgb(255, 60, 0)
                paintText.textSize = 28f
                canvas.drawText(dirLabel(det.dirState), hudX + 20f, hudY + 38f, paintText)

                val dTxt = buildString {
                    if (det.ex < -tol) append("LEFT ")
                    else if (det.ex > tol) append("RIGHT ")
                    if (det.ey < -tol) append("UP ")
                    else if (det.ey > tol) append("DOWN ")
                }.trim()
                paintText.color = Color.rgb(255, 200, 0)
                paintText.textSize = 22f
                canvas.drawText("$dTxt  |  ${"%.1f".format(det.dist)} px", hudX + 20f, hudY + 78f, paintText)
            }
        } else {
            val msg = if (settings.useWhiteCore && det.nArea > 0) "NO WHITE DOT IN RED" else "NO LASER IN ROI"
            paintText.color = Color.rgb(255, 60, 0)
            paintText.textSize = 26f
            canvas.drawText(msg, 16f, 34f, paintText)
        }

        // Footer watermark
        paintText.color = Color.rgb(170, 170, 170)
        paintText.textSize = 15f
        canvas.drawText("union |  01093087546", 12f, H - 12f, paintText)
    }

    private fun drawArrowLine(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int) {
        paintStroke.color = color
        paintStroke.strokeWidth = 3f
        canvas.drawLine(x1, y1, x2, y2, paintStroke)
        val angle = kotlin.math.atan2(y2 - y1, x2 - x1)
        val len = 18f
        val spread = 0.45f
        canvas.drawLine(
            x2, y2,
            x2 - len * cos(angle - spread),
            y2 - len * sin(angle - spread),
            paintStroke
        )
        canvas.drawLine(
            x2, y2,
            x2 - len * cos(angle + spread),
            y2 - len * sin(angle + spread),
            paintStroke
        )
    }

    private fun drawCurvedArrow(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        startDeg: Float,
        sweepDeg: Float,
        color: Int
    ) {
        paintStroke.color = color
        paintStroke.strokeWidth = 3f
        val oval = RectF(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(oval, startDeg, sweepDeg, false, paintStroke)

        val endRad = Math.toRadians((startDeg + sweepDeg).toDouble()).toFloat()
        val px = cx + radius * cos(endRad)
        val py = cy + radius * sin(endRad)
        val sgn = if (sweepDeg >= 0f) 1f else -1f
        val tx = -sin(endRad) * sgn
        val ty = cos(endRad) * sgn
        val bx = -tx
        val by = -ty
        val nx = -ty
        val ny = tx
        val headLen = 9f
        val headW = 6f
        canvas.drawLine(px, py, px + bx * headLen + nx * headW, py + by * headLen + ny * headW, paintStroke)
        canvas.drawLine(px, py, px + bx * headLen - nx * headW, py + by * headLen - ny * headW, paintStroke)
    }

    private fun drawDirectionBox(canvas: Canvas, state: String, ex: Float, ey: Float) {
        val boxW = 220f
        val boxH = 250f
        val x0 = AppSettings.LOGICAL_W - boxW - 12f
        val y0 = 12f

        paintFill.color = Color.argb(220, 16, 16, 16)
        canvas.drawRect(x0, y0, x0 + boxW, y0 + boxH, paintFill)
        paintStroke.color = Color.rgb(0, 217, 255)
        paintStroke.strokeWidth = 2f
        canvas.drawRect(x0, y0, x0 + boxW, y0 + boxH, paintStroke)

        paintText.color = if (state == "center") Color.rgb(0, 220, 0) else Color.rgb(255, 200, 0)
        paintText.textSize = 20f
        canvas.drawText(dirLabel(state), x0 + 14f, y0 + 28f, paintText)

        val dcx = x0 + boxW / 2f
        val dcy = y0 + 108f
        val R = 48f
        paintFill.color = Color.rgb(25, 85, 185)
        canvas.drawCircle(dcx, dcy, R, paintFill)
        paintStroke.color = Color.rgb(235, 235, 235)
        paintStroke.strokeWidth = 2.5f
        canvas.drawCircle(dcx, dcy, R, paintStroke)

        val dxDir = when (state) {
            "tl", "bl", "left" -> -1f
            "tr", "br", "right" -> 1f
            else -> 0f
        }
        val dyDir = when (state) {
            "tl", "tr", "up" -> -1f
            "bl", "br", "down" -> 1f
            else -> 0f
        }

        val wx: Float
        val wy: Float
        if (state == "center") {
            wx = dcx; wy = dcy
        } else {
            var nx = max(-1f, min(1f, ex / 180f))
            var ny = max(-1f, min(1f, ey / 180f))
            if (dxDir != 0f && abs(nx) < 0.35f) nx = 0.55f * dxDir
            if (dyDir != 0f && abs(ny) < 0.35f) ny = 0.55f * dyDir
            wx = dcx + nx * R * 0.62f
            wy = dcy + ny * R * 0.62f
        }

        paintFill.color = Color.WHITE
        canvas.drawCircle(wx, wy, 7f, paintFill)
        paintStroke.color = Color.rgb(40, 40, 40)
        paintStroke.strokeWidth = 1.5f
        canvas.drawCircle(wx, wy, 8f, paintStroke)

        if (state == "center") {
            paintText.color = Color.rgb(0, 220, 0)
            paintText.textSize = 26f
            canvas.drawText("OK", dcx - 18f, y0 + boxH - 18f, paintText)
            return
        }

        val ay = dcy + R + 34f
        val lx = dcx - 34f
        val rx = dcx + 34f
        val arrColor = Color.rgb(255, 220, 120)

        when (state) {
            "tl" -> drawCurvedArrow(canvas, rx, ay - 4f, 20f, -95f, 110f, arrColor)
            "tr" -> drawCurvedArrow(canvas, lx, ay - 4f, 20f, 85f, -110f, arrColor)
            "bl" -> drawCurvedArrow(canvas, lx, ay - 4f, 20f, 75f, -120f, arrColor)
            "br" -> drawCurvedArrow(canvas, rx, ay - 4f, 20f, -85f, 120f, arrColor)
            "up" -> {
                drawCurvedArrow(canvas, lx, ay, 19f, 75f, -110f, arrColor)
                drawCurvedArrow(canvas, rx, ay, 19f, -75f, 110f, arrColor)
            }
            "down" -> {
                drawCurvedArrow(canvas, lx, ay, 19f, -35f, 110f, arrColor)
                drawCurvedArrow(canvas, rx, ay, 19f, 35f, -110f, arrColor)
            }
            "left" -> {
                drawCurvedArrow(canvas, lx, ay, 19f, 160f, -110f, arrColor)
                drawCurvedArrow(canvas, rx, ay, 19f, 20f, 110f, arrColor)
            }
            "right" -> {
                drawCurvedArrow(canvas, lx, ay, 19f, 105f, 90f, arrColor)
                drawCurvedArrow(canvas, rx, ay, 19f, 15f, -90f, arrColor)
            }
        }
    }
}
