package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import com.lagradost.cloudstream3.R
import kotlin.math.roundToInt

/** Vista que se dibuja en el lienzo de 1920 x 1080; [k] son los píxeles reales por cada px del diseño. */
internal abstract class Lienzo(c: Context) : View(c) {
    var k = 1f

    init {
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        tag = c.getString(R.string.tv_no_focus_tag)
    }

    final override fun onDraw(l: Canvas) {
        super.onDraw(l)
        val n = l.save()
        l.scale(k, k)
        pinta(l)
        l.restoreToCount(n)
    }

    abstract fun pinta(l: Canvas)

    /** Ancho y alto de la vista en px del diseño. */
    val ancho get() = width / k
    val alto get() = height / k
}

/** Pone cada pieza en su sitio exacto del lienzo, sea cual sea la resolución del televisor. */
internal open class Escenario @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : ViewGroup(c, a) {
    class Sitio(val x: Float, val y: Float, val w: Float, val h: Float) : LayoutParams(0, 0)

    var k = 1f
        private set

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        setBackgroundColor(Marca.NEGRO)
        tag = c.getString(R.string.tv_no_focus_tag)
        if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
    }

    protected fun <T : View> pon(v: T, x: Float, y: Float, w: Float, h: Float): T {
        addView(v, Sitio(x, y, w, h))
        return v
    }

    override fun onMeasure(anchoSpec: Int, altoSpec: Int) {
        val w = MeasureSpec.getSize(anchoSpec)
        val h = if (MeasureSpec.getMode(altoSpec) == MeasureSpec.UNSPECIFIED) w * 9 / 16 else MeasureSpec.getSize(altoSpec)
        setMeasuredDimension(w, h)
        k = w / Marca.ANCHO
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            val s = v.layoutParams as? Sitio ?: continue
            (v as? Lienzo)?.k = k
            v.measure(
                MeasureSpec.makeMeasureSpec((s.w * k).roundToInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec((s.h * k).roundToInt(), MeasureSpec.EXACTLY)
            )
        }
    }

    override fun onLayout(cambio: Boolean, izq: Int, arr: Int, der: Int, aba: Int) {
        for (i in 0 until childCount) {
            val v = getChildAt(i)
            val s = v.layoutParams as? Sitio ?: continue
            val x = (s.x * k).roundToInt()
            val y = (s.y * k).roundToInt()
            v.layout(x, y, x + v.measuredWidth, y + v.measuredHeight)
        }
    }

    override fun checkLayoutParams(p: LayoutParams?) = p is Sitio
    override fun generateDefaultLayoutParams(): LayoutParams = Sitio(0f, 0f, 0f, 0f)
}
