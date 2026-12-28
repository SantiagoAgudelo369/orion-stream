package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SoundEffectConstants
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Explorar, Lo nuevo y Mi lista: una pared de carátulas que no se acaba, con las pestañas arriba.
 *
 * Al bajar, las pestañas se van y queda el renglón que dice cuál es la carátula escogida. Los títulos
 * nuevos solo entran por el final, así que lo que se está mirando nunca se mueve.
 */
internal class MuroView(c: Context) : Escenario(c) {
    interface Manos {
        fun abre(t: Tarjeta)
        fun menu()

        /** El foco se quedó en otra pestaña u otra opción: toca poner su catálogo. */
        fun cambia(pestana: Int, sub: Int)

        /** OK sobre una opción que ya está puesta. true si hizo algo. */
        fun pulsa(pestana: Int, sub: Int): Boolean
        fun mas()
        fun reintenta()
        fun zona(z: Zona)

        /** Las carátulas que están a la vista, cuando ya nadie está moviendo el foco. */
        fun miran(l: List<Tarjeta>)
    }

    enum class Zona { PESTANAS, SUBS, MURO }

    class Cabecera(
        val pestanas: List<String>,
        val pestana: Int,
        /** Dónde va la raya que separa las clases de los modos de ordenar. */
        val corte: Int = -1,
        val subs: List<String> = emptyList(),
        val sub: Int = 0,
        val nota: String = "",
    )

    var manos: Manos? = null
    private val pared = pon(Pared(c), 0f, 0f, Marca.ANCHO, Marca.ALTO)
    private val rejilla = Rejilla(c, W, H, "m")

    private var cab = Cabecera(emptyList(), 0)
    private var cat = Catalogo()
    var zona = Zona.PESTANAS
        private set

    /** Pestaña y opción con el foco; mientras se pasa de largo no se carga nada. */
    private var p = 0
    private var s = 0
    private var salto = 0L
    private val oreja: (String) -> Unit = {
        rejilla.llego(it)
        pared.invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Fotos.oye(oreja)
        pideFotos()
    }

    /** Mientras se estaba en otra aplicación, el equipo pudo botar las fotos. */
    override fun onWindowVisibilityChanged(v: Int) {
        super.onWindowVisibilityChanged(v)
        if (v == VISIBLE) pideFotos()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(asentar)
        removeCallbacks(mirar)
        Fotos.calla(oreja)
        Fotos.suelta(this)
        super.onDetachedFromWindow()
    }

    fun pon(cabecera: Cabecera, catalogo: Catalogo, z: Zona = zona) {
        val otro = cat !== catalogo
        cab = cabecera
        cat = catalogo
        p = cabecera.pestana
        s = cabecera.sub
        cambiaZona(if (z == Zona.MURO && catalogo.tarjetas.isEmpty()) Zona.PESTANAS else z)
        pared.acomoda(otro)
        crecio()
    }

    /** Entraron títulos por el final, o se terminó de cargar. */
    fun crecio() {
        cat.foco = cat.foco.coerceIn(0, max(0, cat.tarjetas.size - 1))
        nombra()
        pideFotos()
        pared.invalidate()
        if (cat.tarjetas.size < COLS * 6 && !cat.fin && !cat.cargando && !cat.fallo) manos?.mas()
    }

    private fun cambiaZona(z: Zona) {
        if (zona == z) return
        zona = z
        manos?.zona(z)
    }

    /** Atrás desde las carátulas: arriba del todo, sobre las pestañas. */
    fun sube() {
        cat.foco = 0
        cambiaZona(if (cab.subs.isNotEmpty()) Zona.SUBS else Zona.PESTANAS)
        nombra()
        pideFotos()
        pared.invalidate()
    }

    private fun nombra() {
        contentDescription = when (zona) {
            Zona.PESTANAS -> cab.pestanas.getOrNull(p)
            Zona.SUBS -> cab.subs.getOrNull(s)
            Zona.MURO -> cat.tarjetas.getOrNull(cat.foco)?.let { (listOf(it.obra?.titulo ?: it.nombre) + Renglones.de(it)).joinToString(", ") }
        }.orEmpty()
    }

    // ── Control remoto ─────────────────────────────────────────────────────────────────────────
    private val asentar = Runnable { asienta() }

    private fun asienta() {
        removeCallbacks(asentar)
        if (p != cab.pestana || (cab.subs.isNotEmpty() && s != cab.sub)) manos?.cambia(p, if (p == cab.pestana) s else -1)
    }

    private fun bajaAlMuro(): Boolean {
        asienta()
        if (cat.tarjetas.isEmpty()) {
            if (cat.fallo) manos?.reintenta()
            return true
        }
        cambiaZona(Zona.MURO)
        cat.foco = 0
        return hecho(SoundEffectConstants.NAVIGATION_DOWN)
    }

    private fun hecho(sonido: Int): Boolean {
        playSoundEffect(sonido)
        nombra()
        pideFotos()
        pared.invalidate()
        return true
    }

    private fun mueve(dx: Int, dy: Int, repite: Boolean): Boolean {
        val ahora = SystemClock.uptimeMillis()
        if (repite && ahora - salto < (if (dy != 0) 95 else 60)) return true
        salto = ahora
        val lado = if (dx > 0) SoundEffectConstants.NAVIGATION_RIGHT else SoundEffectConstants.NAVIGATION_LEFT
        when (zona) {
            Zona.PESTANAS -> when {
                dx != 0 -> {
                    val n = p + dx
                    if (n < 0 && !repite) manos?.menu()
                    if (n !in cab.pestanas.indices) return true
                    p = n
                    removeCallbacks(asentar)
                    postDelayed(asentar, QUIETO)
                    return hecho(lado)
                }

                dy > 0 -> {
                    asienta()
                    if (cab.subs.isEmpty()) return bajaAlMuro()
                    cambiaZona(Zona.SUBS)
                    return hecho(SoundEffectConstants.NAVIGATION_DOWN)
                }
            }

            Zona.SUBS -> when {
                dx != 0 -> {
                    val n = s + dx
                    if (n < 0 && !repite) manos?.menu()
                    if (n !in cab.subs.indices) return true
                    s = n
                    removeCallbacks(asentar)
                    postDelayed(asentar, QUIETO)
                    return hecho(lado)
                }

                dy > 0 -> return bajaAlMuro()
                else -> {
                    asienta()
                    cambiaZona(Zona.PESTANAS)
                    return hecho(SoundEffectConstants.NAVIGATION_UP)
                }
            }

            Zona.MURO -> {
                val i = cat.foco
                val ultima = cat.tarjetas.lastIndex
                val n = when {
                    dx < 0 && i % COLS == 0 -> {
                        if (!repite) manos?.menu()
                        return true
                    }

                    dy < 0 && i < COLS -> {
                        // Sostenida sube hasta arriba y ahí se queda; otra pulsación pasa a las pestañas.
                        if (repite) return true
                        cambiaZona(if (cab.subs.isNotEmpty()) Zona.SUBS else Zona.PESTANAS)
                        return hecho(SoundEffectConstants.NAVIGATION_UP)
                    }

                    dy > 0 && i + COLS > ultima -> if (i / COLS < ultima / COLS) ultima else i
                    else -> (i + dx + dy * COLS).coerceIn(0, max(0, ultima))
                }
                if (n >= ultima - COLS * 6 && !cat.fin) manos?.mas()
                if (n == i) return true
                cat.foco = n
                return hecho(
                    when {
                        dx != 0 -> lado
                        dy > 0 -> SoundEffectConstants.NAVIGATION_DOWN
                        else -> SoundEffectConstants.NAVIGATION_UP
                    }
                )
            }
        }
        return true
    }

    override fun onKeyDown(codigo: Int, e: KeyEvent): Boolean {
        val repite = e.repeatCount > 0
        return when (codigo) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> mueve(1, 0, repite)
            KeyEvent.KEYCODE_DPAD_LEFT -> mueve(-1, 0, repite)
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> mueve(0, 1, repite)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_CHANNEL_UP -> mueve(0, -1, repite)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!repite) e.startTracking()
                true
            }

            else -> super.onKeyDown(codigo, e)
        }
    }

    override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean {
        val ok = codigo == KeyEvent.KEYCODE_DPAD_CENTER || codigo == KeyEvent.KEYCODE_ENTER ||
            codigo == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (!ok) return super.onKeyUp(codigo, e)
        if (e.isTracking && !e.isCanceled) pulsa()
        return true
    }

    private fun pulsa() {
        playSoundEffect(SoundEffectConstants.CLICK)
        if (zona == Zona.MURO) {
            cat.tarjetas.getOrNull(cat.foco)?.let { manos?.abre(it) }
            return
        }
        if (cat.tarjetas.isEmpty() && cat.fallo) {
            manos?.reintenta()
            return
        }
        val puesta = p == cab.pestana && s == cab.sub
        if (puesta && manos?.pulsa(p, s) == true) return
        if (zona == Zona.PESTANAS && cab.subs.isNotEmpty() && p == cab.pestana) mueve(0, 1, false) else bajaAlMuro()
    }

    override fun performClick(): Boolean {
        super.performClick()
        pulsa()
        return true
    }

    override fun onFocusChanged(gana: Boolean, direccion: Int, previo: android.graphics.Rect?) {
        super.onFocusChanged(gana, direccion, previo)
        pared.invalidate()
    }

    private val mirar = Runnable {
        if (cat.pie != null) {
            val r = if (zona == Zona.MURO) cat.foco / COLS else 0
            manos?.miran(cat.tarjetas.subList(min(r * COLS, cat.tarjetas.size), min((r + 2) * COLS, cat.tarjetas.size)).toList())
        }
    }

    /** Se supo qué es alguna de las que se ven. */
    fun supo() {
        nombra()
        pared.invalidate()
    }

    private fun pideFotos() {
        if (!isAttachedToWindow) return
        removeCallbacks(mirar)
        postDelayed(mirar, 900L)
        val l = ArrayList<Fotos.Encargo>(56)
        val r = if (zona == Zona.MURO) cat.foco / COLS else 0
        for (d in intArrayOf(0, 1, -1, 2, 3, 4, -2)) {
            val a = (r + d) * COLS
            if (a < 0) continue
            for (i in a until min(cat.tarjetas.size, a + COLS)) rejilla.encargo(cat.tarjetas[i])?.let { l += it }
        }
        Fotos.quiere(this, l)
    }

    // ── Lo que se ve ───────────────────────────────────────────────────────────────────────────
    private inner class Pared(c: Context) : Lienzo(c) {
        private val letraPestana = Marca.pluma(c, 500, 36f)
        private val letraSub = Marca.pluma(c, 500, 35f)
        private val letraNota = Marca.pluma(c, 400, 33f, Marca.SUAVE)
        private val letraNombre = Marca.pluma(c, 600, 45f)
        private val letraDato = Marca.pluma(c, 400, 35f, Marca.DATO)
        private val letraCuenta = Marca.pluma(c, 400, 33f, Marca.SUAVE)
        private val letraAviso = Marca.pluma(c, 600, 58f)
        private val letraPie = Marca.pluma(c, 500, 30f)
        private val pies = HashMap<String, String>()
        private val barra = Marca.relleno(Marca.TINTA)
        private val negro = Marca.relleno(Marca.NEGRO)
        private val linea = Marca.trazo(2f, Marca.LINEA)
        private val sombra = Paint()
        private val caja = RectF()

        private var y = 0f
        private var xs = 0f
        private var xp = 0f
        private var luz = 1f
        private var ultimo = 0L

        private val conSubs get() = cab.subs.isNotEmpty()
        private val yRenglon get() = if (conSubs) 198f else if (cab.nota.isNotEmpty()) 182f else 134f
        private val tope get() = yRenglon + ALTO_RENGLON
        private val paso get() = if (cat.puestos || cat.pie != null) H + 82f else H + 28f

        fun acomoda(otro: Boolean) {
            if (otro) y = metaY()
            xs = metaX(cab.subs, s, letraSub, 6f)
            xp = metaX(cab.pestanas, p, letraPestana, 0f)
            invalidate()
        }

        private fun metaY(): Float {
            val r = if (zona == Zona.MURO) cat.foco / COLS else 0
            return if (r == 0) 0f else tope - (ARRIBA + ALTO_RENGLON) + (r - 1) * paso
        }

        private fun ancho(t: String, letra: Paint) = letra.measureText(t) + AIRE * 2

        /** La opción escogida siempre queda a la vista, con algo de la anterior. */
        private fun metaX(l: List<String>, cual: Int, letra: Paint, aire: Float): Float {
            var antes = 0f
            var total = 0f
            l.forEachIndexed { i, t ->
                val w = ancho(t, letra) + aire
                if (i < cual) antes += w
                total += w
            }
            if (l === cab.pestanas && cab.corte >= 0) total += 28f
            return min(max(0f, antes - 420f), max(0f, total - (DER - IZQ + AIRE * 2)))
        }

        override fun pinta(l: Canvas) {
            val ahora = SystemClock.uptimeMillis()
            val dt = if (ultimo == 0L || ahora - ultimo > 120) 16f else (ahora - ultimo).toFloat()
            ultimo = ahora
            val avance = 1f - exp(-dt / 55f)
            var sigue = false
            val my = metaY()
            y += (my - y) * avance
            if (abs(my - y) < .6f) y = my else sigue = true
            val mx = metaX(cab.subs, s, letraSub, 6f)
            xs += (mx - xs) * avance
            if (abs(mx - xs) < .6f) xs = mx else sigue = true
            val mp = metaX(cab.pestanas, p, letraPestana, 0f)
            xp += (mp - xp) * avance
            if (abs(mp - xp) < .6f) xp = mp else sigue = true

            if (carteles(l, ahora)) sigue = true

            val yr = max(ARRIBA, yRenglon - y)
            if (y > 1f) {
                l.drawRect(0f, 0f, Marca.ANCHO, yr + ALTO_RENGLON - 14f, negro)
                val a = yr + ALTO_RENGLON - 14f
                sombra.shader = LinearGradient(0f, a, 0f, a + 26f, Marca.NEGRO, 0, Shader.TileMode.CLAMP)
                l.drawRect(0f, a, Marca.ANCHO, a + 26f, sombra)
            }
            luz = 1f - y / (yRenglon - ARRIBA)
            if (luz > 0f) {
                pestanas(l, 50f - y)
                if (conSubs) subs(l, 124f - y)
                else if (cab.nota.isNotEmpty()) {
                    letraNota.alpha = (255 * luz).toInt()
                    l.drawText(cab.nota, IZQ, 124f - y + Marca.base(46f, 33f), letraNota)
                }
            }
            renglon(l, yr)
            if (sigue) postInvalidateOnAnimation() else ultimo = 0L
        }

        private fun carteles(l: Canvas, ahora: Long): Boolean {
            var sigue = false
            val hay = cat.tarjetas
            if (hay.isEmpty()) {
                if (cat.fallo) aviso(
                    l, when {
                        !Internet.hay.value -> "No hay conexión a internet"
                        cat.vacio != Catalogo.VACIO -> cat.vacio
                        else -> "La guía no contestó"
                    }, "OK para volver a intentar"
                )
                else if (cat.fin) aviso(l, cat.vacio, "")
                else for (r in 0..2) for (i in 0 until COLS) rejilla.hueco(l, IZQ + i * PASO, tope + r * paso - y)
                return false
            }
            val conFoco = zona == Zona.MURO && this@MuroView.isFocused
            var r = max(0, ((y - tope) / paso).toInt())
            while (true) {
                val yy = tope + r * paso - y
                if (yy > alto) break
                val a = r * COLS
                if (a >= hay.size + (if (cat.fin) 0 else COLS)) {
                    if (cat.fin) l.drawText(
                        if (hay.size == 1) "Es el único título" else "Hasta aquí llega: ${Frases.miles(hay.size)} títulos",
                        IZQ, yy + 44f, letraCuenta
                    )
                    break
                }
                if (yy + H > 0f) for (i in a until a + COLS) {
                    val x = IZQ + (i - a) * PASO
                    val t = hay.getOrNull(i)
                    if (t == null) {
                        if (!cat.fin) rejilla.hueco(l, x, yy)
                        continue
                    }
                    if (rejilla.pinta(l, t, x, yy, conFoco && i == cat.foco, ahora)) sigue = true
                    val pie = t.pie ?: cat.pie?.invoke(t).orEmpty().also { t.pie = it }
                    if (cat.puestos && t.puesto > 0) {
                        val w = Marca.anchoNumero(t.puesto, 36f, 3.8f)
                        val dice = if (pie.isEmpty()) 0f else letraPie.measureText(pie) + 16f
                        val x0 = x + (W - w - dice) / 2f
                        Marca.numero(l, t.puesto, x0, yy + H + 19f, 36f, 3.8f)
                        letraPie.color = Marca.TENUE
                        if (dice > 0f) l.drawText(pie, x0 + w + 16f, yy + H + 17f + Marca.base(40f, 30f), letraPie)
                    } else if (pie.isNotEmpty()) {
                        letraPie.color = if (FilasView.reciente(pie)) Marca.TINTA else Marca.TENUE
                        if (pies.size > 300) pies.clear()
                        val s = pies.getOrPut(pie) { Marca.unRenglon(pie, letraPie, PASO - 10f) }
                        l.drawText(s, x + 2f, yy + H + 17f + Marca.base(40f, 30f), letraPie)
                    }
                }
                r++
            }
            return sigue
        }

        private fun aviso(l: Canvas, t: String, abajo: String) {
            var yy = 420f
            Marca.parejos(t, letraAviso, 1250f, 4).forEach {
                l.drawText(it, IZQ, yy + Marca.base(70f, 58f), letraAviso)
                yy += 70f
            }
            if (abajo.isNotEmpty()) l.drawText(abajo, IZQ, yy + 16f + Marca.base(48f, 35f), letraDato)
        }

        private fun boton(l: Canvas, t: String, x: Float, y: Float, alto: Float, letra: Paint, cuerpo: Float, foco: Boolean, puesta: Boolean) {
            val w = ancho(t, letra)
            if (x > Marca.ANCHO || x + w < 0f) return
            if (foco) {
                caja.set(x, y, x + w, y + alto)
                l.drawRoundRect(caja, 10f, 10f, barra)
            } else if (puesta) {
                barra.alpha = (255 * luz).toInt()
                l.drawRect(x + AIRE, y + alto - 5f, x + w - AIRE, y + alto - 2f, barra)
                barra.alpha = 255
            }
            letra.color = if (foco) Marca.NEGRO else if (puesta) Marca.TINTA else Marca.TENUE
            letra.alpha = (255 * luz).toInt()
            l.drawText(t, x + AIRE, y + Marca.base(alto, cuerpo), letra)
        }

        private fun pestanas(l: Canvas, yy: Float) {
            val n = l.save()
            l.clipRect(IZQ - AIRE - 2f, yy - 4f, Marca.ANCHO, yy + 70f)
            var x = IZQ - AIRE - xp
            cab.pestanas.forEachIndexed { i, t ->
                if (i == cab.corte) {
                    l.drawLine(x + 14f, yy + 18f, x + 14f, yy + 46f, linea)
                    x += 28f
                }
                boton(l, t, x, yy, 64f, letraPestana, 36f, zona == Zona.PESTANAS && i == p, i == p)
                x += ancho(t, letraPestana)
            }
            l.restoreToCount(n)
        }

        private fun subs(l: Canvas, yy: Float) {
            val n = l.save()
            l.clipRect(IZQ - AIRE - 2f, yy - 4f, Marca.ANCHO, yy + 68f)
            var x = IZQ - AIRE - xs
            cab.subs.forEachIndexed { i, t ->
                boton(l, t, x, yy, 62f, letraSub, 35f, zona == Zona.SUBS && i == s, i == s)
                x += ancho(t, letraSub) + 6f
            }
            l.restoreToCount(n)
        }

        private fun cuenta(): String {
            val n = cat.tarjetas.size
            if (n == 0) return ""
            return Frases.miles(n) + (if (n == 1) " título" else " títulos") + if (cat.fin) "" else " y siguen"
        }

        private fun renglon(l: Canvas, yy: Float) {
            val base = yy + Marca.base(56f, 45f)
            val c = cuenta()
            val t = if (zona == Zona.MURO) cat.tarjetas.getOrNull(cat.foco) else null
            if (t == null) {
                l.drawText(c, IZQ, base, letraCuenta)
                return
            }
            val w = letraCuenta.measureText(c)
            l.drawText(c, DER - w, base, letraCuenta)
            val cabe = DER - w - 40f - IZQ
            val nombre = Marca.unRenglon(t.obra?.titulo ?: t.nombre, letraNombre, min(900f, cabe))
            l.drawText(nombre, IZQ, base, letraNombre)
            var x = IZQ + letraNombre.measureText(nombre) + 32f
            for (d in Renglones.de(t)) {
                val m = letraDato.measureText(d)
                if (x + m > IZQ + cabe) break
                l.drawText(d, x, base, letraDato)
                x += m + 28f
            }
        }
    }

    companion object {
        const val COLS = 7
        const val IZQ = 172f
        const val DER = 1824f
        const val W = 212f
        const val H = 318f
        const val PASO = 240f
        private const val ARRIBA = 32f
        private const val ALTO_RENGLON = 80f
        private const val AIRE = 16f
        private const val QUIETO = 320L
    }
}
