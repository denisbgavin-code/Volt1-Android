package com.volt1.recorder

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Per-track effects editor. Every change is applied at once ([onChange]),
 * so it can be heard live while the project plays.
 */
object EffectsDialog {

    fun show(context: Context, trackName: String, initial: TrackEffects, onChange: (TrackEffects) -> Unit) {
        var fx = initial
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }

        fun emit(next: TrackEffects) {
            fx = next
            onChange(next)
        }

        fun header(title: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
            column.addView(Switch(context).apply {
                text = title
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                isChecked = checked
                setPadding(0, dp(14), 0, dp(4))
                thumbTintList = ColorStateList.valueOf(ACCENT)
                setOnCheckedChangeListener { _, on -> onToggle(on) }
            })
        }

        fun slider(
            steps: Int,
            position: Int,
            label: (Int) -> String,
            onMove: (Int) -> Unit
        ) {
            val text = TextView(context).apply {
                textSize = 12f
                setTextColor(Color.rgb(180, 188, 198))
                this.text = label(position)
            }
            val bar = SeekBar(context).apply {
                max = steps
                progress = position
                progressTintList = ColorStateList.valueOf(ACCENT)
                thumbTintList = ColorStateList.valueOf(ACCENT)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(b: SeekBar, p: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        text.text = label(p)
                        onMove(p)
                    }
                    override fun onStartTrackingTouch(b: SeekBar) = Unit
                    override fun onStopTrackingTouch(b: SeekBar) = Unit
                })
            }
            column.addView(text)
            column.addView(bar)
        }

        fun linear(min: Float, max: Float, step: Float) = object {
            val steps = ((max - min) / step).roundToInt()
            fun value(p: Int) = min + p * step
            fun pos(v: Float) = ((v.coerceIn(min, max) - min) / step).roundToInt()
        }

        fun log(min: Float, max: Float, steps: Int = 200) = object {
            val steps = steps
            fun value(p: Int) = EffectsMath.logSlider(p, steps, min, max)
            fun pos(v: Float) = EffectsMath.logPosition(v, steps, min, max)
        }

        fun db(v: Float) = String.format(Locale.US, "%+.1f дБ", v)
        fun hz(v: Float) = if (v >= 1000f) String.format(Locale.US, "%.1f кГц", v / 1000f) else "${v.roundToInt()} Гц"
        fun ms(v: Float) = if (v >= 100f) "${v.roundToInt()} мс" else String.format(Locale.US, "%.1f мс", v)

        // ---- EQ
        val g = linear(-12f, 12f, 0.5f)
        header("Эквалайзер", fx.eq.enabled) { emit(fx.copy(eq = fx.eq.copy(enabled = it))) }
        column.addView(Switch(context).apply {
            text = "Срез низких (обрезной фильтр)"
            textSize = 13f
            isChecked = fx.eq.highPass
            setOnCheckedChangeListener { _, on -> emit(fx.copy(eq = fx.eq.copy(highPass = on, enabled = true))) }
        })
        val hp = log(20f, 400f)
        slider(hp.steps, hp.pos(fx.eq.highPassHz), { "Срез ниже: ${hz(hp.value(it))}" }) {
            emit(fx.copy(eq = fx.eq.copy(highPassHz = hp.value(it))))
        }
        slider(g.steps, g.pos(fx.eq.lowGainDb), { "Низ (${hz(fx.eq.lowHz)}): ${db(g.value(it))}" }) {
            emit(fx.copy(eq = fx.eq.copy(lowGainDb = g.value(it), enabled = true)))
        }
        val mf = log(150f, 8_000f)
        slider(mf.steps, mf.pos(fx.eq.midHz), { "Середина — частота: ${hz(mf.value(it))}" }) {
            emit(fx.copy(eq = fx.eq.copy(midHz = mf.value(it))))
        }
        slider(g.steps, g.pos(fx.eq.midGainDb), { "Середина — уровень: ${db(g.value(it))}" }) {
            emit(fx.copy(eq = fx.eq.copy(midGainDb = g.value(it), enabled = true)))
        }
        val q = log(0.3f, 6f)
        slider(q.steps, q.pos(fx.eq.midQ), { String.format(Locale.US, "Середина — добротность Q: %.2f", q.value(it)) }) {
            emit(fx.copy(eq = fx.eq.copy(midQ = q.value(it))))
        }
        slider(g.steps, g.pos(fx.eq.highGainDb), { "Верх (${hz(fx.eq.highHz)}): ${db(g.value(it))}" }) {
            emit(fx.copy(eq = fx.eq.copy(highGainDb = g.value(it), enabled = true)))
        }

        // ---- Compressor
        header("Компрессор", fx.compressor.enabled) { emit(fx.copy(compressor = fx.compressor.copy(enabled = it))) }
        val th = linear(-48f, 0f, 0.5f)
        slider(th.steps, th.pos(fx.compressor.thresholdDb), { "Порог: ${db(th.value(it))}" }) {
            emit(fx.copy(compressor = fx.compressor.copy(thresholdDb = th.value(it))))
        }
        val r = linear(1f, 20f, 0.1f)
        slider(r.steps, r.pos(fx.compressor.ratio), { String.format(Locale.US, "Степень: %.1f : 1", r.value(it)) }) {
            emit(fx.copy(compressor = fx.compressor.copy(ratio = r.value(it))))
        }
        val at = log(0.1f, 100f)
        slider(at.steps, at.pos(fx.compressor.attackMs), { "Атака: ${ms(at.value(it))}" }) {
            emit(fx.copy(compressor = fx.compressor.copy(attackMs = at.value(it))))
        }
        val rl = log(10f, 1_000f)
        slider(rl.steps, rl.pos(fx.compressor.releaseMs), { "Восстановление: ${ms(rl.value(it))}" }) {
            emit(fx.copy(compressor = fx.compressor.copy(releaseMs = rl.value(it))))
        }
        val kn = linear(0f, 18f, 0.5f)
        slider(kn.steps, kn.pos(fx.compressor.kneeDb), { "Мягкость перегиба: ${db(kn.value(it)).removePrefix("+")}" }) {
            emit(fx.copy(compressor = fx.compressor.copy(kneeDb = kn.value(it))))
        }
        val mk = linear(0f, 24f, 0.5f)
        slider(mk.steps, mk.pos(fx.compressor.makeupDb), { "Подъём после компрессии: ${db(mk.value(it))}" }) {
            emit(fx.copy(compressor = fx.compressor.copy(makeupDb = mk.value(it))))
        }

        // ---- Limiter
        header("Лимитер", fx.limiter.enabled) { emit(fx.copy(limiter = fx.limiter.copy(enabled = it))) }
        val ce = linear(-12f, 0f, 0.1f)
        slider(ce.steps, ce.pos(fx.limiter.ceilingDb), { "Потолок: ${db(ce.value(it))}" }) {
            emit(fx.copy(limiter = fx.limiter.copy(ceilingDb = ce.value(it))))
        }
        val lr = log(5f, 500f)
        slider(lr.steps, lr.pos(fx.limiter.releaseMs), { "Восстановление: ${ms(lr.value(it))}" }) {
            emit(fx.copy(limiter = fx.limiter.copy(releaseMs = lr.value(it))))
        }

        column.addView(TextView(context).apply {
            text = "Изменения слышны сразу во время воспроизведения и попадают в «Свести в WAV». " +
                "Файлы дорожек не меняются."
            textSize = 11f
            gravity = Gravity.START
            setTextColor(Color.rgb(127, 135, 147))
            setPadding(0, dp(12), 0, 0)
        })

        AlertDialog.Builder(context)
            .setTitle("Эффекты: $trackName")
            .setView(ScrollView(context).apply { addView(column) })
            .setPositiveButton("Готово", null)
            .setNeutralButton("Сбросить всё") { _, _ -> emit(TrackEffects()) }
            .show()
    }

    private val ACCENT = Color.rgb(92, 220, 165)
}
