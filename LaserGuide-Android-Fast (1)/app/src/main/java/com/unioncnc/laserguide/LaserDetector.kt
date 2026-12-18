package com.unioncnc.laserguide

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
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
    val centered: Boolean = false,
    val fps: Float = 0f
)

class LaserDetector {
    // Fast detection grid (true 4:3 aspect ratio -> zero stretch, ~2ms/frame)
    private val procW = 240
    private val procH = 180
    private val logicalToProcX = procW.toFloat() / AppSettings.LOGICAL_W
    private val logicalToProcY = procH.toFloat() / AppSettings.LOGICAL_H
    private val procToLogicalX = AppSettings.LOGICAL_W.toFloat() / procW
    private val procToLogicalY = AppSettings.LOGICAL_H.toFloat() / procH

    private val redMask = ByteArray(procW * procH)
    private val whiteMask = ByteArray(procW * procH)
    private val visited = IntArray(procW * procH)
    private val queue = IntArray(procW * procH)
    private val maskPixels = IntArray(procW * procH)
    private val maskBitmaps = arrayOf(
        Bitmap.createBitmap(procW, procH, Bitmap.Config.ARGB_8888),
        Bitmap.createBitmap(procW, procH, Bitmap.Config.ARGB_8888)
    )

    // Reusable output bitmaps (double-buffered so UI thread never sees torn frames)
    private var outW = 480
    private var outH = 360
    private var outPixels = IntArray(outW * outH)
    private var outBitmaps = arrayOf(
        Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888),
        Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
    )
    private var bufIndex = 0
    private var lastFrameNs = System.nanoTime()
    private var smoothFps = 0f

    private val cosTable = FloatArray(72) { cos(2.0 * PI * it / 72.0).toFloat() }
    private val sinTable = FloatArray(72) { sin(2.0 * PI * it / 72.0).toFloat() }

    private val paintStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val paintFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val paintText = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFakeBoldText = true }

    private data class Blob(
        val cx: Float,
        val cy: Float,
        val area: Float,
        val aspect: Float,
        val coverage: Float = 0f,
        val haloOk: Boolean = false
    )

    private fun ensureOutputSize(w: Int, h: Int) {
        if (w == outW && h == outH) return
        outW = w
        outH = h
        outPixels = IntArray(w * h)
        outBitmaps = arrayOf(
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        )
    }

    /**
     * Direct NV21 -> ARGB output bitmap + fast HSV detection in a single pass.
     * ZERO JPEG compression/decompression, ZERO aspect-ratio distortion (circles stay true circles!).
     */
    fun processNv21(
        nv21: ByteArray,
        srcW: Int,
        srcH: Int,
        settings: AppSettings
    ): Triple<Bitmap, Bitmap, DetectionResult> {
        val preset = settings.currentPreset()
        ensureOutputSize(preset.width, preset.height)

        val curIdx = bufIndex
        bufIndex = (bufIndex + 1) and 1
        val outBmp = outBitmaps[curIdx]
        val maskBmp = maskBitmaps[curIdx]

        val W = AppSettings.LOGICAL_W.toFloat()
        val H = AppSettings.LOGICAL_H.toFloat()
        val cxOrig = settings.centerX.toFloat()
        val cyOrig = settings.centerY.toFloat()
        val tolOrig = settings.centerTol.toFloat()
        val roiROrig = settings.roiRadius.toFloat()

        val zoomActive = settings.enlargeCircle
        val zoomFactor = if (zoomActive) 2.0f else 1.0f

        val cxLog: Float
        val cyLog: Float
        val roiRLog: Float
        val tolLog: Float

        // Fit-center mapping from source (any aspect ratio) -> output (4:3)
        // Guarantees uniform X and Y scale so circles NEVER become ovals!
        val fitScale = min(outW.toFloat() / srcW, outH.toFloat() / srcH)
        val drawnW = srcW * fitScale
        val drawnH = srcH * fitScale
        val padX = (outW - drawnW) * 0.5f
        val padY = (outH - drawnH) * 0.5f

        val effScale: Float
        val srcOriginX: Float
        val srcOriginY: Float

        if (zoomActive) {
            val cropWLog = W / zoomFactor
            val cropHLog = H / zoomFactor
            val x1Log = max(0f, min(W - cropWLog, cxOrig - cropWLog * 0.5f))
            val y1Log = max(0f, min(H - cropHLog, cyOrig - cropHLog * 0.5f))

            cxLog = (cxOrig - x1Log) * zoomFactor
            cyLog = (cyOrig - y1Log) * zoomFactor
            roiRLog = roiROrig * zoomFactor
            tolLog = tolOrig * zoomFactor

            val logToOutX = outW / W
            val logToOutY = outH / H
            val x1Out = x1Log * logToOutX
            val y1Out = y1Log * logToOutY

            effScale = fitScale * zoomFactor
            srcOriginX = (x1Out - padX) / fitScale
            srcOriginY = (y1Out - padY) / fitScale
        } else {
            cxLog = cxOrig
            cyLog = cyOrig
            roiRLog = roiROrig
            tolLog = tolOrig

            effScale = fitScale
            srcOriginX = -padX / fitScale
            srcOriginY = -padY / fitScale
        }

        val invScale = 1f / effScale
        val yPlaneSize = srcW * srcH
        val maxNv21 = nv21.size

        // Step 1: Fast direct NV21 -> outPixels (preserving true circle aspect ratio!)
        var pIdx = 0
        for (oy in 0 until outH) {
            val sy = (srcOriginY + oy * invScale).toInt()
            if (sy < 0 || sy >= srcH) {
                for (ox in 0 until outW) {
                    outPixels[pIdx++] = Color.BLACK
                }
                continue
            }
            val yRow = sy * srcW
            val uvRow = yPlaneSize + (sy shr 1) * srcW
            for (ox in 0 until outW) {
                val sx = (srcOriginX + ox * invScale).toInt()
                if (sx < 0 || sx >= srcW) {
                    outPixels[pIdx++] = Color.BLACK
                    continue
                }
                val yi = yRow + sx
                val uvi = uvRow + (sx and -2)
                if (yi >= maxNv21 || uvi + 1 >= maxNv21) {
                    outPixels[pIdx++] = Color.BLACK
                    continue
                }
                val yVal = (nv21[yi].toInt() and 0xFF)
                val vVal = (nv21[uvi].toInt() and 0xFF) - 128
                val uVal = (nv21[uvi + 1].toInt() and 0xFF) - 128

                var r = yVal + ((1436 * vVal) shr 10)
                var g = yVal - ((352 * uVal + 731 * vVal) shr 10)
                var b = yVal + ((1815 * uVal) shr 10)

                if (r < 0) r = 0 else if (r > 255) r = 255
                if (g < 0) g = 0 else if (g > 255) g = 255
                if (b < 0) b = 0 else if (b > 255) b = 255

                outPixels[pIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        outBmp.setPixels(outPixels, 0, outW, 0, 0, outW, outH)

        // Step 2: Fast HSV mask directly sampled from outPixels on 240x180 grid
        val pCx = cxLog * logicalToProcX
        val pCy = cyLog * logicalToProcY
        val pRoiR2 = (roiRLog * logicalToProcX) * (roiRLog * logicalToProcX)

        val sMinNorm = settings.sMin / 255f
        val vMinNorm = settings.vMin / 255f
        val whiteSMaxNorm = settings.whiteSMax / 255f
        val whiteVMinNorm = settings.whiteMin / 255f

        val outStepX = outW.toFloat() / procW
        val outStepY = outH.toFloat() / procH

        for (y in 0 until procH) {
            val dy = y - pCy
            val rowOff = y * procW
            val oy = min(outH - 1, (y * outStepY).toInt())
            val outRow = oy * outW
            for (x in 0 until procW) {
                val idx = rowOff + x
                val dx = x - pCx
                if (dx * dx + dy * dy > pRoiR2) {
                    redMask[idx] = 0
                    whiteMask[idx] = 0
                    maskPixels[idx] = Color.BLACK
                    continue
                }
                val ox = min(outW - 1, (x * outStepX).toInt())
                val c = outPixels[outRow + ox]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val delta = mx - mn

                val v = mx / 255f
                val s = if (mx == 0) 0f else delta.toFloat() / mx.toFloat()

                val isRed: Boolean
                if (delta == 0) {
                    isRed = false
                } else if (mx == r && s >= sMinNorm && v >= vMinNorm) {
                    val hDeg = 60f * (((g - b).toFloat() / delta) % 6f)
                    val fixed = if (hDeg < 0f) hDeg + 360f else hDeg
                    val h = fixed * 0.5f
                    isRed = (h <= 12f) || (h >= 168f)
                } else {
                    isRed = false
                }

                val isWhite = s <= whiteSMaxNorm && v >= whiteVMinNorm
                redMask[idx] = if (isRed) 1 else 0
                whiteMask[idx] = if (isWhite) 1 else 0
                maskPixels[idx] = if (isRed) Color.WHITE else Color.BLACK
            }
        }
        maskBmp.setPixels(maskPixels, 0, procW, 0, 0, procW, procH)

        // Step 3: Blob detection
        val areaScale = procToLogicalX * procToLogicalY
        val minRedAreaLogical = settings.minArea * zoomFactor * zoomFactor
        val minRedAreaProc = max(1f, minRedAreaLogical / areaScale)
        val redBlobs = findBlobs(redMask, 1)

        val nTotal = redBlobs.size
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

        val nowNs = System.nanoTime()
        val dtSec = max(0.001f, (nowNs - lastFrameNs) / 1_000_000_000f)
        lastFrameNs = nowNs
        val instFps = 1f / dtSec
        smoothFps = if (smoothFps == 0f) instFps else smoothFps * 0.8f + instFps * 0.2f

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
                result = DetectionResult(found = false, nTotal = nTotal, nArea = nArea, nShape = nShape, fps = smoothFps)
            } else {
                val valid = candidates.filter { it.haloOk }
                val pool = if (valid.isNotEmpty()) valid else candidates
                val best = pool.maxByOrNull { it.area * 1000f + it.aspect }!!
                val bx = best.cx * procToLogicalX
                val by = best.cy * procToLogicalY
                val ex = bx - cxLog
                val ey = by - cyLog
                val dist = sqrt(ex * ex + ey * ey)
                val centered = dist <= tolLog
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
                    dirState = getDirectionState(ex, ey, tolLog),
                    ex = ex,
                    ey = ey,
                    dist = dist,
                    centered = centered,
                    fps = smoothFps
                )
            }
        } else {
            if (bestRed == null) {
                result = DetectionResult(found = false, nTotal = nTotal, nArea = nArea, nShape = nShape, fps = smoothFps)
            } else {
                val bx = bestRed.cx * procToLogicalX
                val by = bestRed.cy * procToLogicalY
                val ex = bx - cxLog
                val ey = by - cyLog
                val dist = sqrt(ex * ex + ey * ey)
                val centered = dist <= tolLog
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
                    dirState = getDirectionState(ex, ey, tolLog),
                    ex = ex,
                    ey = ey,
                    dist = dist,
                    centered = centered,
                    fps = smoothFps
                )
            }
        }

        // Step 4: Draw overlays scaled to output bitmap (uniform scale keeps all circles round!)
        val canvas = Canvas(outBmp)
        val uiScale = outW.toFloat() / AppSettings.LOGICAL_W
        canvas.save()
        canvas.scale(uiScale, uiScale)
        drawOverlays(canvas, cxLog, cyLog, roiRLog, tolLog, zoomActive, zoomFactor, settings, result)
        canvas.restore()

        return Triple(outBmp, maskBmp, result)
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
        val cfgIn = settings.haloRMin * zoom * logicalToProcX
        val cfgOut = settings.haloRMax * zoom * logicalToProcX

        val rIn = max(1, min(cfgIn, max(1f, rWhite * 0.7f)).toInt())
        val rOut = max(cfgOut, rWhite * 2.5f + 4f * zoom * logicalToProcX).toInt()
        if (rOut <= rIn) return false to 0f

        val nDirs = 72
        var hits = 0
        for (i in 0 until nDirs) {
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
        val cov = 100f * hits / nDirs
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
                out.add(Blob(sumX.toFloat() / count, sumY.toFloat() / count, count.toFloat(), aspect))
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

        // True circular ROI & deadband
        paintStroke.color = if (zoomActive) Color.rgb(0, 200, 255) else Color.rgb(60, 180, 180)
        paintStroke.strokeWidth = if (zoomActive) 3f else 2f
        canvas.drawCircle(cx, cy, roiR, paintStroke)

        paintStroke.color = Color.CYAN
        paintStroke.strokeWidth = 2.5f
        canvas.drawCircle(cx, cy, tol, paintStroke)
        canvas.drawLine(cx - 12f, cy, cx + 12f, cy, paintStroke)
        canvas.drawLine(cx, cy - 12f, cx, cy + 12f, paintStroke)

        // FPS badge (top-left)
        paintText.color = Color.rgb(0, 220, 160)
        paintText.textSize = 20f
        canvas.drawText("${"%.0f".format(det.fps)} FPS", 14f, 28f, paintText)

        if (zoomActive) {
            paintText.color = Color.rgb(0, 200, 255)
            paintText.textSize = 24f
            canvas.drawText("ZOOM ${zoomFactor.toInt()}x", 14f, 58f, paintText)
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

            drawDirectionBox(canvas, det.dirState, det.ex, det.ey)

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
            canvas.drawText(msg, 14f, 88f, paintText)
        }

        paintText.color = Color.rgb(170, 170, 170)
        paintText.textSize = 15f
        canvas.drawText("union |  01093087546", 12f, H - 12f, paintText)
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
