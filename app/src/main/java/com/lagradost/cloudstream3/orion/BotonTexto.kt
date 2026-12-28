package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.text.TextPaint
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import com.lagradost.cloudstream3.R
import kotlin.math.ceil

/**
 * Una opción del reproductor escrita con palabras. El código la trata como imagen (le cambia el dibujo al
 * pausar y al seguir); aquí se escribe lo que dice su contentDescription, igual que las demás opciones.
 */
class BotonTexto @JvmOverloads constructor(c: Context, a: AttributeSet? = null, d: Int = 0) :
    AppCompatImageView(c, a, d) {
    private val letra = TextPaint(TextPaint.ANTI_ALIAS_FLAG or TextPaint.SUBPIXEL_TEXT_FLAG).apply {
        typeface = ResourcesCompat.getFont(c, R.font.redhattext_500)
        textSize = 18f * resources.displayMetrics.density
    }
    private val color = ContextCompat.getColorStateList(c, R.color.orion_rep_letra_opcion)!!
    private val texto get() = contentDescription?.toString().orEmpty()

    override fun setImageResource(r: Int) {
        super.setImageResource(r)
        if (id == R.id.player_pause_play) contentDescription = context.getString(
            when (r) {
                R.drawable.netflix_pause, R.drawable.play_to_pause -> R.string.orion_rep_pausar
                R.drawable.ic_baseline_replay_24 -> R.string.orion_rep_otra_vez
                else -> R.string.orion_rep_seguir
            }
        )
    }

    override fun setContentDescription(t: CharSequence?) {
        if (t == contentDescription) return
        super.setContentDescription(t)
        requestLayout()
        invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        val ancho = maxOf(suggestedMinimumWidth, ceil(letra.measureText(texto)).toInt() + paddingLeft + paddingRight)
        val alto = ceil(letra.fontSpacing).toInt() + paddingTop + paddingBottom
        setMeasuredDimension(resolveSize(ancho, w), resolveSize(alto, h))
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(l: Canvas) {
        letra.color = color.getColorForState(drawableState, color.defaultColor)
        val m = letra.fontMetrics
        val x = (width + paddingLeft - paddingRight - letra.measureText(texto)) / 2f
        l.drawText(texto, x, (height + paddingTop - paddingBottom - m.ascent - m.descent) / 2f, letra)
    }
}
