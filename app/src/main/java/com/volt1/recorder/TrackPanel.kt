package com.volt1.recorder

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt

/** What a track row shows. */
data class TrackRow(
    val name: String,
    val mix: TrackMix,
    val active: Boolean,
    val dirty: Boolean,
    val effects: Boolean = false
)

/**
 * Track list under the waveform: per track name (tap = edit this track,
 * hold = more), M / S, volume fader with dB readout and a level meter.
 */
class TrackPanel(
    private val container: LinearLayout,
    private val onSelect: (Int) -> Unit,
    private val onMixChanged: (Int, TrackMix) -> Unit,
    private val onMenu: (Int) -> Unit
) {
    private val context: Context = container.context
    private val density = context.resources.displayMetrics.density

    private class RowViews(
        val root: LinearLayout,
        val name: TextView,
        val mute: Button,
        val solo: Button,
        val fader: SeekBar,
        val db: TextView,
        val meter: MiniMeterView
    )

    private val rows = ArrayList<RowViews>()
    private var models: List<TrackRow> = emptyList()
    private val ballistics = Array(Mixer.MAX_TRACKS) { LevelMeter.Ballistics() }

    fun render(tracks: List<TrackRow>) {
        models = tracks
        while (rows.size < tracks.size) rows += createRow(rows.size)
        rows.forEachIndexed { i, row ->
            if (i >= tracks.size) {
                row.root.visibility = View.GONE
                return@forEachIndexed
            }
            val t = tracks[i]
            row.root.visibility = View.VISIBLE
            row.root.setBackgroundResource(
                if (t.active) R.drawable.studio_card_connected else R.drawable.studio_card
            )
            val label = "${i + 1}  ${t.name}" + (if (t.dirty) " •" else "") + (if (t.effects) "  FX" else "")
            if (row.name.text.toString() != label) row.name.text = label
            row.name.setTextColor(if (t.active) COLOR_ACTIVE else COLOR_TEXT)
            styleToggle(row.mute, t.mix.mute, COLOR_MUTE)
            styleToggle(row.solo, t.mix.solo, COLOR_SOLO)
            val progress = FaderMath.dbToProgress(t.mix.gainDb)
            if (row.fader.progress != progress) row.fader.progress = progress
            row.db.text = FaderMath.formatDb(t.mix.gainDb)
        }
    }

    /** Post-fader peaks (linear) per track, called every display frame. */
    fun setLevels(nowMs: Long, peaks: FloatArray?) {
        for (i in models.indices) {
            val db = Pcm24.linearToDb(peaks?.getOrNull(i) ?: 0f)
            ballistics[i].update(nowMs, db)
            rows[i].meter.setLevel(ballistics[i].barDb, ballistics[i].holdDb)
        }
    }

    private fun createRow(index: Int): RowViews {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        }

        val line = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val name = TextView(context).apply {
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(6), dp(4), dp(6))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onSelect(index) }
            setOnLongClickListener { onMenu(index); true }
            contentDescription = "Дорожка ${index + 1}: выбрать, удержать — меню"
        }

        val mute = toggle("M") {
            val t = models.getOrNull(index) ?: return@toggle
            onMixChanged(index, t.mix.copy(mute = !t.mix.mute))
        }
        val solo = toggle("S") {
            val t = models.getOrNull(index) ?: return@toggle
            onMixChanged(index, t.mix.copy(solo = !t.mix.solo))
        }

        val db = TextView(context).apply {
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            gravity = Gravity.END
            setTextColor(COLOR_TEXT)
            layoutParams = LinearLayout.LayoutParams(dp(50), LinearLayout.LayoutParams.WRAP_CONTENT)
        }

        val fader = SeekBar(context).apply {
            max = FaderMath.STEPS
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 1.25f)
            progressTintList = ColorStateList.valueOf(COLOR_ACTIVE)
            thumbTintList = ColorStateList.valueOf(COLOR_ACTIVE)
            contentDescription = "Громкость дорожки ${index + 1}"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val t = models.getOrNull(index) ?: return
                    val gain = FaderMath.progressToDb(progress)
                    db.text = FaderMath.formatDb(gain)
                    onMixChanged(index, t.mix.copy(gainDb = gain))
                }

                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
            })
        }

        line.addView(name)
        line.addView(mute)
        line.addView(solo)
        line.addView(fader)
        line.addView(db)

        val meter = MiniMeterView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4))
                .apply { topMargin = dp(2) }
        }

        root.addView(line)
        root.addView(meter)
        container.addView(root)
        return RowViews(root, name, mute, solo, fader, db, meter)
    }

    private fun toggle(label: String, onClick: () -> Unit) = Button(context, null, 0, 0).apply {
        text = label
        textSize = 12f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        stateListAnimator = null
        gravity = Gravity.CENTER
        setBackgroundResource(R.drawable.studio_button_tool)
        layoutParams = LinearLayout.LayoutParams(dp(32), dp(28)).apply { marginStart = dp(4) }
        setOnClickListener { onClick() }
    }

    private fun styleToggle(button: Button, on: Boolean, color: Int) {
        button.backgroundTintList = if (on) ColorStateList.valueOf(color) else null
        button.setTextColor(if (on) Color.rgb(11, 13, 16) else COLOR_TEXT)
        button.isSelected = on
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()

    companion object {
        val COLOR_ACTIVE = Color.rgb(92, 220, 165)
        val COLOR_TEXT = Color.rgb(201, 208, 216)
        val COLOR_MUTE = Color.rgb(238, 190, 72)
        val COLOR_SOLO = Color.rgb(108, 168, 255)
    }
}

/** Thin horizontal level bar with a peak-hold tick (-60..0 dBFS). */
class MiniMeterView(context: Context) : View(context) {
    private val off = Paint().apply { color = Color.rgb(32, 36, 43) }
    private val ok = Paint().apply { color = Color.rgb(92, 220, 165) }
    private val hot = Paint().apply { color = Color.rgb(238, 190, 72) }
    private val clip = Paint().apply { color = Color.rgb(255, 83, 83) }
    private val hold = Paint().apply { color = Color.rgb(244, 247, 250) }
    private var bar = Pcm24.SILENCE_DB
    private var peak = Pcm24.SILENCE_DB

    fun setLevel(barDb: Float, holdDb: Float) {
        if (kotlin.math.abs(barDb - bar) < 0.2f && kotlin.math.abs(holdDb - peak) < 0.2f) return
        bar = barDb
        peak = holdDb
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, off)
        val x = LevelMeter.dbToFraction(bar) * w
        val hotX = LevelMeter.dbToFraction(-12f) * w
        val clipX = LevelMeter.dbToFraction(-3f) * w
        canvas.drawRect(0f, 0f, minOf(x, hotX), h, ok)
        if (x > hotX) canvas.drawRect(hotX, 0f, minOf(x, clipX), h, hot)
        if (x > clipX) canvas.drawRect(clipX, 0f, x, h, clip)
        if (peak > LevelMeter.FLOOR_DB) {
            val px = LevelMeter.dbToFraction(peak) * w
            canvas.drawRect((px - 2f).coerceAtLeast(0f), 0f, px, h, hold)
        }
    }
}
