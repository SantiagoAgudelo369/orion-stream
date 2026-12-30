package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.os.SystemClock
import android.text.TextPaint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/** Cómo va la película en este instante. */
internal class Momento(
    val va: Long,
    val dura: Long,
    val cargado: Long = 0L,
    val pausada: Boolean = false,
    /** Se está moviendo a mano: [desde] es donde iba. */
    val moviendo: Boolean = false,
    val desde: Long = 0L,
    /** Dónde iba antes de un salto largo; queda marcado en la línea. */
    val marca: Long? = null,
    val buscando: Boolean = false,
    val velocidad: Float = 1f,
)

/**
 * La línea del tiempo del reproductor: por dónde va, cuánto falta y, mientras uno se mueve, a dónde cae. Debajo dice
 * con palabras qué hace cada tecla del control, o qué hace la opción que tiene el foco.
 *
 * Se dibuja en el lienzo de 1920 de ancho, como las demás pantallas.
 */
class LineaTiempo @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {
    internal var momento: () -> Momento? = { null }

    /** Lo que se dice debajo de la línea cuando el foco está en una opción. */
    internal var explica: String = ""
        set(v) {
            if (v == field) return
            field = v
            invalidate()
        }

    /** Si arriba hay algo que ver: la reseña. */
    internal var hayInformacion = true

    internal var enVivo: () -> Boolean = { false }

    /** La primera opción de la fila de abajo que se ve ahora. */
    internal var abajo: () -> Int = { NO_ID }

    /** Avisa a qué parte del reproductor pasó el foco. Vive lo que vive la vista: no queda nada enganchado a la ventana. */
    internal var alEnfocar: (View?) -> Unit = {}
    private val oreja = ViewTreeObserver.OnGlobalFocusChangeListener { _, nuevo -> alEnfocar(nuevo) }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnGlobalFocusChangeListener(oreja)
    }

    override fun onDetachedFromWindow() {
        viewTreeObserver.removeOnGlobalFocusChangeListener(oreja)
        super.onDetachedFromWindow()
    }

    // Mientras uno se mueve por la película, arriba y abajo no llevan a ninguna parte.
    private val quieta get() = momento()?.moviendo != true
    override fun getNextFocusDownId(): Int = if (quieta) abajo() else id
    override fun getNextFocusUpId(): Int = if (quieta) super.getNextFocusUpId() else id

    private val reloj = pluma(650, 62f)
    private val grande = pluma(650, 84f)
    private val estado = pluma(500, 38f)
    private val falta = pluma(500, 38f)
    private val termina = pluma(400, 38f, Marca.DATO)
    private val letra = pluma(400, 34f, Marca.RESENA)
    private val lapiz = Marca.trazo(8f)
    private val relleno = Marca.relleno()
    private val sombra = Marca.relleno(0x66000000)
    private val caja = RectF()
    private val teclas = Teclas(c)

    private var x = -1f
    private var ultimo = 0L

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
    }

    private fun pluma(peso: Int, cuerpo: Float, color: Int = Marca.TINTA): TextPaint =
        Marca.pluma(context, peso, cuerpo, color).apply {
            fontFeatureSettings = "tnum"
            // Encima de una escena clara la letra blanca se perdería.
            setShadowLayer(10f, 0f, 1f, 0xB3000000.toInt())
        }

    // El alto sale del ancho, como todo lo demás del lienzo: en cualquier televisor se ve completa.
    override fun onMeasure(w: Int, h: Int) {
        val ancho = MeasureSpec.getSize(w)
        setMeasuredDimension(ancho, (ALTO * ancho / Marca.ANCHO).roundToInt())
    }

    override fun onDraw(l: Canvas) {
        super.onDraw(l)
        val k = width / Marca.ANCHO
        if (k <= 0f) return
        val m = momento()
        val n = l.save()
        l.scale(k, k)
        if (m != null && m.dura > 0) pinta(l, m) else pintaSinTiempo(l)
        l.restoreToCount(n)
        // Un solo aviso pendiente: si cada dibujo dejara el suyo, con las teclas se irían sumando.
        removeCallbacks(tic)
        if (isShown) {
            if (sigue) postInvalidateOnAnimation() else postDelayed(tic, CADA)
        }
    }

    private var sigue = false
    private val tic = Runnable { invalidate() }

    /** Con el dedo o con un control de puntero: llevar la película a ese punto. null = soltó. */
    internal var alTocar: (Long?) -> Unit = {}

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val dura = momento()?.dura ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val parte = ((e.x * Marca.ANCHO / width - IZQ) / (DER - IZQ)).coerceIn(0f, 1f)
                alTocar((dura * parte).toLong())
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> alTocar(null)
        }
        return true
    }

    private fun lugar(t: Long, dura: Long) = IZQ + (DER - IZQ) * (t.toFloat() / dura).coerceIn(0f, 1f)

    private fun pinta(l: Canvas, m: Momento) {
        val ahora = SystemClock.uptimeMillis()
        val meta = lugar(m.va, m.dura)
        val dt = if (ultimo == 0L || ahora - ultimo > 400) 1000f else (ahora - ultimo).toFloat()
        ultimo = ahora
        x = if (x < 0f) meta else x + (meta - x) * (1f - exp(-dt / 60f))
        sigue = abs(meta - x) >= .8f
        if (!sigue) x = meta
        val foco = isFocused || m.moviendo

        if (m.moviendo) pintaMoviendo(l, m) else pintaQuieto(l, m)

        // La línea se corta antes de tocar el punto, como en el logotipo.
        val radio = if (m.moviendo) 20f else if (foco) 16f else 11f
        val grueso = if (foco) 11f else 7f
        val corte = radio + 10f
        sombra.strokeWidth = grueso + 6f
        lapiz.strokeWidth = grueso
        tramo(l, x + corte, DER, grueso, 0x8CF4F4F2.toInt())
        lugar(m.cargado, m.dura).let { if (it > x + corte) tramo(l, x + corte, it, grueso, 0xCCB9B9B4.toInt()) }
        tramo(l, IZQ, x - corte, grueso, Marca.TINTA)
        val marca = if (m.moviendo) m.desde else m.marca
        if (marca != null) {
            val mx = lugar(marca, m.dura)
            if (abs(mx - x) > corte) {
                caja.set(mx - 3f, LINEA - 20f, mx + 3f, LINEA + 20f)
                relleno.color = Marca.TINTA
                sombra(l, caja, 3f)
                l.drawRoundRect(caja, 3f, 3f, relleno)
            }
        }
        relleno.color = Marca.TINTA
        l.drawCircle(x, LINEA, radio + 3f, sombra)
        l.drawCircle(x, LINEA, radio, relleno)

        if (m.moviendo) {
            teclas.pinta(l, IZQ, AYUDA, listOf(
                Tecla(Tecla.Cual.OK, "Ver desde aquí"),
                Tecla(Tecla.Cual.ATRAS, "Volver a " + Frases.reloj(m.desde)),
            ))
            if (m.buscando) "Buscando esa escena…".let { l.drawText(it, DER - letra.measureText(it), AYUDA + 12f, letra) }
        } else if (isFocused) teclas.pinta(l, IZQ, AYUDA, listOfNotNull(
            Tecla(Tecla.Cual.LADOS, "Moverte"),
            Tecla(Tecla.Cual.OK, if (m.pausada) "Seguir" else "Pausar"),
            Tecla(Tecla.Cual.ARRIBA, "Reseña y reparto").takeIf { hayInformacion },
            Tecla(Tecla.Cual.ABAJO, "Opciones"),
        ))
        else if (explica.isNotEmpty()) l.drawText(Marca.unRenglon(explica, letra, DER - IZQ), IZQ, AYUDA + 12f, letra)
    }

    private fun sombra(l: Canvas, c: RectF, r: Float) {
        caja2.set(c.left - 3f, c.top - 3f, c.right + 3f, c.bottom + 3f)
        l.drawRoundRect(caja2, r + 3f, r + 3f, sombra)
    }

    private val caja2 = RectF()

    private fun tramo(l: Canvas, a: Float, b: Float, grueso: Float, color: Int) {
        if (b - a <= grueso) return
        lapiz.color = color
        l.drawLine(a + grueso / 2f, LINEA, b - grueso / 2f, LINEA, lapiz)
    }

    private fun pintaQuieto(l: Canvas, m: Momento) {
        val t = Frases.reloj(m.va)
        l.drawText(t, IZQ, TIEMPOS, reloj)
        if (m.pausada) l.drawText("En pausa", IZQ + reloj.measureText(t) + 30f, TIEMPOS, estado)
        val quedan = ((m.dura - m.va) / 60_000f).roundToInt()
        val a = if (quedan < 1) "Ya se acaba" else "Quedan " + Frases.duracion(quedan)
        val b = "termina a las " + hora(((m.dura - m.va) / m.velocidad).toLong())
        val wb = termina.measureText(b)
        l.drawText(b, DER - wb, TIEMPOS, termina)
        l.drawText(a, DER - wb - 26f - falta.measureText(a), TIEMPOS, falta)
    }

    private fun pintaMoviendo(l: Canvas, m: Momento) {
        val t = Frases.reloj(m.va)
        val w = grande.measureText(t)
        val salto = salto(m.va - m.desde)
        val ws = if (salto.isEmpty()) 0f else 26f + estado.measureText(salto)
        // El tiempo va encima del punto; en las orillas se queda adentro de la pantalla.
        val tx = (x - w / 2f).coerceIn(IZQ, DER - w - ws)
        l.drawText(t, tx, TIEMPOS, grande)
        if (salto.isNotEmpty()) l.drawText(salto, tx + w + 26f, TIEMPOS, estado)
        val total = Frases.reloj(m.dura)
        val wt = termina.measureText(total)
        if (tx + w + ws + 60f < DER - wt) l.drawText(total, DER - wt, TIEMPOS, termina)
    }

    private fun pintaSinTiempo(l: Canvas) {
        sigue = false
        val vivo = enVivo()
        if (vivo) l.drawText("En vivo", IZQ, TIEMPOS, reloj)
        lapiz.strokeWidth = 7f
        tramo(l, IZQ, DER, 7f, if (vivo) Marca.TINTA else 0x8CF4F4F2.toInt())
        if (!isFocused && explica.isNotEmpty()) l.drawText(Marca.unRenglon(explica, letra, DER - IZQ), IZQ, AYUDA + 12f, letra)
    }

    override fun onFocusChanged(gana: Boolean, direccion: Int, previo: android.graphics.Rect?) {
        super.onFocusChanged(gana, direccion, previo)
        invalidate()
    }

    override fun onVisibilityChanged(v: View, visible: Int) {
        super.onVisibilityChanged(v, visible)
        // Al volver a salir el punto aparece donde va, sin viajar desde donde estaba.
        x = -1f
        if (visible == VISIBLE) invalidate()
    }

    companion object {
        private const val IZQ = 96f
        private const val DER = 1824f
        private const val TIEMPOS = 74f
        private const val LINEA = 124f
        private const val AYUDA = 190f
        private const val ALTO = 232f
        private const val CADA = 300L

        /** «+1 min 20 s», «−40 s». Lo que se ha corrido desde donde iba. */
        internal fun salto(ms: Long): String {
            val s = (abs(ms) / 1000f).roundToInt()
            if (s == 0) return ""
            val signo = if (ms < 0) "−" else "+"
            val h = s / 3600
            val m = s % 3600 / 60
            val x = s % 60
            return signo + listOfNotNull(
                "$h h".takeIf { h > 0 }, "$m min".takeIf { m > 0 }, "$x s".takeIf { x > 0 && h == 0 }
            ).joinToString(" ")
        }

        /** La hora de dentro de [falta] milisegundos: «9:41 p. m.». */
        internal fun hora(falta: Long, ahora: Long = System.currentTimeMillis(), zona: TimeZone = TimeZone.getDefault()): String {
            val c = Calendar.getInstance(zona, Locale.US).apply { timeInMillis = ahora + falta }
            val h = c.get(Calendar.HOUR).let { if (it == 0) 12 else it }
            return "%d:%02d %s".format(Locale.US, h, c.get(Calendar.MINUTE), if (c.get(Calendar.AM_PM) == Calendar.AM) "a. m." else "p. m.")
        }
    }
}
