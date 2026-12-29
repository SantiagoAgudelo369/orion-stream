package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.SoundEffectConstants
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Un renglón de la izquierda: lo que se puede hacer con el título. */
internal class Accion(val que: String, val nombre: String, val dato: String = "")

/** Un renglón de la derecha: un sitio donde verla, o un episodio. */
internal class Renglon(
    val clave: String,
    val uno: String,
    val dos: String,
    val tres: String,
    /** Lo visto, de 0 a 1. */
    val avance: Float = 0f,
    /** Lo que se cuenta arriba mientras este renglón tiene el foco. */
    val resena: String = "",
)

internal class Panel(
    val titulo: String,
    val renglones: List<Renglon>,
    val clase: Clase,
    /** Va al lado del título, más suave. */
    val nota: String = "",
    /** Lo que se dice cuando no hay renglones. */
    val aviso: String = "",
) {
    enum class Clase { SITIOS, EPISODIOS, GENTE }
}

private const val SUAVE = 55f

private class AccionesView(c: Context) : Lienzo(c) {
    var lista: List<Accion> = emptyList()
    var i = 0
    var conFoco = true
    private var y = 0f
    private var ultimo = 0L
    private val letra = Marca.pluma(c, 500, 40f)
    private val chica = Marca.pluma(c, 400, 32f)
    private val barra = Marca.relleno(Marca.TINTA)
    private val caja = RectF()

    override fun pinta(l: Canvas) {
        val ahora = SystemClock.uptimeMillis()
        val dt = if (ultimo == 0L || ahora - ultimo > 120) 16f else (ahora - ultimo).toFloat()
        ultimo = ahora
        val caben = (alto / ALTO).toInt()
        val meta = max(0, i - caben + 1) * ALTO
        y += (meta - y) * (1f - exp(-dt / SUAVE))
        val sigue = abs(meta - y) >= .6f
        if (!sigue) y = meta
        lista.forEachIndexed { j, a ->
            val top = j * ALTO - y
            if (top > -ALTO && top < alto) {
                val foco = conFoco && j == i
                if (foco) {
                    caja.set(0f, top, ancho, top + ALTO)
                    l.drawRoundRect(caja, 10f, 10f, barra)
                }
                letra.color = if (foco) Marca.NEGRO else Marca.TINTA
                chica.color = if (foco) FOCO_CHICA else CHICA
                l.drawText(a.nombre, 26f, top + Marca.base(ALTO, 40f), letra)
                if (a.dato.isNotEmpty()) {
                    val x = 26f + letra.measureText(a.nombre) + 20f
                    l.drawText(Marca.unRenglon(a.dato, chica, ancho - 20f - x), x, top + Marca.base(ALTO, 40f), chica)
                }
            }
        }
        if (sigue) postInvalidateOnAnimation() else ultimo = 0L
    }

    companion object {
        const val ALTO = 71f
        val CHICA = 0xFFB0B0AB.toInt()
        val FOCO_CHICA = 0xFF3C3C39.toInt()
    }
}

private class PanelView(c: Context) : Lienzo(c) {
    var panel: Panel? = null
    var i = 0
    var conFoco = false
    private var y = 0f
    private var ultimo = 0L
    private val cabeza = Marca.pluma(c, 500, 33f, Marca.SUAVE)
    private val nota = Marca.pluma(c, 400, 30f, Marca.TENUE)
    private val fuerte = Marca.pluma(c, 600, 37f)
    private val media = Marca.pluma(c, 500, 37f)
    private val normal = Marca.pluma(c, 400, 36f)
    private val aviso = Marca.pluma(c, 400, 35f, Marca.RESENA)
    private val barra = Marca.relleno(Marca.TINTA)
    private val hilo = Marca.relleno(Marca.LINEA)
    private val caja = RectF()

    init {
        for (p in listOf(fuerte, media, normal)) p.fontFeatureSettings = "tnum"
    }

    fun caben() = ((alto - ARRIBA) / ALTO).toInt()

    fun salta() {
        y = meta()
        invalidate()
    }

    private fun meta(): Float {
        val n = panel?.renglones?.size ?: 0
        val c = caben()
        return (i - c / 2).coerceIn(0, max(0, n - c)) * ALTO
    }

    override fun pinta(l: Canvas) {
        val p = panel ?: return
        l.drawText(p.titulo, 26f, Marca.base(44f, 33f), cabeza)
        if (p.nota.isNotEmpty()) l.drawText(p.nota, 26f + cabeza.measureText(p.titulo) + 20f, Marca.base(44f, 33f), nota)
        if (p.renglones.isEmpty()) {
            Marca.renglones(p.aviso, aviso, 1000f, 7).forEachIndexed { n, s ->
                l.drawText(s, 26f, ARRIBA + 4f + n * 48f + Marca.base(48f, 35f), aviso)
            }
            return
        }
        val ahora = SystemClock.uptimeMillis()
        val dt = if (ultimo == 0L || ahora - ultimo > 120) 16f else (ahora - ultimo).toFloat()
        ultimo = ahora
        val m = meta()
        y += (m - y) * (1f - exp(-dt / SUAVE))
        val sigue = abs(m - y) >= .6f
        if (!sigue) y = m
        l.save()
        l.clipRect(0f, ARRIBA, ancho, ARRIBA + caben() * ALTO)
        val primero = max(0, (y / ALTO).toInt())
        for (j in primero..min(p.renglones.lastIndex, primero + caben() + 1)) {
            pintaRenglon(l, p, p.renglones[j], ARRIBA + j * ALTO - y, conFoco && j == i)
        }
        l.restore()
        if (sigue) postInvalidateOnAnimation() else ultimo = 0L
    }

    private fun pintaRenglon(l: Canvas, p: Panel, r: Renglon, top: Float, foco: Boolean) {
        if (foco) {
            caja.set(0f, top, ancho, top + ALTO)
            l.drawRoundRect(caja, 10f, 10f, barra)
        }
        val tinta = if (foco) Marca.NEGRO else Marca.TINTA
        val base = top + Marca.base(ALTO, 37f)
        fuerte.color = tinta
        media.color = tinta
        normal.color = if (foco) Marca.NEGRO else SITIO
        when (p.clase) {
            Panel.Clase.SITIOS -> {
                l.drawText(Marca.unRenglon(r.uno, fuerte, 290f), 26f, base, fuerte)
                val otra = normal.color
                normal.color = tinta
                l.drawText(Marca.unRenglon(r.dos, normal, 200f), 340f, base, normal)
                normal.color = otra
                l.drawText(Marca.unRenglon(r.tres, normal, ancho - 590f), 566f, base, normal)
            }

            Panel.Clase.EPISODIOS -> {
                l.drawText(r.uno, 26f, base, fuerte)
                val x = 26f + max(92f, fuerte.measureText(r.uno) + 28f)
                val w = normal.measureText(r.tres)
                l.drawText(Marca.unRenglon(r.dos, media, ancho - 26f - w - 30f - x), x, base, media)
                l.drawText(r.tres, ancho - 26f - w, base, normal)
                if (r.avance > 0f) {
                    val yy = top + ALTO - 7f
                    caja.set(x, yy, ancho - 26f, yy + 3f)
                    if (foco) {
                        hilo.color = 0xFFB9B9B4.toInt()
                        l.drawRect(caja, hilo)
                        hilo.color = Marca.NEGRO
                    } else {
                        hilo.color = 0xFF3A3A37.toInt()
                        l.drawRect(caja, hilo)
                        hilo.color = Marca.TINTA
                    }
                    caja.right = caja.left + (caja.right - caja.left) * r.avance.coerceIn(0f, 1f)
                    l.drawRect(caja, hilo)
                }
            }

            Panel.Clase.GENTE -> {
                l.drawText(Marca.unRenglon(r.uno, media, 500f), 26f, base, media)
                l.drawText(Marca.unRenglon(r.dos, normal, ancho - 580f), 552f, base, normal)
            }
        }
    }

    companion object {
        const val ALTO = 71f
        const val ARRIBA = 56f
        val SITIO = 0xFFB9B9B4.toInt()
    }
}

/** La ficha: la misma foto de Inicio, lo que se puede hacer a la izquierda y dónde verla a la derecha. */
internal class FichaView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : Escenario(c, a) {
    interface Manos {
        fun haz(a: Accion)
        fun sostiene(a: Accion)
        fun elige(r: Renglon)
        fun sostiene(r: Renglon)
        fun menu()
        fun mudo()
    }

    var manos: Manos? = null

    private val fondo = pon(FondoView(c), 300f, 0f, 1620f, 911f)
    private val datos = pon(DatosView(c), 172f, 0f, 1040f, 640f)
    private val izq = pon(AccionesView(c), 146f, 646f, 560f, 390f)
    private val der = pon(PanelView(c), 760f, 622f, 1080f, 414f)

    /** false = acciones, true = panel. */
    var enPanel = false
        private set
    val accion: Accion? get() = izq.lista.getOrNull(izq.i)
    val renglon: Renglon? get() = der.panel?.renglones?.getOrNull(der.i)
    val panel: Panel? get() = der.panel

    private var contenido: Contenido? = null
    private var fondoClave: String? = null
    private var pedidos: List<Fotos.Encargo> = emptyList()
    private val oreja: (String) -> Unit = { llego(it) }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Fotos.oye(oreja)
        Fotos.quiere(this, pedidos)
        fondoClave?.let { llego(it) }
    }

    override fun onDetachedFromWindow() {
        Fotos.calla(oreja)
        Fotos.suelta(this)
        super.onDetachedFromWindow()
    }

    private fun llego(clave: String) {
        datos.llego(clave)
        if (clave == fondoClave) Fotos.lista(clave)?.let { fondo.muestra(it) }
    }

    /** Foto, nombre y reseña. [encargos] trae las imágenes que hagan falta. */
    fun encabeza(c: Contenido, clave: String?, encargos: List<Fotos.Encargo>) {
        contenido = c
        pintaDatos()
        fondoClave = clave ?: fondoClave
        pedidos = encargos
        if (isAttachedToWindow) Fotos.quiere(this, encargos)
        clave?.let { llego(it) }
    }

    /** Sobre un episodio con reseña propia se lee la del episodio. */
    private fun pintaDatos() {
        val c = contenido ?: return
        val r = renglon?.resena.orEmpty()
        datos.muestra(
            if (enPanel && r.isNotEmpty()) Contenido(c.clave, c.titulo, c.puesto, c.meta, r, c.logo, c.gente) else c
        )
    }

    fun acciones(l: List<Accion>, foco: String? = null) {
        val k = foco ?: accion?.que
        izq.lista = l
        izq.i = l.indexOfFirst { it.que == k }.takeIf { it >= 0 } ?: izq.i.coerceIn(0, max(0, l.lastIndex))
        nombra()
        izq.invalidate()
    }

    fun panel(p: Panel, foco: String? = null, salta: Boolean = false) {
        // Los servidores entran a medida que contestan y el latino sube al primer puesto: si nadie está en la lista, se
        // muestra desde arriba; si alguien está, el foco sigue en el mismo servidor.
        val k = foco ?: renglon?.clave?.takeIf { enPanel || p.clase != Panel.Clase.SITIOS }
        val otro = der.panel?.titulo != p.titulo || der.panel?.clase != p.clase
        der.panel = p
        val n = p.renglones.indexOfFirst { it.clave == k }
        der.i = if (n >= 0) n else if (otro || k == null) 0 else der.i.coerceIn(0, max(0, p.renglones.lastIndex))
        if (p.renglones.isEmpty() && enPanel) lado(false)
        if (otro || salta) der.salta()
        nombra()
        pintaDatos()
        der.invalidate()
    }

    /** Pasa el foco a la izquierda o a la derecha. */
    fun lado(p: Boolean, foco: String? = null) {
        if (p && der.panel?.renglones.isNullOrEmpty()) return
        enPanel = p
        if (p && foco != null) der.panel?.renglones?.indexOfFirst { it.clave == foco }?.takeIf { it >= 0 }?.let { der.i = it }
        izq.conFoco = !p
        der.conFoco = p
        nombra()
        pintaDatos()
        izq.invalidate()
        der.invalidate()
    }

    private fun nombra() {
        contentDescription = if (enPanel) renglon?.let { "${it.uno}, ${it.dos}, ${it.tres}" }
        else accion?.let { (it.nombre + " " + it.dato).trim() }
    }

    private fun sube(d: Int): Boolean {
        val n = if (enPanel) der.panel?.renglones?.size ?: 0 else izq.lista.size
        val i = if (enPanel) der.i else izq.i
        val j = (i + d).coerceIn(0, max(0, n - 1))
        if (j == i) return true
        if (enPanel) der.i = j else izq.i = j
        playSoundEffect(if (d > 0) SoundEffectConstants.NAVIGATION_DOWN else SoundEffectConstants.NAVIGATION_UP)
        nombra()
        if (enPanel) pintaDatos()
        (if (enPanel) der else izq).invalidate()
        return true
    }

    override fun onKeyDown(codigo: Int, e: KeyEvent): Boolean = when (codigo) {
        KeyEvent.KEYCODE_DPAD_DOWN -> sube(1)
        KeyEvent.KEYCODE_DPAD_UP -> sube(-1)
        KeyEvent.KEYCODE_DPAD_RIGHT -> {
            if (!enPanel && !der.panel?.renglones.isNullOrEmpty()) {
                playSoundEffect(SoundEffectConstants.NAVIGATION_RIGHT)
                lado(true)
            }
            true
        }

        KeyEvent.KEYCODE_DPAD_LEFT -> {
            if (enPanel) {
                playSoundEffect(SoundEffectConstants.NAVIGATION_LEFT)
                lado(false)
            } else if (e.repeatCount == 0) manos?.menu()
            true
        }

        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
            if (e.repeatCount == 0) e.startTracking()
            true
        }

        KeyEvent.KEYCODE_MENU -> {
            sostiene()
            true
        }

        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY -> {
            izq.lista.firstOrNull()?.let { manos?.haz(it) }
            true
        }

        else -> super.onKeyDown(codigo, e)
    }

    private fun sostiene() {
        if (enPanel) renglon?.let { manos?.sostiene(it) } else accion?.let { manos?.sostiene(it) }
    }

    private fun ok() {
        playSoundEffect(SoundEffectConstants.CLICK)
        if (enPanel) renglon?.let { manos?.elige(it) } else accion?.let { manos?.haz(it) }
    }

    private fun esOk(k: Int) =
        k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER

    override fun onKeyLongPress(codigo: Int, e: KeyEvent): Boolean {
        if (!esOk(codigo)) return super.onKeyLongPress(codigo, e)
        sostiene()
        return true
    }

    override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean {
        if (!esOk(codigo)) return super.onKeyUp(codigo, e)
        if (e.isTracking && !e.isCanceled) ok()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        ok()
        return true
    }

    override fun onFocusChanged(gana: Boolean, direccion: Int, previo: android.graphics.Rect?) {
        super.onFocusChanged(gana, direccion, previo)
        izq.conFoco = gana && !enPanel
        der.conFoco = gana && enPanel
        izq.invalidate()
        der.invalidate()
    }
}
