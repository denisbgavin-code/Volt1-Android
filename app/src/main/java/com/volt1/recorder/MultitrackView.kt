package com.volt1.recorder

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Reaper-style track lanes on one project timeline.
 *
 * Each lane shows its track's waveform; on the left of every lane a strip
 * holds M and S stacked vertically, a vertical volume fader and a vertical
 * level meter. Lane heights are changed by dragging a lane's bottom edge;
 * when the lanes are taller than the view it scrolls vertically.
 *
 * Timeline positions are fractions 0..1 of [timelineFrames] (the longest
 * track). Selection and detail peaks belong to the active lane.
 */
class MultitrackView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** What one lane shows. */
    data class Lane(
        val id: Int,
        val name: String,
        val peaks: FloatArray,
        val frames: Long,
        val offset: Long,
        val mix: TrackMix,
        val effects: Boolean,
        val dirty: Boolean
    )

    private enum class Mode { EMPTY, LIVE, EDIT }

    private enum class Gesture {
        NONE, POSSIBLE_TAP, START_HANDLE, END_HANDLE, PAN, SCROLL, RANGE_CREATE,
        RESIZE, FADER, STRIP_TAP, MOVE_CLIP
    }

    private val dp = resources.displayMetrics.density
    private fun dp(v: Float) = v * dp

    // ---- paints -------------------------------------------------------------
    private val background = fill(Color.rgb(16, 19, 24))
    private val stripBg = fill(Color.rgb(22, 26, 32))
    private val stripActiveBg = fill(Color.rgb(19, 34, 29))
    private val activeBar = fill(Color.rgb(92, 220, 165))
    private val laneActiveBg = fill(Color.rgb(18, 23, 27))
    private val separator = stroke(Color.rgb(44, 50, 59), 1f)
    private val grid = stroke(Color.rgb(32, 37, 44), 1f)
    private val center = stroke(Color.rgb(54, 62, 72), 1f)
    private val waveActive = line(Color.rgb(92, 220, 165), 1.35f)
    private val waveSelected = line(Color.rgb(200, 255, 230), 1.35f)
    private val waveOther = line(Color.rgb(84, 140, 116), 1.25f)
    private val waveMuted = line(Color.rgb(70, 76, 86), 1.25f)
    private val selectionFill = fill(Color.argb(42, 92, 220, 165))
    private val handle = line(Color.rgb(92, 220, 165), 2.2f)
    private val handleFill = fill(Color.rgb(92, 220, 165))
    private val playhead = line(Color.rgb(238, 190, 72), 2.5f)
    private val playheadFill = fill(Color.rgb(238, 190, 72))
    private val liveHead = line(Color.rgb(255, 83, 83), 2f)
    private val ruler = text(Color.rgb(113, 124, 140), 9f)
    private val laneTitle = text(Color.rgb(170, 178, 190), 10f)
    private val laneTitleActive = text(Color.rgb(92, 220, 165), 10f)
    private val buttonOff = fill(Color.rgb(32, 37, 44))
    private val buttonStroke = stroke(Color.rgb(56, 63, 74), 1f)
    private val muteOn = fill(Color.rgb(238, 190, 72))
    private val soloOn = fill(Color.rgb(108, 168, 255))
    private val buttonText = text(Color.rgb(201, 208, 216), 11f).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val buttonTextOn = text(Color.rgb(11, 13, 16), 11f).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val faderTrack = fill(Color.rgb(40, 46, 55))
    private val faderFillPaint = fill(Color.rgb(64, 120, 98))
    private val faderThumb = fill(Color.rgb(230, 236, 242))
    private val faderZero = stroke(Color.rgb(120, 130, 144), 1f)
    private val meterOff = fill(Color.rgb(32, 36, 43))
    private val meterOk = fill(Color.rgb(92, 220, 165))
    private val meterHot = fill(Color.rgb(238, 190, 72))
    private val meterClip = fill(Color.rgb(255, 83, 83))
    private val meterHold = fill(Color.rgb(244, 247, 250))
    private val dbBubble = fill(Color.argb(220, 11, 13, 16))
    private val dbText = text(Color.rgb(244, 247, 250), 11f)
    private val grip = stroke(Color.rgb(90, 100, 114), 2f)
    private val clipBody = fill(Color.rgb(21, 26, 31))
    private val clipBodyActive = fill(Color.rgb(20, 31, 28))
    private val clipHeader = fill(Color.rgb(36, 43, 52))
    private val clipHeaderActive = fill(Color.rgb(30, 60, 49))
    private val clipHeaderMoving = fill(Color.rgb(70, 110, 92))
    private val clipEdge = stroke(Color.rgb(70, 80, 92), 1f)
    private val clipHeaderHeight = dp(16f)
    private val stripHeaderPaint = fill(Color.rgb(30, 35, 42))
    private val menuDots = text(Color.rgb(220, 226, 234), 16f).apply { isFakeBoldText = true }
    private val hintTitle = text(Color.rgb(201, 208, 216), 15f).apply { textAlign = Paint.Align.CENTER; isFakeBoldText = true }
    private val hintText = text(Color.rgb(127, 135, 147), 12f).apply { textAlign = Paint.Align.CENTER }

    private fun fill(c: Int) = Paint().apply { color = c; style = Paint.Style.FILL }
    private fun stroke(c: Int, w: Float) = Paint().apply { color = c; style = Paint.Style.STROKE; strokeWidth = dp(w) }
    private fun line(c: Int, w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = c; strokeWidth = dp(w); strokeCap = Paint.Cap.ROUND }
    private fun text(c: Int, sp: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = c; textSize = dp(sp) }

    // ---- geometry -------------------------------------------------------------
    private val stripWidth = dp(86f)
    private val rulerHeight = dp(15f)
    private val minLaneHeight = dp(72f)
    private val maxLaneHeight = dp(360f)
    private val resizeZone = dp(10f)
    private val handleHit = dp(24f)

    // ---- state ---------------------------------------------------------------
    private var mode = Mode.EMPTY
    private var livePeaks = FloatArray(0)
    private var lanes: List<Lane> = emptyList()
    private var active = 0
    private val laneHeights = HashMap<Int, Float>()
    private var userResized = false
    private var scrollY = 0f

    /** Frames of the project timeline (longest track). */
    var totalFrames: Long = 0L
        private set
    private var durationMs = 0L

    private var selectionStart = 0f
    private var selectionEnd = 1f
    private var visibleStart = 0f
    private var visibleEnd = 1f
    private var playbackPosition = 0f

    private var detailPeaks: FloatArray? = null
    private var detailStart = 0f
    private var detailEnd = 0f

    // meters per lane
    private val ballistics = HashMap<Int, LevelMeter.Ballistics>()
    private val meterBar = HashMap<Int, Float>()
    private val meterHoldDb = HashMap<Int, Float>()

    // ---- callbacks ------------------------------------------------------------
    var onSelectionChanged: ((Float, Float) -> Unit)? = null
    var onPlayheadChanged: ((Float) -> Unit)? = null
    var onViewportChanged: ((Float, Float) -> Unit)? = null
    var onLaneSelected: ((Int) -> Unit)? = null
    var onLaneMixChanged: ((Int, TrackMix) -> Unit)? = null
    var onLaneMenu: ((Int) -> Unit)? = null

    /** A clip was dragged to a new start (frames on the timeline). */
    var onLaneMoved: ((Int, Long) -> Unit)? = null

    // ---- public API -----------------------------------------------------------

    fun showIdle() {
        cancelHoldTimer()
        mode = Mode.EMPTY
        lanes = emptyList()
        livePeaks = FloatArray(0)
        detailPeaks = null
        totalFrames = 0L
        durationMs = 0L
        selectionStart = 0f; selectionEnd = 1f
        visibleStart = 0f; visibleEnd = 1f
        playbackPosition = 0f
        scrollY = 0f
        invalidate()
    }

    fun showLive(values: FloatArray) {
        cancelHoldTimer()
        mode = Mode.LIVE
        livePeaks = values
        invalidate()
    }

    /**
     * Shows the project. [timeline] is the longest track in frames; when
     * [resetViewport] the view zooms out and the selection is cleared.
     */
    fun setLanes(newLanes: List<Lane>, activeIndex: Int, timeline: Long, resetViewport: Boolean) {
        cancelHoldTimer()
        val oldTimeline = totalFrames
        val timelineChanged = timeline != totalFrames
        mode = if (newLanes.isEmpty()) Mode.EMPTY else Mode.EDIT
        lanes = newLanes
        active = activeIndex.coerceIn(0, max(0, newLanes.lastIndex))
        totalFrames = timeline.coerceAtLeast(0L)
        durationMs = totalFrames * 1000L / 48_000L
        laneHeights.keys.retainAll(newLanes.map { it.id }.toSet())
        if (!userResized) fitLanes()
        clampScroll()
        if (resetViewport) {
            detailPeaks = null
            selectionStart = 0f; selectionEnd = 1f
            visibleStart = 0f; visibleEnd = 1f
            playbackPosition = 0f
            onSelectionChanged?.invoke(selectionStart, selectionEnd)
            onPlayheadChanged?.invoke(playbackPosition)
        } else if (timelineChanged) {
            detailPeaks = null
            if (oldTimeline > 0L && totalFrames > 0L) rescale(oldTimeline.toDouble() / totalFrames)
        }
        invalidate()
    }

    /**
     * The project got longer/shorter: keep selection, playhead and the
     * visible window at the same time in seconds.
     */
    private fun rescale(ratio: Double) {
        fun f(v: Float) = (v * ratio).toFloat().coerceIn(0f, 1f)
        val hadSelection = SelectionMath.hasRange(selectionStart, selectionEnd)
        val span = ((visibleEnd - visibleStart) * ratio).toFloat().coerceIn(minVisibleSpan(), 1f)
        val start = f(visibleStart).coerceIn(0f, 1f - span)
        val fullView = visibleStart == 0f && visibleEnd >= 0.9999f
        if (fullView) {
            visibleStart = 0f; visibleEnd = 1f
        } else {
            visibleStart = start; visibleEnd = start + span
        }
        if (hadSelection) {
            selectionStart = f(selectionStart); selectionEnd = f(selectionEnd)
            onSelectionChanged?.invoke(selectionStart, selectionEnd)
        }
        playbackPosition = f(playbackPosition)
        onPlayheadChanged?.invoke(playbackPosition)
        onViewportChanged?.invoke(visibleStart, visibleEnd)
    }

    fun setActiveLane(index: Int) {
        if (index == active) return
        active = index
        detailPeaks = null
        invalidate()
    }

    fun resetZoom() {
        visibleStart = 0f
        visibleEnd = 1f
        viewportChanged()
    }

    fun setViewport(start: Float, end: Float) {
        val span = (end - start).coerceIn(minVisibleSpan(), 1f)
        val s = start.coerceIn(0f, 1f - span)
        visibleStart = s
        visibleEnd = s + span
        viewportChanged()
    }

    fun visibleWindow(): Pair<Float, Float> = visibleStart to visibleEnd

    fun setSelection(start: Float, end: Float) {
        selectionStart = start.coerceIn(0f, 1f)
        selectionEnd = end.coerceIn(selectionStart, 1f)
        invalidate()
    }

    fun setPlaybackPosition(fraction: Float) {
        val previous = playbackPosition
        playbackPosition = fraction.coerceIn(0f, 1f)
        if (mode == Mode.EDIT) {
            val span = visibleEnd - visibleStart
            val delta = playbackPosition - previous
            keepPlayheadVisible(follow = delta > 0f && delta < span * 0.1f)
        }
        invalidate()
    }

    /** Exact peaks of the active lane for timeline window [start, end]. */
    fun setDetail(start: Float, end: Float, values: FloatArray) {
        detailPeaks = values
        detailStart = start
        detailEnd = end
        invalidate()
    }

    fun detailCovers(start: Float, end: Float): Boolean {
        val d = detailPeaks ?: return false
        return d.size > 1 && detailStart <= start && detailEnd >= end
    }

    /** Post-fader peaks (linear) per lane index, every display frame. */
    fun setLaneLevels(nowMs: Long, peaks: FloatArray?) {
        var changed = false
        lanes.forEachIndexed { i, lane ->
            val b = ballistics.getOrPut(lane.id) { LevelMeter.Ballistics() }
            b.update(nowMs, Pcm24.linearToDb(peaks?.getOrNull(i) ?: 0f))
            if (abs((meterBar[lane.id] ?: -120f) - b.barDb) > 0.2f ||
                abs((meterHoldDb[lane.id] ?: -120f) - b.holdDb) > 0.2f
            ) {
                meterBar[lane.id] = b.barDb
                meterHoldDb[lane.id] = b.holdDb
                changed = true
            }
        }
        if (changed) invalidate()
    }

    // ---- layout helpers ----------------------------------------------------------

    private fun timelineLeft() = stripWidth
    private fun timelineWidth() = (width - stripWidth).coerceAtLeast(1f)

    private fun laneHeight(lane: Lane): Float = laneHeights[lane.id] ?: minLaneHeight

    private fun fitLanes() {
        if (lanes.isEmpty() || height <= 0) return
        val each = ((height - rulerHeight) / lanes.size).coerceIn(minLaneHeight, maxLaneHeight)
        lanes.forEach { laneHeights[it.id] = each }
    }

    private fun contentHeight(): Float = lanes.sumOf { laneHeight(it).toDouble() }.toFloat()

    private fun clampScroll() {
        val maxScroll = (contentHeight() - (height - rulerHeight)).coerceAtLeast(0f)
        scrollY = scrollY.coerceIn(0f, maxScroll)
    }

    private fun laneTop(index: Int): Float {
        var y = rulerHeight - scrollY
        for (i in 0 until index) y += laneHeight(lanes[i])
        return y
    }

    private fun laneAt(y: Float): Int {
        var top = rulerHeight - scrollY
        lanes.forEachIndexed { i, lane ->
            val h = laneHeight(lane)
            if (y >= top && y < top + h) return i
            top += h
        }
        return -1
    }

    /** Lane whose bottom edge is under [y] (resize handle), or -1. */
    private fun resizeLaneAt(y: Float): Int {
        var top = rulerHeight - scrollY
        lanes.forEachIndexed { i, lane ->
            top += laneHeight(lane)
            if (abs(y - top) <= resizeZone) return i
        }
        return -1
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!userResized) fitLanes()
        clampScroll()
    }

    private fun minVisibleSpan(): Float =
        if (totalFrames > 0L) (MIN_VISIBLE_FRAMES.toFloat() / totalFrames).coerceIn(1e-7f, 1f) else 1f / 64f

    private fun timelineToX(f: Float): Float {
        val span = visibleEnd - visibleStart
        if (span <= 0f) return timelineLeft()
        return timelineLeft() + (f - visibleStart) / span * timelineWidth()
    }

    private fun xToTimeline(x: Float): Float {
        val n = ((x - timelineLeft()) / timelineWidth()).coerceIn(0f, 1f)
        return (visibleStart + n * (visibleEnd - visibleStart)).coerceIn(0f, 1f)
    }

    // ---- strip geometry (per lane) -------------------------------------------
    private val stripRect = RectF()
    /** Strip header: track number + "⋯" menu, tap target over the full strip width. */
    private val stripHeader = dp(20f)
    private fun menuRect(top: Float, out: RectF) = out.set(0f, top, stripWidth, top + stripHeader)
    private fun muteRect(top: Float, out: RectF) = out.set(dp(6f), top + dp(22f), dp(32f), top + dp(44f))
    private fun soloRect(top: Float, out: RectF) = out.set(dp(6f), top + dp(47f), dp(32f), top + dp(69f))
    private fun faderRect(top: Float, h: Float, out: RectF) = out.set(dp(40f), top + dp(26f), dp(60f), top + h - dp(8f))
    private fun meterRect(top: Float, h: Float, out: RectF) = out.set(dp(68f), top + dp(26f), dp(78f), top + h - dp(8f))

    private fun faderYForDb(r: RectF, db: Float): Float {
        val p = FaderMath.dbToProgress(db) / FaderMath.STEPS.toFloat()
        return r.bottom - p * r.height()
    }

    private fun dbForFaderY(r: RectF, y: Float): Float {
        val p = ((r.bottom - y) / r.height()).coerceIn(0f, 1f)
        return FaderMath.progressToDb((p * FaderMath.STEPS).roundToInt())
    }

    // ---- drawing -----------------------------------------------------------------

    private var audible = BooleanArray(0)
    private var columnsA = FloatArray(0)
    private var columnsB = FloatArray(0)
    private var lineBuffer = FloatArray(0)
    private val r1 = RectF()
    private val r2 = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, background)

        when (mode) {
            Mode.EMPTY -> drawEmpty(canvas, w, h)
            Mode.LIVE -> drawLive(canvas, w, h)
            Mode.EDIT -> drawLanes(canvas, w, h)
        }
    }

    private fun drawEmpty(canvas: Canvas, w: Float, h: Float) {
        for (i in 1 until 8) canvas.drawLine(w * i / 8f, 0f, w * i / 8f, h, grid)
        canvas.drawLine(0f, h / 2f, w, h / 2f, center)
        if (mode == Mode.EMPTY) {
            canvas.drawRect(0f, h / 2f - dp(46f), w, h / 2f + dp(40f), background)
            canvas.drawText("Проект пуст", w / 2f, h / 2f - dp(18f), hintTitle)
            canvas.drawText("● ЗАПИСЬ — записать с Volt 1", w / 2f, h / 2f + dp(4f), hintText)
            canvas.drawText("«+ Дорожка» — пустая дорожка · «Добавить…» — открыть WAV", w / 2f, h / 2f + dp(24f), hintText)
        }
    }

    private fun ensureBuffers(columns: Int) {
        if (columnsA.size < columns) {
            columnsA = FloatArray(columns)
            columnsB = FloatArray(columns)
            lineBuffer = FloatArray(columns * 4)
        }
    }

    private fun drawLive(canvas: Canvas, w: Float, h: Float) {
        drawEmpty(canvas, w, h)
        ensureBuffers(ceil(w).toInt())
        val columns = WaveformMath.liveColumns(livePeaks, w, columnsA)
        drawColumns(canvas, columnsA, columns, 0f, h / 2f, h * 0.4f, waveActive)
        canvas.drawLine(w - dp(1f), 0f, w - dp(1f), h, liveHead)
    }

    private fun drawLanes(canvas: Canvas, w: Float, h: Float) {
        val left = timelineLeft()
        val tw = timelineWidth()
        ensureBuffers(ceil(tw).toInt())
        audible = Mixer.audible(lanes.map { it.mix })

        lanes.forEachIndexed { i, lane ->
            val top = laneTop(i)
            val lh = laneHeight(lane)
            if (top + lh < rulerHeight || top > h) return@forEachIndexed
            canvas.save()
            canvas.clipRect(0f, rulerHeight, w, h)
            drawLane(canvas, i, lane, top, lh, left, tw, w)
            canvas.restore()
        }

        // ruler over the timeline
        canvas.drawRect(0f, 0f, w, rulerHeight, background)
        drawRuler(canvas, left, tw)

        // playhead across all lanes
        if (playbackPosition in visibleStart..visibleEnd) {
            val x = timelineToX(playbackPosition)
            canvas.drawLine(x, rulerHeight, x, min(h, laneTop(lanes.size)), playhead)
            canvas.drawCircle(x, rulerHeight + dp(1f), dp(4.5f), playheadFill)
        }
    }

    private fun drawLane(canvas: Canvas, index: Int, lane: Lane, top: Float, lh: Float, left: Float, tw: Float, w: Float) {
        val isActive = index == active
        val bottom = top + lh

        // waveform area
        if (isActive) canvas.drawRect(left, top, w, bottom, laneActiveBg)
        for (g in 1 until 8) {
            val x = left + tw * g / 8f
            canvas.drawLine(x, top, x, bottom, grid)
        }
        val centerY = top + lh / 2f
        canvas.drawLine(left, centerY, w, centerY, center)

        // the clip sits at [offset, offset + frames] on the shared axis
        val offset = clipOffset(index, lane)
        val clipStart = if (totalFrames > 0) (offset.toDouble() / totalFrames).toFloat() else 0f
        val clipEnd = if (totalFrames > 0) ((offset + lane.frames).toDouble() / totalFrames).toFloat() else 1f
        val moving = gesture == Gesture.MOVE_CLIP && dragLane == index
        val useDetail = isActive && !moving && detailCovers(visibleStart, visibleEnd)
        val peaks = if (useDetail) detailPeaks!! else lane.peaks
        val dStart = if (useDetail) detailStart else clipStart
        val dEnd = if (useDetail) detailEnd else clipEnd

        // clip body + header (drag the header to move the file in time)
        val cx0 = timelineToX(clipStart).coerceAtLeast(left)
        val cx1 = timelineToX(clipEnd).coerceAtMost(w)
        if (cx1 > cx0) {
            canvas.drawRect(cx0, top, cx1, bottom, if (isActive) clipBodyActive else clipBody)
            canvas.drawRect(cx0, top, cx1, top + clipHeaderHeight, if (moving) clipHeaderMoving else if (isActive) clipHeaderActive else clipHeader)
            canvas.drawLine(cx0, top, cx0, bottom, clipEdge)
            canvas.drawLine(cx1, top, cx1, bottom, clipEdge)
        }

        val selS = if (isActive) selectionStart else 2f
        val selE = if (isActive) selectionEnd else -1f
        val columns = WaveformMath.editColumns(
            peaks, visibleStart, visibleEnd, selS, selE, tw, columnsA, columnsB, dStart, dEnd
        )
        val half = (lh - clipHeaderHeight) * 0.42f
        val waveCenter = top + clipHeaderHeight + (lh - clipHeaderHeight) / 2f
        canvas.save()
        canvas.translate(left, 0f)
        val muted = !audible.getOrElse(index) { true }
        // Active lane bright, its selected part brighter still; other
        // lanes dimmer; lanes that are not heard (mute / solo) grey.
        val basePaint = if (muted) waveMuted else if (isActive) waveActive else waveOther
        drawColumns(canvas, columnsB, columns, 0f, waveCenter, half, basePaint)
        drawColumns(canvas, columnsA, columns, 0f, waveCenter, half, if (muted) waveMuted else waveSelected)
        canvas.restore()

        // selection band + handles on the active lane
        if (isActive && SelectionMath.hasRange(selectionStart, selectionEnd)) {
            val sx = timelineToX(selectionStart)
            val ex = timelineToX(selectionEnd)
            canvas.drawRect(max(left, min(sx, ex)), top, min(w, max(sx, ex)), bottom, selectionFill)
            for (x in floatArrayOf(sx, ex)) {
                if (x >= left - dp(8f) && x <= w + dp(8f)) {
                    canvas.drawLine(x, top, x, bottom, handle)
                    canvas.drawCircle(x, top + dp(8f), dp(5.5f), handleFill)
                }
            }
        }

        if (lane.frames <= 0L) {
            val cy = top + lh / 2f
            canvas.drawText(
                if (isActive) "Пустая дорожка — ● ЗАПИСЬ запишет сюда" else "Пустая дорожка — коснитесь, чтобы выбрать",
                left + tw / 2f, cy + dp(4f), hintText
            )
        }

        // title in the clip header (or at the lane start if scrolled away)
        val title = "${index + 1}  ${lane.name}" + (if (lane.dirty) " •" else "") + (if (lane.effects) "  FX" else "")
        val tx = max(left, cx0) + dp(6f)
        canvas.drawText(
            ellipsize(title, laneTitle, max(dp(40f), (if (cx1 > cx0) cx1 else w) - tx - dp(4f))), tx, top + dp(12f),
            if (isActive) laneTitleActive else laneTitle
        )
        if (moving) {
            val label = "▸ " + TimeFormat.duration(offset * 1000L / 48_000L)
            val lw = dbText.measureText(label)
            val bx = (cx0 + dp(6f)).coerceIn(left + dp(2f), w - lw - dp(14f))
            canvas.drawRoundRect(bx, top + clipHeaderHeight + dp(4f), bx + lw + dp(12f), top + clipHeaderHeight + dp(24f), dp(6f), dp(6f), dbBubble)
            canvas.drawText(label, bx + dp(6f), top + clipHeaderHeight + dp(18f), dbText)
        }

        // separator + resize grip
        canvas.drawLine(0f, bottom, w, bottom, separator)
        val gx = left + tw / 2f
        canvas.drawLine(gx - dp(12f), bottom - dp(3f), gx + dp(12f), bottom - dp(3f), grip)

        drawStrip(canvas, index, lane, top, lh, isActive)
    }

    private fun drawStrip(canvas: Canvas, index: Int, lane: Lane, top: Float, lh: Float, isActive: Boolean) {
        stripRect.set(0f, top, stripWidth, top + lh)
        canvas.drawRect(stripRect, if (isActive) stripActiveBg else stripBg)
        if (isActive) canvas.drawRect(0f, top, dp(3f), top + lh, activeBar)
        canvas.drawLine(stripWidth, top, stripWidth, top + lh, separator)

        // header: number + menu button (tap)
        menuRect(top, r1)
        canvas.drawRect(r1.left + dp(3f), r1.top, r1.right, r1.bottom, stripHeaderPaint)
        canvas.drawText((index + 1).toString(), dp(9f), top + dp(14f), if (isActive) laneTitleActive else laneTitle)
        canvas.drawText("⋯", stripWidth - dp(18f), top + dp(15f), menuDots)

        // M / S stacked vertically
        muteRect(top, r1)
        drawToggle(canvas, r1, "M", lane.mix.mute, muteOn)
        soloRect(top, r1)
        drawToggle(canvas, r1, "S", lane.mix.solo, soloOn)

        // vertical fader
        faderRect(top, lh, r1)
        val trackX = r1.centerX()
        canvas.drawRoundRect(trackX - dp(2f), r1.top, trackX + dp(2f), r1.bottom, dp(2f), dp(2f), faderTrack)
        val y = faderYForDb(r1, lane.mix.gainDb)
        canvas.drawRoundRect(trackX - dp(2f), y, trackX + dp(2f), r1.bottom, dp(2f), dp(2f), faderFillPaint)
        val zeroY = faderYForDb(r1, 0f)
        canvas.drawLine(r1.left + dp(2f), zeroY, r1.right - dp(2f), zeroY, faderZero)
        canvas.drawRoundRect(r1.left, y - dp(5f), r1.right, y + dp(5f), dp(3f), dp(3f), faderThumb)

        // vertical meter (bottom up, -60..0 dBFS)
        meterRect(top, lh, r2)
        canvas.drawRect(r2, meterOff)
        val bar = meterBar[lane.id] ?: Pcm24.SILENCE_DB
        val fill = LevelMeter.dbToFraction(bar) * r2.height()
        val hotY = r2.bottom - LevelMeter.dbToFraction(-12f) * r2.height()
        val clipY = r2.bottom - LevelMeter.dbToFraction(-3f) * r2.height()
        val topY = r2.bottom - fill
        if (fill > 0f) {
            canvas.drawRect(r2.left, max(topY, hotY), r2.right, r2.bottom, meterOk)
            if (topY < hotY) canvas.drawRect(r2.left, max(topY, clipY), r2.right, hotY, meterHot)
            if (topY < clipY) canvas.drawRect(r2.left, topY, r2.right, clipY, meterClip)
        }
        val hold = meterHoldDb[lane.id] ?: Pcm24.SILENCE_DB
        if (hold > LevelMeter.FLOOR_DB) {
            val hy = r2.bottom - LevelMeter.dbToFraction(hold) * r2.height()
            canvas.drawRect(r2.left, hy, r2.right, hy + dp(2f), meterHold)
        }

        // dB readout while dragging this fader
        if (gesture == Gesture.FADER && dragLane >= 0 && lanes.getOrNull(dragLane)?.id == lane.id) {
            val label = FaderMath.formatDb(lane.mix.gainDb) + " дБ"
            val tw = dbText.measureText(label)
            val bx = stripWidth + dp(6f)
            val by = (y - dp(10f)).coerceIn(top + dp(2f), top + lh - dp(22f))
            canvas.drawRoundRect(bx, by, bx + tw + dp(12f), by + dp(20f), dp(6f), dp(6f), dbBubble)
            canvas.drawText(label, bx + dp(6f), by + dp(14f), dbText)
        }
    }

    private fun drawToggle(canvas: Canvas, r: RectF, label: String, on: Boolean, onPaint: Paint) {
        canvas.drawRoundRect(r, dp(5f), dp(5f), if (on) onPaint else buttonOff)
        if (!on) canvas.drawRoundRect(r, dp(5f), dp(5f), buttonStroke)
        val p = if (on) buttonTextOn else buttonText
        canvas.drawText(label, r.centerX(), r.centerY() - (p.ascent() + p.descent()) / 2f, p)
    }

    private fun drawColumns(canvas: Canvas, values: FloatArray, columns: Int, x0: Float, centerY: Float, half: Float, paint: Paint) {
        var count = 0
        val minAmp = dp(0.7f)
        for (c in 0 until columns) {
            val v = values[c]
            if (v < 0f) continue
            val a = max(minAmp, v * half)
            val x = x0 + c + 0.5f
            lineBuffer[count] = x; lineBuffer[count + 1] = centerY - a
            lineBuffer[count + 2] = x; lineBuffer[count + 3] = centerY + a
            count += 4
        }
        if (count > 0) canvas.drawLines(lineBuffer, 0, count, paint)
    }

    private fun drawRuler(canvas: Canvas, left: Float, tw: Float) {
        if (durationMs <= 0L) return
        val visibleMs = (durationMs.toDouble() * (visibleEnd - visibleStart)).toLong()
        for (i in 0..4) {
            val ratio = i / 4f
            val f = visibleStart + (visibleEnd - visibleStart) * ratio
            val ms = (durationMs.toDouble() * f).toLong()
            val label = if (visibleMs < 10_000L) {
                String.format(java.util.Locale.US, "%d:%02d.%03d", ms / 60_000L, (ms / 1000L) % 60L, ms % 1000L)
            } else {
                String.format(java.util.Locale.US, "%02d:%02d", ms / 60_000L, (ms / 1000L) % 60L)
            }
            val lw = ruler.measureText(label)
            val x = left + tw * ratio
            val dx = when (i) { 0 -> x + dp(2f); 4 -> x - lw - dp(2f); else -> x - lw / 2f }
            canvas.drawText(label, dx, dp(10f), ruler)
        }
    }

    private fun ellipsize(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) end--
        return text.substring(0, end) + "…"
    }

    // ---- gestures ------------------------------------------------------------------

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val doubleTapTimeout = ViewConfiguration.getDoubleTapTimeout().toLong()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var gesture = Gesture.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var moved = false
    private var dragLane = -1
    private var resizeStartHeight = 0f
    private var rangeAnchor = 0f
    private var longPressArmed = false
    private var lastFaderTap = 0L
    private var lastFaderLane = -1
    private var moveStartOffset = 0L
    private var moveOffset = 0L

    /** Offset to draw: the live value while this clip is being dragged. */
    private fun clipOffset(index: Int, lane: Lane): Long =
        if (gesture == Gesture.MOVE_CLIP && dragLane == index) moveOffset else lane.offset

    private val longPress = Runnable {
        if (!longPressArmed) return@Runnable
        when (gesture) {
            Gesture.POSSIBLE_TAP -> {
                if (dragLane != active) {
                    onLaneSelected?.invoke(dragLane)
                    active = dragLane
                }
                gesture = Gesture.RANGE_CREATE
                rangeAnchor = xToTimeline(downX)
                selectionStart = rangeAnchor
                selectionEnd = rangeAnchor
                playbackPosition = rangeAnchor
                onPlayheadChanged?.invoke(playbackPosition)
                selectionChanged()
            }
            Gesture.STRIP_TAP, Gesture.MOVE_CLIP -> {
                if (gesture == Gesture.MOVE_CLIP && moved) return@Runnable
                gesture = Gesture.NONE
                onLaneMenu?.invoke(dragLane)
            }
            else -> Unit
        }
    }

    private fun armLongPress() {
        longPressArmed = true
        mainHandler.postDelayed(longPress, longPressTimeout)
    }

    private fun cancelHoldTimer() {
        longPressArmed = false
        mainHandler.removeCallbacks(longPress)
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
                if (mode != Mode.EDIT) return false
                cancelHoldTimer()
                gesture = Gesture.NONE
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(d: ScaleGestureDetector): Boolean {
                if (mode != Mode.EDIT) return false
                val old = visibleEnd - visibleStart
                if (old <= 0f) return false
                val focus = xToTimeline(d.focusX)
                val ratio = (focus - visibleStart) / old
                val span = (old / d.scaleFactor).coerceIn(minVisibleSpan(), 1f)
                val s = (focus - ratio * span).coerceIn(0f, 1f - span)
                visibleStart = s
                visibleEnd = s + span
                viewportChanged()
                return true
            }
        }
    )

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (mode != Mode.EDIT || !isEnabled) return false
        scaleDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = event.x; downY = event.y
                lastX = event.x; lastY = event.y
                moved = false
                dragLane = laneAt(event.y)
                gesture = classifyDown(event.x, event.y)
                if (gesture == Gesture.POSSIBLE_TAP || gesture == Gesture.STRIP_TAP) armLongPress()
                if (gesture == Gesture.FADER) applyFader(event.y)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelHoldTimer()
                gesture = Gesture.NONE
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1 || scaleDetector.isInProgress) {
                    cancelHoldTimer()
                    gesture = Gesture.NONE
                    return true
                }
                val x = event.x
                val y = event.y
                if (abs(x - downX) > touchSlop || abs(y - downY) > touchSlop) moved = true

                when (gesture) {
                    Gesture.START_HANDLE -> {
                        selectionStart = min(xToTimeline(x), selectionEnd - MIN_SELECTION_SPAN).coerceIn(0f, 1f)
                        selectionChanged()
                    }
                    Gesture.END_HANDLE -> {
                        selectionEnd = max(xToTimeline(x), selectionStart + MIN_SELECTION_SPAN).coerceIn(0f, 1f)
                        selectionChanged()
                    }
                    Gesture.RANGE_CREATE -> updateRange(x)
                    Gesture.RESIZE -> {
                        val lane = lanes.getOrNull(dragLane)
                        if (lane != null) {
                            laneHeights[lane.id] = (resizeStartHeight + (y - downY)).coerceIn(minLaneHeight, maxLaneHeight)
                            userResized = true
                            clampScroll()
                            invalidate()
                        }
                    }
                    Gesture.FADER -> applyFader(y)
                    Gesture.MOVE_CLIP -> if (moved) {
                        cancelHoldTimer()
                        val framesPerPx = (visibleEnd - visibleStart) * totalFrames / timelineWidth()
                        val raw = moveStartOffset + ((x - downX) * framesPerPx).toLong()
                        val lane = lanes[dragLane]
                        val targets = lanes.filterIndexed { i, _ -> i != dragLane }
                            .flatMap { listOf(it.offset, it.offset + it.frames) }
                        moveOffset = TimelineMath.snap(raw, lane.frames, targets, (SNAP_PX * dp * framesPerPx).toLong())
                        invalidate()
                    }
                    Gesture.POSSIBLE_TAP -> if (moved) {
                        cancelHoldTimer()
                        gesture = if (abs(x - downX) >= abs(y - downY)) Gesture.PAN else Gesture.SCROLL
                        dragBy(x - lastX, y - lastY)
                    }
                    Gesture.STRIP_TAP -> if (moved) {
                        cancelHoldTimer()
                        gesture = Gesture.SCROLL
                        dragBy(0f, y - lastY)
                    }
                    Gesture.PAN, Gesture.SCROLL -> dragBy(x - lastX, y - lastY)
                    Gesture.NONE -> Unit
                }
                lastX = x
                lastY = y
                return true
            }

            MotionEvent.ACTION_UP -> {
                cancelHoldTimer()
                when (gesture) {
                    Gesture.POSSIBLE_TAP -> if (!moved) tapTimeline(event.x)
                    Gesture.STRIP_TAP -> if (!moved) tapStrip(event.x, event.y)
                    Gesture.RANGE_CREATE -> updateRange(event.x)
                    Gesture.MOVE_CLIP -> {
                        val index = dragLane
                        gesture = Gesture.NONE
                        if (moved && moveOffset != moveStartOffset) {
                            onLaneMoved?.invoke(index, moveOffset)
                        } else if (!moved) {
                            tapTimeline(event.x)
                        }
                    }
                    else -> Unit
                }
                val wasFader = gesture == Gesture.FADER
                gesture = Gesture.NONE
                if (wasFader) invalidate()
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelHoldTimer()
                gesture = Gesture.NONE
                parent?.requestDisallowInterceptTouchEvent(false)
                invalidate()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun classifyDown(x: Float, y: Float): Gesture {
        if (y < rulerHeight) return Gesture.NONE
        val resize = resizeLaneAt(y)
        if (resize >= 0 && x >= stripWidth) {
            dragLane = resize
            resizeStartHeight = laneHeight(lanes[resize])
            return Gesture.RESIZE
        }
        if (dragLane < 0) return Gesture.NONE
        val top = laneTop(dragLane)
        val lh = laneHeight(lanes[dragLane])
        if (x < stripWidth) {
            faderRect(top, lh, r1)
            if (x >= r1.left - dp(6f) && x <= r1.right + dp(6f)) {
                val now = android.os.SystemClock.uptimeMillis()
                // double tap on the fader resets it to 0 dB
                if (now - lastFaderTap < doubleTapTimeout && lastFaderLane == dragLane) {
                    lanes.getOrNull(dragLane)?.let { onLaneMixChanged?.invoke(dragLane, it.mix.copy(gainDb = 0f)) }
                    lastFaderTap = 0L
                    return Gesture.NONE
                }
                lastFaderTap = now
                lastFaderLane = dragLane
                return Gesture.FADER
            }
            return Gesture.STRIP_TAP
        }
        if (dragLane == active && SelectionMath.hasRange(selectionStart, selectionEnd)) {
            if (abs(x - timelineToX(selectionStart)) <= handleHit) return Gesture.START_HANDLE
            if (abs(x - timelineToX(selectionEnd)) <= handleHit) return Gesture.END_HANDLE
        }
        val lane = lanes[dragLane]
        if (y <= top + clipHeaderHeight + dp(4f) && totalFrames > 0) {
            val cs = timelineToX((lane.offset.toDouble() / totalFrames).toFloat())
            val ce = timelineToX(((lane.offset + lane.frames).toDouble() / totalFrames).toFloat())
            if (x >= cs && x <= ce) {
                moveStartOffset = lane.offset
                moveOffset = lane.offset
                armLongPress()
                return Gesture.MOVE_CLIP
            }
        }
        return Gesture.POSSIBLE_TAP
    }

    private fun applyFader(y: Float) {
        val lane = lanes.getOrNull(dragLane) ?: return
        faderRect(laneTop(dragLane), laneHeight(lane), r1)
        val db = dbForFaderY(r1, y)
        if (db != lane.mix.gainDb) onLaneMixChanged?.invoke(dragLane, lane.mix.copy(gainDb = db))
        invalidate()
    }

    private fun tapStrip(x: Float, y: Float) {
        val lane = lanes.getOrNull(dragLane) ?: return
        val top = laneTop(dragLane)
        if (y < top + stripHeader) {
            onLaneMenu?.invoke(dragLane)
            return
        }
        muteRect(top, r1)
        if (r1.contains(x, y) || (x < dp(36f) && y < top + dp(42f) && y > top + dp(14f))) {
            onLaneMixChanged?.invoke(dragLane, lane.mix.copy(mute = !lane.mix.mute))
            return
        }
        soloRect(top, r1)
        if (r1.contains(x, y) || (x < dp(36f) && y >= top + dp(42f) && y < top + dp(70f))) {
            onLaneMixChanged?.invoke(dragLane, lane.mix.copy(solo = !lane.mix.solo))
            return
        }
        if (dragLane != active) {
            active = dragLane
            onLaneSelected?.invoke(dragLane)
            invalidate()
        }
    }

    private fun tapTimeline(x: Float) {
        if (dragLane >= 0 && dragLane != active) {
            active = dragLane
            onLaneSelected?.invoke(dragLane)
        }
        val position = xToTimeline(x)
        if (SelectionMath.tapClearsSelection(position, selectionStart, selectionEnd)) {
            selectionStart = 0f
            selectionEnd = 1f
            selectionChanged()
        }
        playbackPosition = position
        invalidate()
        onPlayheadChanged?.invoke(playbackPosition)
    }

    private fun updateRange(x: Float) {
        val current = xToTimeline(x)
        selectionStart = min(rangeAnchor, current)
        selectionEnd = max(rangeAnchor, current)
        playbackPosition = selectionStart
        onPlayheadChanged?.invoke(playbackPosition)
        selectionChanged()
    }

    private fun selectionChanged() {
        invalidate()
        onSelectionChanged?.invoke(selectionStart, selectionEnd)
    }

    private fun dragBy(dx: Float, dy: Float) {
        if (gesture == Gesture.SCROLL) {
            scrollY -= dy
            clampScroll()
            invalidate()
            return
        }
        val span = visibleEnd - visibleStart
        if (span >= 0.9999f) return
        val delta = -dx / timelineWidth() * span
        val s = (visibleStart + delta).coerceIn(0f, 1f - span)
        visibleStart = s
        visibleEnd = s + span
        viewportChanged()
    }

    private fun viewportChanged() {
        invalidate()
        onViewportChanged?.invoke(visibleStart, visibleEnd)
    }

    private fun keepPlayheadVisible(follow: Boolean) {
        val span = visibleEnd - visibleStart
        if (span >= 0.9999f) return
        val newStart = when {
            playbackPosition < visibleStart || playbackPosition > visibleEnd -> playbackPosition - span / 2f
            follow && playbackPosition > visibleStart + span * FOLLOW_AT -> playbackPosition - span * FOLLOW_AT
            else -> return
        }.coerceIn(0f, 1f - span)
        if (newStart == visibleStart) return
        visibleStart = newStart
        visibleEnd = newStart + span
        onViewportChanged?.invoke(visibleStart, visibleEnd)
    }

    companion object {
        const val MIN_VISIBLE_FRAMES = 240
        private const val MIN_SELECTION_SPAN = 0.0005f
        private const val FOLLOW_AT = 0.5f
        private const val SNAP_PX = 12f
    }
}
