package com.tzerone.tzphotoedit.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import com.tzerone.tzphotoedit.model.BoundedShapeLabel
import com.tzerone.tzphotoedit.model.FillType
import com.tzerone.tzphotoedit.model.LayerGroup
import com.tzerone.tzphotoedit.model.MediaImportHelper
import com.tzerone.tzphotoedit.model.ProjectState
import com.tzerone.tzphotoedit.model.ShapeLayer
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline, zero-native-dependency raster-to-vector Image Trace engine.
 * Combines VTracer / Potrace / Vector Edit best practices:
 * - Safe hard resolution ceiling (1080px max) to prevent OOM crashes
 * - Deterministic K-Means++ color quantization (2..32 colors) OR fast B&W luminance threshold
 * - Optional white background removal and invert
 * - 3x3 majority/median despeckle filtering
 * - Marching-square pixel-lattice edge follower contour extraction
 * - Iterative Ramer-Douglas-Peucker simplification (zero stack overflow risk)
 * - Smooth corner-rounded quadratic Bezier curve fitting
 * - Multi-layer editable ShapeLayer output grouped cleanly on the active artboard
 */
object ImageTraceEngine {

    const val MAX_PROCESS_RES = 1080

    enum class TraceMode(val label: String) {
        COLOR("Color"),
        BW("B&W")
    }

    enum class TracePreset(
        val label: String,
        val mode: TraceMode,
        val colors: Int,
        val threshold: Int,
        val detail: Int,
        val smoothness: Int,
        val despeckle: Int,
        val scanRes: Int,
        val removeWhiteBg: Boolean = false
    ) {
        COLOR_LOGO("Color Logo", TraceMode.COLOR, 6, 128, 72, 48, 8, 512, false),
        HIGH_FIDELITY("High Fidelity", TraceMode.COLOR, 16, 128, 82, 35, 4, 768, false),
        TWELVE_COLOR("12-Color", TraceMode.COLOR, 12, 128, 65, 40, 8, 512, false),
        THREE_COLOR("3-Color", TraceMode.COLOR, 3, 128, 68, 52, 10, 512, false),
        BW_LOGO("B&W Logo", TraceMode.BW, 2, 138, 76, 55, 6, 512, true),
        SILHOUETTE("Silhouette", TraceMode.BW, 2, 160, 70, 50, 10, 512, true)
    }

    data class TraceOptions(
        val mode: TraceMode = TraceMode.COLOR,
        val colors: Int = 8,
        val threshold: Int = 135,
        val detail: Int = 68,
        val smoothness: Int = 45,
        val despeckle: Int = 8,
        val scanRes: Int = 512,
        val removeWhiteBg: Boolean = false,
        val invert: Boolean = false,
        val alphaMin: Int = 128
    )

    data class TracedPart(
        val path: Path,
        val fillColor: Int,
        val nodeCount: Int
    )

    data class TraceResult(
        val parts: List<TracedPart>,
        val sourceWidth: Int,
        val sourceHeight: Int,
        val pathCount: Int,
        val nodeCount: Int
    ) {
        fun renderPreviewBitmap(maxDim: Int = 640): Bitmap {
            val scale = min(1f, maxDim.toFloat() / max(sourceWidth, sourceHeight).coerceAtLeast(1).toFloat())
            val outW = max(2, (sourceWidth * scale).roundToInt())
            val outH = max(2, (sourceHeight * scale).roundToInt())
            val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.save()
            canvas.scale(scale, scale)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            for (part in parts) {
                paint.color = part.fillColor
                canvas.drawPath(part.path, paint)
            }
            canvas.restore()
            return bmp
        }
    }

    fun traceBitmap(source: Bitmap, options: TraceOptions): TraceResult? {
        if (source.isRecycled || source.width < 2 || source.height < 2) return null
        val ow = source.width
        val oh = source.height
        val cappedRes = options.scanRes.coerceIn(128, MAX_PROCESS_RES)
        val f = min(1f, cappedRes.toFloat() / max(ow, oh).toFloat())
        val w = max(2, (ow * f).roundToInt())
        val h = max(2, (oh * f).roundToInt())

        val scaled = if (w == ow && h == oh && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            Bitmap.createScaledBitmap(source, w, h, true)
        }
        val ownScaled = scaled !== source
        val totalPx = w * h
        val pixels = IntArray(totalPx)
        return try {
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            val q = if (options.mode == TraceMode.BW) {
                quantizeBw(pixels, w, h, options)
            } else {
                quantizeColor(pixels, w, h, options)
            } ?: return null

            val scale = ow.toFloat() / w.toFloat()
            val detailNorm = (options.detail.coerceIn(0, 100) / 100f)
            val smoothNorm = (options.smoothness.coerceIn(0, 100) / 100f)
            val tol = 0.15f + (1f - detailNorm) * 2.5f
            val minArea = max(0.5f, options.despeckle * (totalPx / 260000f) + options.despeckle * 0.25f)
            val mask = ByteArray(totalPx)
            val parts = ArrayList<TracedPart>(q.order.size)
            var totalNodes = 0

            for (c in q.order) {
                val color = q.colors[c]
                if (options.removeWhiteBg && isNearWhite(color)) continue

                mask.fill(0)
                var hasAny = false
                for (i in 0 until totalPx) {
                    if (q.map[i] == c) {
                        mask[i] = 1
                        hasAny = true
                    }
                }
                if (!hasAny) continue

                val contours = traceContours(mask, w, h, q.bx0[c], q.by0[c], q.bx1[c], q.by1[c])
                val layerPath = Path()
                layerPath.fillType = Path.FillType.EVEN_ODD
                var layerNodes = 0
                var wroteSub = false

                for (raw in contours) {
                    if (polyArea(raw) < minArea) continue
                    val simp = rdpIterative(raw, tol)
                    if (simp.size < 6) continue
                    if (appendContourToPath(layerPath, simp, smoothNorm, scale)) {
                        layerNodes += simp.size / 2
                        wroteSub = true
                    }
                }
                if (!wroteSub) continue
                totalNodes += layerNodes
                parts.add(TracedPart(path = layerPath, fillColor = color, nodeCount = layerNodes))
            }

            if (parts.isEmpty()) return null
            TraceResult(
                parts = parts,
                sourceWidth = ow,
                sourceHeight = oh,
                pathCount = parts.size,
                nodeCount = totalNodes
            )
        } finally {
            if (ownScaled && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }

    /**
     * Converts a TraceResult into editable vector ShapeLayer(s) grouped neatly
     * at the exact center of the active artboard.
     */
    fun applyTraceToProject(
        project: ProjectState,
        result: TraceResult,
        layerBaseName: String = "Image Trace"
    ): Pair<ProjectState, Set<String>> {
        val ab = project.activeArtboard()
        val abCx = ab.x + ab.width * 0.5f
        val abCy = ab.y + ab.height * 0.5f

        val maxSide = min(ab.width, ab.height).toFloat() * 0.68f
        val fitScale = if (result.sourceWidth > 0 && result.sourceHeight > 0) {
            min(maxSide / result.sourceWidth.toFloat(), maxSide / result.sourceHeight.toFloat())
        } else 1f
        val targetW = (result.sourceWidth * fitScale).coerceAtLeast(32f)
        val targetH = (result.sourceHeight * fitScale).coerceAtLeast(32f)
        val offsetX = abCx - targetW * 0.5f
        val offsetY = abCy - targetH * 0.5f

        val stamp = System.currentTimeMillis()
        val seq = MediaImportHelper.nextSequenceId()
        val useGroup = result.parts.size > 1
        val groupId = if (useGroup) "grp_trace_${stamp}_$seq" else null

        val newLayers = ArrayList<ShapeLayer>(result.parts.size)
        val scaleMatrix = android.graphics.Matrix()
        val bounds = RectF()
        val worldPath = Path()

        result.parts.forEachIndexed { idx, part ->
            scaleMatrix.reset()
            scaleMatrix.setScale(fitScale, fitScale)
            scaleMatrix.postTranslate(offsetX, offsetY)
            worldPath.set(part.path)
            worldPath.transform(scaleMatrix)
            worldPath.computeBounds(bounds, true)
            if (bounds.width() < 0.8f || bounds.height() < 0.8f) return@forEachIndexed

            val cvp = VectorBooleanEngine.serializePathToNormalizedCvp(worldPath, bounds, flatStepPx = 0.85f)
                ?: return@forEachIndexed

            val shape = ShapeLayer(
                id = "shp_trace_${stamp}_${seq}_$idx",
                name = if (result.parts.size == 1) layerBaseName else "Trace Layer ${idx + 1}",
                groupId = groupId,
                x = bounds.centerX(),
                y = bounds.centerY(),
                width = bounds.width().coerceAtLeast(4f),
                height = bounds.height().coerceAtLeast(4f),
                shapeLabel = BoundedShapeLabel.CUSTOM_PATH,
                fillType = FillType.COLOR,
                colorEnabled = true,
                color = part.fillColor,
                fillOpacity = 100,
                customVectorPath = cvp
            )
            newLayers.add(shape)
        }

        if (newLayers.isEmpty()) return project to emptySet()

        val nextGroups = if (groupId != null) {
            project.layerGroups + LayerGroup(id = groupId, name = layerBaseName, expanded = true)
        } else {
            project.layerGroups
        }
        val selectedIds = newLayers.mapTo(LinkedHashSet()) { it.id }
        return project.copy(
            layers = project.layers + newLayers,
            layerGroups = nextGroups
        ) to selectedIds
    }

    private class QuantResult(
        val colors: IntArray,
        val map: IntArray,
        val bx0: IntArray,
        val by0: IntArray,
        val bx1: IntArray,
        val by1: IntArray,
        val order: IntArray
    )

    private fun quantizeBw(pixels: IntArray, w: Int, h: Int, opt: TraceOptions): QuantResult? {
        val n = w * h
        var map = IntArray(n) { -1 }
        val thr = opt.threshold.coerceIn(1, 254)
        for (i in 0 until n) {
            val c = pixels[i]
            if (Color.alpha(c) < opt.alphaMin) continue
            val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
            val dark = lum < thr
            map[i] = if (opt.invert) {
                if (dark) 1 else 0
            } else {
                if (dark) 0 else 1
            }
        }
        if (opt.despeckle > 6) map = majorityFilter3x3(map, w, h)
        if (opt.despeckle > 26) map = majorityFilter3x3(map, w, h)

        val colors = if (opt.invert) intArrayOf(Color.BLACK, Color.WHITE) else intArrayOf(Color.BLACK, Color.WHITE)
        val counts = IntArray(2)
        val bx0 = IntArray(2) { w }
        val by0 = IntArray(2) { h }
        val bx1 = IntArray(2) { -1 }
        val by1 = IntArray(2) { -1 }
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val v = map[row + x]
                if (v < 0) continue
                counts[v]++
                if (x < bx0[v]) bx0[v] = x
                if (y < by0[v]) by0[v] = y
                if (x > bx1[v]) bx1[v] = x
                if (y > by1[v]) by1[v] = y
            }
        }
        // In B&W mode, only emit foreground (black = 0), unless white bg removal is off and user wants both
        val orderList = ArrayList<Int>(2)
        if (counts[0] > 0) orderList.add(0)
        if (!opt.removeWhiteBg && counts[1] > 0) orderList.add(1)
        if (orderList.isEmpty()) return null
        return QuantResult(colors, map, bx0, by0, bx1, by1, orderList.toIntArray())
    }

    private fun quantizeColor(pixels: IntArray, w: Int, h: Int, opt: TraceOptions): QuantResult? {
        val n = w * h
        val targetK = opt.colors.coerceIn(2, 32)
        val stride = max(1, n / 4000)
        val samples = ArrayList<Int>(min(4500, n / stride + 1))
        for (i in 0 until n step stride) {
            val c = pixels[i]
            if (Color.alpha(c) >= opt.alphaMin) {
                samples.add(c)
            }
        }
        if (samples.isEmpty()) return null

        val centroids = kmeansPlusPlus(samples, targetK, iters = 9)
        val k = centroids.size
        var map = IntArray(n) { -1 }

        for (i in 0 until n) {
            val c = pixels[i]
            if (Color.alpha(c) < opt.alphaMin) continue
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            var bestIdx = 0
            var bestDist = Int.MAX_VALUE
            for (ci in 0 until k) {
                val cc = centroids[ci]
                val dr = r - Color.red(cc)
                val dg = g - Color.green(cc)
                val db = b - Color.blue(cc)
                val dd = dr * dr + dg * dg + db * db
                if (dd < bestDist) {
                    bestDist = dd
                    bestIdx = ci
                }
            }
            map[i] = bestIdx
        }

        if (opt.despeckle > 6) map = majorityFilter3x3(map, w, h)
        if (opt.despeckle > 26) map = majorityFilter3x3(map, w, h)

        val counts = IntArray(k)
        val bx0 = IntArray(k) { w }
        val by0 = IntArray(k) { h }
        val bx1 = IntArray(k) { -1 }
        val by1 = IntArray(k) { -1 }
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val v = map[row + x]
                if (v < 0) continue
                counts[v]++
                if (x < bx0[v]) bx0[v] = x
                if (y < by0[v]) by0[v] = y
                if (x > bx1[v]) bx1[v] = x
                if (y > by1[v]) by1[v] = y
            }
        }
        val order = (0 until k).filter { counts[it] > 0 }.sortedByDescending { counts[it] }.toIntArray()
        if (order.isEmpty()) return null
        return QuantResult(centroids, map, bx0, by0, bx1, by1, order)
    }

    private fun kmeansPlusPlus(samples: List<Int>, requestedK: Int, iters: Int): IntArray {
        val n = samples.size
        val k = min(requestedK, n).coerceAtLeast(1)
        val cr = FloatArray(k)
        val cg = FloatArray(k)
        val cb = FloatArray(k)

        var seed = 42197L
        fun nextRnd(): Float {
            seed = (seed * 1664525L + 1013904223L) and 0xFFFFFFFFL
            return seed.toFloat() / 4294967296f
        }

        val first = samples[(nextRnd() * n).toInt().coerceIn(0, n - 1)]
        cr[0] = Color.red(first).toFloat()
        cg[0] = Color.green(first).toFloat()
        cb[0] = Color.blue(first).toFloat()

        val bestD = FloatArray(n) { Float.MAX_VALUE }
        for (c in 1 until k) {
            var sum = 0.0
            val pr = cr[c - 1]
            val pg = cg[c - 1]
            val pb = cb[c - 1]
            for (i in 0 until n) {
                val s = samples[i]
                val dr = Color.red(s) - pr
                val dg = Color.green(s) - pg
                val db = Color.blue(s) - pb
                val dd = dr * dr + dg * dg + db * db
                if (dd < bestD[i]) bestD[i] = dd
                sum += bestD[i]
            }
            val pick = nextRnd() * sum
            var acc = 0.0
            var idx = 0
            for (i in 0 until n) {
                acc += bestD[i]
                if (acc >= pick) {
                    idx = i
                    break
                }
            }
            val chosen = samples[idx]
            cr[c] = Color.red(chosen).toFloat()
            cg[c] = Color.green(chosen).toFloat()
            cb[c] = Color.blue(chosen).toFloat()
        }

        val sumR = FloatArray(k)
        val sumG = FloatArray(k)
        val sumB = FloatArray(k)
        val cnt = IntArray(k)

        repeat(iters) {
            sumR.fill(0f)
            sumG.fill(0f)
            sumB.fill(0f)
            cnt.fill(0)
            for (i in 0 until n) {
                val s = samples[i]
                val r = Color.red(s).toFloat()
                val g = Color.green(s).toFloat()
                val b = Color.blue(s).toFloat()
                var bi = 0
                var bd = Float.MAX_VALUE
                for (c in 0 until k) {
                    val dr = r - cr[c]
                    val dg = g - cg[c]
                    val db = b - cb[c]
                    val dd = dr * dr + dg * dg + db * db
                    if (dd < bd) {
                        bd = dd
                        bi = c
                    }
                }
                sumR[bi] += r
                sumG[bi] += g
                sumB[bi] += b
                cnt[bi]++
            }
            for (c in 0 until k) {
                if (cnt[c] > 0) {
                    cr[c] = sumR[c] / cnt[c]
                    cg[c] = sumG[c] / cnt[c]
                    cb[c] = sumB[c] / cnt[c]
                }
            }
        }

        return IntArray(k) { c ->
            Color.rgb(
                cr[c].roundToInt().coerceIn(0, 255),
                cg[c].roundToInt().coerceIn(0, 255),
                cb[c].roundToInt().coerceIn(0, 255)
            )
        }
    }

    private fun majorityFilter3x3(map: IntArray, w: Int, h: Int): IntArray {
        val out = IntArray(map.size)
        val vals = IntArray(9)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var count = 0
                for (dy in -1..1) {
                    val yy = y + dy
                    if (yy < 0 || yy >= h) continue
                    val rr = yy * w
                    for (dx in -1..1) {
                        val xx = x + dx
                        if (xx < 0 || xx >= w) continue
                        vals[count++] = map[rr + xx]
                    }
                }
                var bestV = map[row + x]
                var bestC = 0
                for (i in 0 until count) {
                    val v = vals[i]
                    var c = 1
                    for (j in i + 1 until count) {
                        if (vals[j] == v) c++
                    }
                    if (c > bestC) {
                        bestC = c
                        bestV = v
                    }
                }
                out[row + x] = bestV
            }
        }
        return out
    }

    private fun traceContours(
        mask: ByteArray,
        w: Int,
        h: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int
    ): List<FloatArray> {
        val gw = w + 1
        val visited = BooleanArray(gw * (h + 1) * 4)
        val stepX = intArrayOf(1, 0, -1, 0)
        val stepY = intArrayOf(0, 1, 0, -1)

        fun at(x: Int, y: Int): Boolean = x in 0 until w && y in 0 until h && mask[y * w + x].toInt() != 0
        fun ok(dir: Int, cx: Int, cy: Int): Boolean {
            val a = at(cx - 1, cy - 1)
            val b = at(cx, cy - 1)
            val c = at(cx - 1, cy)
            val d = at(cx, cy)
            return when (dir) {
                0 -> d && !b
                1 -> c && !d
                2 -> a && !c
                else -> b && !a
            }
        }

        val contours = ArrayList<FloatArray>()
        val ptsBuf = ArrayList<Float>(128)
        val maxGuard = (x1 - x0 + 3) * (y1 - y0 + 3) * 4 + 64

        for (y in y0..y1) {
            for (x in x0..x1) {
                if (!at(x, y) || at(x, y - 1)) continue
                val startEdge = (y * gw + x) * 4
                if (visited[startEdge]) continue

                ptsBuf.clear()
                var cx = x
                var cy = y
                var dir = 0
                var prev = -1
                var guard = 0
                while (guard++ < maxGuard) {
                    val eid = (cy * gw + cx) * 4 + dir
                    if (visited[eid]) break
                    visited[eid] = true
                    if (dir != prev) {
                        ptsBuf.add(cx.toFloat())
                        ptsBuf.add(cy.toFloat())
                    }
                    prev = dir
                    cx += stepX[dir]
                    cy += stepY[dir]
                    if (cx == x && cy == y) break

                    var nd = -1
                    val d0 = (dir + 1) and 3
                    val d1 = dir
                    val d2 = (dir + 3) and 3
                    val d3 = (dir + 2) and 3
                    if (ok(d0, cx, cy)) nd = d0
                    else if (ok(d1, cx, cy)) nd = d1
                    else if (ok(d2, cx, cy)) nd = d2
                    else if (ok(d3, cx, cy)) nd = d3
                    if (nd < 0) break
                    dir = nd
                }
                if (ptsBuf.size >= 6) {
                    contours.add(ptsBuf.toFloatArray())
                }
            }
        }
        return contours
    }

    private fun polyArea(p: FloatArray): Float {
        val n = p.size / 2
        if (n < 3) return 0f
        var a = 0f
        for (i in 0 until n) {
            val j = (i + 1) % n
            a += p[i * 2] * p[j * 2 + 1] - p[j * 2] * p[i * 2 + 1]
        }
        return abs(a) * 0.5f
    }

    private fun rdpIterative(pts: FloatArray, tol: Float): FloatArray {
        val n = pts.size / 2
        if (n < 4) return pts
        val keep = BooleanArray(n)
        keep[0] = true
        keep[n - 1] = true
        val stack = IntArray(max(16, n * 2))
        var sp = 0
        stack[sp++] = 0
        stack[sp++] = n - 1
        while (sp >= 2) {
            val e = stack[--sp]
            val s = stack[--sp]
            val ax = pts[s * 2]
            val ay = pts[s * 2 + 1]
            val bx = pts[e * 2]
            val by = pts[e * 2 + 1]
            val dx = bx - ax
            val dy = by - ay
            val len = hypot(dx, dy).coerceAtLeast(1e-6f)
            var maxD = -1f
            var maxI = -1
            for (i in s + 1 until e) {
                val px = pts[i * 2]
                val py = pts[i * 2 + 1]
                val dd = abs(dy * px - dx * py + bx * ay - by * ax) / len
                if (dd > maxD) {
                    maxD = dd
                    maxI = i
                }
            }
            if (maxD > tol && maxI > 0 && sp + 4 <= stack.size) {
                keep[maxI] = true
                stack[sp++] = s
                stack[sp++] = maxI
                stack[sp++] = maxI
                stack[sp++] = e
            }
        }
        var kept = 0
        for (b in keep) if (b) kept++
        val out = FloatArray(kept * 2)
        var oi = 0
        for (i in 0 until n) {
            if (keep[i]) {
                out[oi++] = pts[i * 2]
                out[oi++] = pts[i * 2 + 1]
            }
        }
        return out
    }

    private fun appendContourToPath(
        out: Path,
        pts: FloatArray,
        smooth: Float,
        scale: Float
    ): Boolean {
        val n = pts.size / 2
        if (n < 3) return false
        fun px(i: Int) = pts[((i % n) + n) % n * 2] * scale
        fun py(i: Int) = pts[((i % n) + n) % n * 2 + 1] * scale

        if (smooth <= 0.01f) {
            out.moveTo(px(0), py(0))
            for (i in 1 until n) out.lineTo(px(i), py(i))
            out.close()
            return true
        }

        val t = min(0.5f, smooth * 0.5f)
        val ix = FloatArray(n)
        val iy = FloatArray(n)
        val ox = FloatArray(n)
        val oy = FloatArray(n)
        val cx = FloatArray(n)
        val cy = FloatArray(n)

        for (i in 0 until n) {
            val cpx = px(i)
            val cpy = py(i)
            val ax = px(i - 1)
            val ay = py(i - 1)
            val bx = px(i + 1)
            val by = py(i + 1)
            cx[i] = cpx
            cy[i] = cpy
            ix[i] = cpx + (ax - cpx) * t
            iy[i] = cpy + (ay - cpy) * t
            ox[i] = cpx + (bx - cpx) * t
            oy[i] = cpy + (by - cpy) * t
        }
        out.moveTo(ox[0], oy[0])
        for (i in 1..n) {
            val k = i % n
            out.lineTo(ix[k], iy[k])
            out.quadTo(cx[k], cy[k], ox[k], oy[k])
        }
        out.close()
        return true
    }

    private fun isNearWhite(color: Int): Boolean {
        return Color.red(color) >= 242 && Color.green(color) >= 242 && Color.blue(color) >= 242
    }
}
