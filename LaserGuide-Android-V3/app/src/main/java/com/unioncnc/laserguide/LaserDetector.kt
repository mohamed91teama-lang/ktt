package com.unioncnc.laserguide

import android.graphics.Bitmap
import android.graphics.Color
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
    val centered: Boolean = false,
    val fps: Float = 0f
)

class LaserDetector {
    private var procW = 240
    private var procH = 180
    private var pixels = IntArray(procW * procH)
    private var redMask = ByteArray(procW * procH)
    private var whiteMask = ByteArray(procW * procH)
    private var visited = IntArray(procW * procH)
    private var queue = IntArray(procW * procH)
    private var maskPixels = IntArray(procW * procH)
    private var maskBitmap = Bitmap.createBitmap(procW, procH, Bitmap.Config.ARGB_8888)

    private val cosTable = FloatArray(72) { cos(2.0 * PI * it / 72.0).toFloat() }
    private val sinTable = FloatArray(72) { sin(2.0 * PI * it / 72.0).toFloat() }

    private var lastFrameNs = System.nanoTime()
    private var smoothFps = 0f

    private data class Blob(
        val cx: Float,
        val cy: Float,
        val area: Float,
        val aspect: Float,
        val coverage: Float = 0f,
        val haloOk: Boolean = false
    )

    private fun ensureGrid(w: Int, h: Int) {
        if (w == procW && h == procH) return
        procW = w
        procH = h
        val total = w * h
        pixels = IntArray(total)
        redMask = ByteArray(total)
        whiteMask = ByteArray(total)
        visited = IntArray(total)
        queue = IntArray(total)
        maskPixels = IntArray(total)
        maskBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    fun analyzeBitmap(bmp: Bitmap, settings: AppSettings): Pair<Bitmap, DetectionResult> {
        val speed = settings.currentSpeed()
        ensureGrid(speed.procW, speed.procH)

        // Caller already requests bmp at (procW x procH) from TextureView for max speed
        val work = if (bmp.width == procW && bmp.height == procH) bmp
        else Bitmap.createScaledBitmap(bmp, procW, procH, false)
        work.getPixels(pixels, 0, procW, 0, 0, procW, procH)
        if (work !== bmp) work.recycle()

        val W = AppSettings.LOGICAL_W.toFloat()
        val H = AppSettings.LOGICAL_H.toFloat()
        val logicalToProcX = procW.toFloat() / W
        val logicalToProcY = procH.toFloat() / H
        val procToLogicalX = W / procW.toFloat()
        val procToLogicalY = H / procH.toFloat()

        val zoomActive = settings.enlargeCircle
        val zoomFactor = if (zoomActive) 2.0f else 1.0f
        val cxOrig = settings.centerX.toFloat()
        val cyOrig = settings.centerY.toFloat()

        val cxLog: Float
        val cyLog: Float
        val roiRLog: Float
        val tolLog: Float

        if (zoomActive) {
            val cropW = W / zoomFactor
            val cropH = H / zoomFactor
            val x1 = (cxOrig - cropW * 0.5f).coerceIn(0f, W - cropW)
            val y1 = (cyOrig - cropH * 0.5f).coerceIn(0f, H - cropH)
            cxLog = (cxOrig - x1) * zoomFactor
            cyLog = (cyOrig - y1) * zoomFactor
            roiRLog = settings.roiRadius * zoomFactor
            tolLog = settings.centerTol * zoomFactor
        } else {
            cxLog = cxOrig
            cyLog = cyOrig
            roiRLog = settings.roiRadius.toFloat()
            tolLog = settings.centerTol.toFloat()
        }

        val pCx = cxLog * logicalToProcX
        val pCy = cyLog * logicalToProcY
        val pRoiR2 = (roiRLog * logicalToProcX) * (roiRLog * logicalToProcX)

        val sMinNorm = settings.sMin / 255f
        val vMinNorm = settings.vMin / 255f
        val whiteSMaxNorm = settings.whiteSMax / 255f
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
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val delta = mx - mn

                val v = mx / 255f
                val s = if (mx == 0) 0f else delta.toFloat() / mx.toFloat()

                val isRed = if (delta != 0 && mx == r && s >= sMinNorm && v >= vMinNorm) {
                    val hDeg = 60f * (((g - b).toFloat() / delta) % 6f)
                    val fixed = if (hDeg < 0f) hDeg + 360f else hDeg
                    val h = fixed * 0.5f
                    (h <= 12f) || (h >= 168f)
                } else {
                    false
                }

                val isWhite = s <= whiteSMaxNorm && v >= whiteVMinNorm
                redMask[idx] = if (isRed) 1 else 0
                whiteMask[idx] = if (isWhite) 1 else 0
                maskPixels[idx] = if (isRed) Color.WHITE else Color.BLACK
            }
        }
        maskBitmap.setPixels(maskPixels, 0, procW, 0, 0, procW, procH)

        // Reset visited flags
        visited.fill(0)

        val areaScale = procToLogicalX * procToLogicalY
        val minRedAreaProc = max(1f, (settings.minArea * zoomFactor * zoomFactor) / areaScale)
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
            if (bestRed == null || b.area > bestRed.area) bestRed = b
        }

        val nowNs = System.nanoTime()
        val dtSec = max(0.001f, (nowNs - lastFrameNs) / 1_000_000_000f)
        lastFrameNs = nowNs
        val instFps = 1f / dtSec
        smoothFps = if (smoothFps == 0f) instFps else smoothFps * 0.8f + instFps * 0.2f

        val result = if (settings.useWhiteCore) {
            val whiteBlobs = findBlobs(whiteMask, 2)
            val minWhiteProc = max(1f, (4f * zoomFactor * zoomFactor) / areaScale)
            val candidates = ArrayList<Blob>()

            for (wb in whiteBlobs) {
                if (wb.area < minWhiteProc) continue
                val (ok, cov) = verifyHalo(redMask, wb.cx, wb.cy, wb.area, settings, zoomFactor, logicalToProcX)
                candidates.add(wb.copy(coverage = cov, haloOk = ok))
            }

            if (candidates.isEmpty()) {
                DetectionResult(found = false, nTotal = nTotal, nArea = nArea, nShape = nShape, fps = smoothFps)
            } else {
                val valid = candidates.filter { it.haloOk }
                val pool = if (valid.isNotEmpty()) valid else candidates
                val best = pool.maxByOrNull { it.area * 1000f + it.aspect }!!
                val bx = best.cx * procToLogicalX
                val by = best.cy * procToLogicalY
                val ex = bx - cxLog
                val ey = by - cyLog
                val dist = sqrt(ex * ex + ey * ey)
                DetectionResult(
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
                    centered = dist <= tolLog,
                    fps = smoothFps
                )
            }
        } else {
            if (bestRed == null) {
                DetectionResult(found = false, nTotal = nTotal, nArea = nArea, nShape = nShape, fps = smoothFps)
            } else {
                val bx = bestRed.cx * procToLogicalX
                val by = bestRed.cy * procToLogicalY
                val ex = bx - cxLog
                val ey = by - cyLog
                val dist = sqrt(ex * ex + ey * ey)
                DetectionResult(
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
                    centered = dist <= tolLog,
                    fps = smoothFps
                )
            }
        }

        return maskBitmap to result
    }

    private fun verifyHalo(
        mask: ByteArray,
        cx: Float,
        cy: Float,
        whiteArea: Float,
        settings: AppSettings,
        zoom: Float,
        logicalToProcX: Float
    ): Pair<Boolean, Float> {
        val rWhite = sqrt(max(whiteArea, 1f) / PI.toFloat())
        val cfgIn = settings.haloRMin * zoom * logicalToProcX
        val cfgOut = settings.haloRMax * zoom * logicalToProcX

        val rIn = max(1, min(cfgIn, max(1f, rWhite * 0.7f)).toInt())
        val rOut = max(cfgOut, rWhite * 2.5f + 4f * zoom * logicalToProcX).toInt()
        if (rOut <= rIn) return false to 0f

        var hits = 0
        for (i in 0 until 72) {
            val dx = cosTable[i]
            val dy = sinTable[i]
            var found = false
            for (r in rIn..rOut) {
                val x = (cx + dx * r).roundToInt()
                val y = (cy + dy * r).roundToInt()
                if (x in 0 until procW && y in 0 until procH && mask[y * procW + x].toInt() != 0) {
                    found = true
                    break
                }
            }
            if (found) hits++
        }
        val cov = 100f * hits / 72f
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
                        if (mask[n].toInt() != 0 && visited[n] != stamp) { visited[n] = stamp; queue[tail++] = n }
                    }
                    if (px + 1 < procW) {
                        val n = idx + 1
                        if (mask[n].toInt() != 0 && visited[n] != stamp) { visited[n] = stamp; queue[tail++] = n }
                    }
                    if (py > 0) {
                        val n = idx - procW
                        if (mask[n].toInt() != 0 && visited[n] != stamp) { visited[n] = stamp; queue[tail++] = n }
                    }
                    if (py + 1 < procH) {
                        val n = idx + procW
                        if (mask[n].toInt() != 0 && visited[n] != stamp) { visited[n] = stamp; queue[tail++] = n }
                    }
                }

                val bw = (maxX - minX + 1).toFloat()
                val bh = (maxY - minY + 1).toFloat()
                out.add(Blob(sumX.toFloat() / count, sumY.toFloat() / count, count.toFloat(), min(bw, bh) / max(bw, bh)))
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
}
