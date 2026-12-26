package com.tzerone.tzphotoedit.ui.tools.vector

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.tzerone.tzphotoedit.R
import com.tzerone.tzphotoedit.engine.ImageTraceEngine
import com.tzerone.tzphotoedit.engine.RenderCacheManager
import com.tzerone.tzphotoedit.model.ProjectState
import com.tzerone.tzphotoedit.ui.ThemeManager
import com.tzerone.tzphotoedit.ui.tools.SliderControl
import com.tzerone.tzphotoedit.ui.tools.ToolPanelHost
import com.tzerone.tzphotoedit.ui.tools.addPixelLabSlider
import com.tzerone.tzphotoedit.ui.tools.buildPopupShell
import com.tzerone.tzphotoedit.ui.tools.cardPillDrawable
import com.tzerone.tzphotoedit.ui.tools.dp
import com.tzerone.tzphotoedit.ui.tools.isDark
import com.tzerone.tzphotoedit.ui.tools.tealColor
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/**
 * Offline raster-to-vector Image Trace tool panel.
 * Reuses the app's existing universal image picker (`onPickPaletteAnalyzeImage`),
 * runs K-Means++ / marching-squares / RDP / Bezier tracing on `RenderCacheManager.ioExecutor`,
 * and places editable grouped `ShapeLayer`s centered on the active artboard.
 */
internal fun ToolPanelHost.populateImageTraceTool(
    body: LinearLayout,
    @Suppress("UNUSED_PARAMETER") proj: ProjectState
) {
    val d = isDark()
    val fg = ThemeManager.textPrimary(d)
    val sub = ThemeManager.textSecondary(d)
    val mainHandler = Handler(Looper.getMainLooper())
    val traceSeq = AtomicInteger(0)

    var options = ImageTraceEngine.TraceOptions()
    var activePreset: ImageTraceEngine.TracePreset? = null
    var pickedPath: String? = null
    var decodedSource: Bitmap? = null
    var lastResult: ImageTraceEngine.TraceResult? = null
    var previewBitmap: Bitmap? = null

    var colorsSlider: SliderControl? = null
    var thresholdSlider: SliderControl? = null
    var detailSlider: SliderControl? = null
    var smoothSlider: SliderControl? = null
    var despeckleSlider: SliderControl? = null

    var colorsHolder: LinearLayout? = null
    var thresholdHolder: LinearLayout? = null

    fun safeRecyclePreview() {
        val old = previewBitmap
        previewBitmap = null
        if (old != null && !old.isRecycled) {
            runCatching { old.recycle() }
        }
    }

    fun safeDecodeBitmap(path: String): Bitmap? {
        return try {
            val f = File(path)
            if (!f.exists() || f.length() <= 0L) return null
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, boundsOpts)
            val maxDim = max(boundsOpts.outWidth, boundsOpts.outHeight)
            if (maxDim <= 0) return null
            var sample = 1
            while (maxDim / sample > ImageTraceEngine.MAX_PROCESS_RES * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(path, decodeOpts)
        } catch (_: Throwable) {
            null
        }
    }

    buildPopupShell(
        body = body,
        centerVertically = false,
        onReset = {
            options = ImageTraceEngine.TraceOptions()
            activePreset = null
            refreshActiveTool()
        }
    ) { left ->
        var previewImage: ImageView? = null
        var statusTv: TextView? = null
        var applyBtn: TextView? = null
        val modePills = LinkedHashMap<ImageTraceEngine.TraceMode, TextView>()
        val presetPills = LinkedHashMap<ImageTraceEngine.TracePreset, TextView>()
        val scanPills = LinkedHashMap<Int, TextView>()
        var removeBgPill: TextView? = null
        var invertPill: TextView? = null

        fun syncTogglePill(tv: TextView?, active: Boolean) {
            tv ?: return
            tv.background = cardPillDrawable(active)
            tv.setTextColor(if (active) Color.WHITE else fg)
        }

        fun syncModeUi() {
            val isColor = options.mode == ImageTraceEngine.TraceMode.COLOR
            modePills.forEach { (m, tv) ->
                val active = m == options.mode
                tv.background = cardPillDrawable(active)
                tv.setTextColor(if (active) Color.WHITE else fg)
            }
            colorsHolder?.visibility = if (isColor) View.VISIBLE else View.GONE
            thresholdHolder?.visibility = if (isColor) View.GONE else View.VISIBLE
            presetPills.forEach { (p, tv) ->
                val active = p == activePreset
                tv.background = cardPillDrawable(active)
                tv.setTextColor(if (active) Color.WHITE else fg)
            }
            scanPills.forEach { (res, tv) ->
                val active = res == options.scanRes
                tv.background = cardPillDrawable(active)
                tv.setTextColor(if (active) Color.WHITE else fg)
            }
            syncTogglePill(removeBgPill, options.removeWhiteBg)
            syncTogglePill(invertPill, options.invert)
        }

        fun updateApplyEnabled(enabled: Boolean) {
            val btn = applyBtn ?: return
            btn.isEnabled = enabled
            btn.alpha = if (enabled) 1f else 0.45f
        }

        fun scheduleTrace() {
            val src = decodedSource ?: return
            if (src.isRecycled) return
            val mySeq = traceSeq.incrementAndGet()
            val optSnapshot = options
            statusTv?.text = "Tracing..."
            updateApplyEnabled(false)

            RenderCacheManager.ioExecutor.execute {
                val res = try {
                    ImageTraceEngine.traceBitmap(src, optSnapshot)
                } catch (_: Throwable) {
                    null
                }
                val bmp = try {
                    res?.renderPreviewBitmap(maxDim = 560)
                } catch (_: Throwable) {
                    null
                }
                mainHandler.post {
                    if (mySeq != traceSeq.get()) {
                        if (bmp != null && !bmp.isRecycled) runCatching { bmp.recycle() }
                        return@post
                    }
                    lastResult = res
                    if (bmp != null && res != null) {
                        previewImage?.setImageBitmap(bmp)
                        safeRecyclePreview()
                        previewBitmap = bmp
                        statusTv?.text = "${res.pathCount} paths · ${res.nodeCount} nodes"
                        updateApplyEnabled(res.parts.isNotEmpty())
                    } else {
                        statusTv?.text = "No vector shapes found. Try adjusting Threshold or Colors."
                        updateApplyEnabled(false)
                    }
                }
            }
        }

        // Top action row: Pick Image + Apply Vector
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val pickBtn = TextView(context).apply {
            text = "Pick Image"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(fg)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(if (d) Color.parseColor("#2A2A2E") else Color.parseColor("#EDF1F0"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), ThemeManager.borderColor(d))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                onPickPaletteAnalyzeImage { path ->
                    if (path.isBlank()) return@onPickPaletteAnalyzeImage
                    pickedPath = path
                    statusTv?.text = "Loading image..."
                    updateApplyEnabled(false)
                    RenderCacheManager.ioExecutor.execute {
                        val bmp = safeDecodeBitmap(path)
                        mainHandler.post {
                            if (bmp == null) {
                                statusTv?.text = "Could not open image"
                                return@post
                            }
                            val oldSrc = decodedSource
                            decodedSource = bmp
                            if (oldSrc != null && oldSrc !== bmp && !oldSrc.isRecycled) {
                                runCatching { oldSrc.recycle() }
                            }
                            previewImage?.setImageBitmap(bmp)
                            scheduleTrace()
                        }
                    }
                }
            }
        }

        applyBtn = TextView(context).apply {
            text = "Apply Vector"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(tealColor())
                cornerRadius = dp(10).toFloat()
            }
            isEnabled = false
            alpha = 0.45f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                val res = lastResult ?: return@setOnClickListener
                if (res.parts.isEmpty()) return@setOnClickListener
                val curProj = getProject()
                pushHistory(curProj)
                val baseName = pickedPath?.let { File(it).nameWithoutExtension }?.takeIf { it.isNotBlank() } ?: "Image Trace"
                val (updated, selIds) = ImageTraceEngine.applyTraceToProject(curProj, res, baseName)
                if (selIds.isEmpty()) {
                    Toast.makeText(context, "Could not create vector layers", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                updateProjectLive(updated)
                onSelectLayerIds(selIds)
                commitCurrentTool()
            }
        }
        topRow.addView(pickBtn)
        topRow.addView(applyBtn)
        left.addView(topRow)

        // Preview card
        val previewFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(132)
            ).apply { bottomMargin = dp(6) }
            background = GradientDrawable().apply {
                setColor(if (d) Color.parseColor("#1B1B1E") else Color.parseColor("#F3F6F5"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), ThemeManager.borderColor(d))
            }
            clipChildren = true
            clipToPadding = true
        }
        previewImage = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setImageResource(R.drawable.ic_image_trace)
        }
        previewFrame.addView(previewImage)
        left.addView(previewFrame)

        statusTv = TextView(context).apply {
            text = "Pick an image to trace into editable vectors"
            textSize = 10.5f
            setTextColor(sub)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        left.addView(statusTv)

        // Mode row: Color / B&W
        val modeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        for (m in ImageTraceEngine.TraceMode.values()) {
            val pill = TextView(context).apply {
                text = m.label
                textSize = 11.5f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(7), dp(10), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = if (m == ImageTraceEngine.TraceMode.COLOR) dp(4) else 0
                    marginStart = if (m == ImageTraceEngine.TraceMode.BW) dp(4) else 0
                }
                setOnClickListener {
                    if (options.mode == m) return@setOnClickListener
                    activePreset = null
                    options = options.copy(mode = m)
                    syncModeUi()
                    scheduleTrace()
                }
            }
            modePills[m] = pill
            modeRow.addView(pill)
        }
        left.addView(modeRow)

        // Presets horizontal strip
        val presetScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (p in ImageTraceEngine.TracePreset.values()) {
            val pill = TextView(context).apply {
                text = p.label
                textSize = 10.8f
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), dp(6), dp(10), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(5) }
                setOnClickListener {
                    activePreset = p
                    options = options.copy(
                        mode = p.mode,
                        colors = p.colors,
                        threshold = p.threshold,
                        detail = p.detail,
                        smoothness = p.smoothness,
                        despeckle = p.despeckle,
                        scanRes = p.scanRes,
                        removeWhiteBg = p.removeWhiteBg
                    )
                    colorsSlider?.setValue(options.colors)
                    thresholdSlider?.setValue(options.threshold)
                    detailSlider?.setValue(options.detail)
                    smoothSlider?.setValue(options.smoothness)
                    despeckleSlider?.setValue(options.despeckle)
                    syncModeUi()
                    scheduleTrace()
                }
            }
            presetPills[p] = pill
            presetRow.addView(pill)
        }
        presetScroll.addView(presetRow)
        left.addView(presetScroll)

        // Colors slider (Color mode)
        val cHolder = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        colorsSlider = addPixelLabSlider(
            parent = cHolder,
            label = "Colors",
            min = 2,
            max = 32,
            current = options.colors,
            formatValue = { "$it" },
            onStopTracking = { scheduleTrace() }
        ) { v ->
            activePreset = null
            options = options.copy(colors = v.coerceIn(2, 32))
            syncModeUi()
        }
        colorsHolder = cHolder
        left.addView(cHolder)

        // Threshold slider (B&W mode)
        val tHolder = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        thresholdSlider = addPixelLabSlider(
            parent = tHolder,
            label = "Threshold",
            min = 10,
            max = 245,
            current = options.threshold,
            formatValue = { "$it" },
            onStopTracking = { scheduleTrace() }
        ) { v ->
            activePreset = null
            options = options.copy(threshold = v.coerceIn(10, 245))
            syncModeUi()
        }
        thresholdHolder = tHolder
        left.addView(tHolder)

        // Detail slider
        detailSlider = addPixelLabSlider(
            parent = left,
            label = "Detail",
            min = 0,
            max = 100,
            current = options.detail,
            formatValue = { "$it%" },
            onStopTracking = { scheduleTrace() }
        ) { v ->
            activePreset = null
            options = options.copy(detail = v.coerceIn(0, 100))
            syncModeUi()
        }

        // Smoothing slider
        smoothSlider = addPixelLabSlider(
            parent = left,
            label = "Smoothing",
            min = 0,
            max = 100,
            current = options.smoothness,
            formatValue = { "$it%" },
            onStopTracking = { scheduleTrace() }
        ) { v ->
            activePreset = null
            options = options.copy(smoothness = v.coerceIn(0, 100))
            syncModeUi()
        }

        // Despeckle slider
        despeckleSlider = addPixelLabSlider(
            parent = left,
            label = "Despeckle",
            min = 0,
            max = 60,
            current = options.despeckle,
            formatValue = { "$it" },
            onStopTracking = { scheduleTrace() }
        ) { v ->
            activePreset = null
            options = options.copy(despeckle = v.coerceIn(0, 60))
            syncModeUi()
        }

        // Scan quality row
        val scanLabel = TextView(context).apply {
            text = "Scan Quality"
            textSize = 10.8f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(sub)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(4) }
        }
        left.addView(scanLabel)

        val scanRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val scanLevels = listOf(256, 384, 512, 768, 1080)
        scanLevels.forEachIndexed { idx, res ->
            val pill = TextView(context).apply {
                text = "${res}"
                textSize = 10.2f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(6), dp(4), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (idx < scanLevels.lastIndex) marginEnd = dp(4)
                }
                setOnClickListener {
                    if (options.scanRes == res) return@setOnClickListener
                    activePreset = null
                    options = options.copy(scanRes = res)
                    syncModeUi()
                    scheduleTrace()
                }
            }
            scanPills[res] = pill
            scanRow.addView(pill)
        }
        left.addView(scanRow)

        // Toggles row: Remove White BG + Invert
        val toggleRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2); bottomMargin = dp(4) }
        }
        removeBgPill = TextView(context).apply {
            text = "Remove White BG"
            textSize = 10.8f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                activePreset = null
                options = options.copy(removeWhiteBg = !options.removeWhiteBg)
                syncModeUi()
                scheduleTrace()
            }
        }
        invertPill = TextView(context).apply {
            text = "Invert"
            textSize = 10.8f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(7), dp(8), dp(7))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(4)
            }
            setOnClickListener {
                activePreset = null
                options = options.copy(invert = !options.invert)
                syncModeUi()
                scheduleTrace()
            }
        }
        toggleRow.addView(removeBgPill)
        toggleRow.addView(invertPill)
        left.addView(toggleRow)

        syncModeUi()
    }
}
