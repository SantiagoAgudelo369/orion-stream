package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SoundEffectConstants
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Buscar: el teclado a la izquierda y lo que va apareciendo a la derecha, sin tener que confirmar nada. */
internal class BuscarView(c: Context) : Escenario(c) {
    interface Manos {
        fun abre(t: Tarjeta)
        fun menu()
        fun voz()
        fun enResultados(si: Boolean)
    }

    private enum class Zona { TECLAS, LADO, RESULTADOS }

    var manos: Manos? = null
    private var modelo: BuscarModelo? = null
    var conVoz = false

    private var zona = Zona.TECLAS
    private var lado = 0
    private var salto = 0L
    private val lienzo = pon(Todo(c), 0f, 0f, Marca.ANCHO, Marca.ALTO)
    private val rejilla = Rejilla(c, ANCHO_CARTEL, ALTO_CARTEL, "b")
    private val oreja: (String) -> Unit = {
        rejilla.llego(it)
        lienzo.invalidate()
    }

    fun conecta(m: BuscarModelo) {
        modelo = m
        m.alCambiar = { cambio() }
        zona = if (m.enResultados && m.tarjetas.isNotEmpty()) Zona.RESULTADOS else Zona.TECLAS
        manos?.enResultados(zona == Zona.RESULTADOS)
        lienzo.quieto()
        cambio()
    }

    private fun cambio() {
        val m = modelo ?: return
        m.foco = m.foco.coerceIn(0, max(0, m.tarjetas.size - 1))
        if (zona == Zona.RESULTADOS && m.tarjetas.isEmpty()) pasaA(Zona.TECLAS)
        if (zona == Zona.LADO && lado > opciones().lastIndex) pasaA(Zona.TECLAS)
        nombra()
        pideFotos()
        lienzo.invalidate()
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
        removeCallbacks(mirar)
        Fotos.calla(oreja)
        Fotos.suelta(this)
        super.onDetachedFromWindow()
    }

    /** Lo que hay debajo del teclado. */
    private fun opciones(): List<String> = listOfNotNull(if (conVoz) VOZ else null) + modelo?.recientes.orEmpty().take(if (conVoz) 2 else 3)

    private fun pasaA(z: Zona) {
        zona = z
        modelo?.enResultados = z == Zona.RESULTADOS
        manos?.enResultados(z == Zona.RESULTADOS)
    }

    /** Atrás desde los resultados. */
    fun alTeclado() {
        pasaA(Zona.TECLAS)
        nombra()
        lienzo.invalidate()
    }

    private fun nombra() {
        val m = modelo ?: return
        contentDescription = when (zona) {
            Zona.TECLAS -> nombreTecla(m.tecla) + ". " + m.texto
            Zona.LADO -> opciones().getOrNull(lado)
            Zona.RESULTADOS -> m.tarjetas.getOrNull(m.foco)?.let { (listOf(it.obra?.titulo ?: it.nombre) + Renglones.de(it)).joinToString(", ") }
        }.orEmpty()
    }

    // ── Teclado ────────────────────────────────────────────────────────────────────────────────
    private fun nombreTecla(i: Int) = when (i) {
        ESPACIO -> "espacio"
        BORRAR -> "borrar"
        else -> LETRAS[i].toString()
    }

    private fun aprieta(i: Int, sostenida: Boolean) {
        val m = modelo ?: return
        m.escribe(
            when (i) {
                ESPACIO -> if (m.texto.isEmpty() || m.texto.endsWith(" ")) m.texto else m.texto + " "
                BORRAR -> if (sostenida && m.texto.length > 12) "" else m.texto.dropLast(1)
                else -> m.texto + LETRAS[i]
            }
        )
    }

    private fun fila(i: Int) = if (i >= ESPACIO) FILAS - 1 else i / COLS
    private fun columna(i: Int) = when (i) {
        ESPACIO -> 1
        BORRAR -> 4
        else -> i % COLS
    }

    private fun tecla(f: Int, c: Int) = if (f < FILAS - 1) f * COLS + c else if (c == 0) LETRAS.lastIndex else if (c < 4) ESPACIO else BORRAR

    private fun mueveTecla(dx: Int, dy: Int, repite: Boolean): Boolean {
        val m = modelo ?: return true
        val i = m.tecla
        val f = fila(i)
        val c = columna(i)
        if (dx < 0 && c == 0) {
            if (!repite) manos?.menu()
            return true
        }
        if (dx > 0 && (c == COLS - 1 || i == BORRAR)) {
            if (repite || m.tarjetas.isEmpty() || m.viejas) return true
            pasaA(Zona.RESULTADOS)
            return hecho(SoundEffectConstants.NAVIGATION_RIGHT)
        }
        if (dy > 0 && f == FILAS - 1) {
            if (opciones().isEmpty() || repite) return true
            lado = 0
            pasaA(Zona.LADO)
            return hecho(SoundEffectConstants.NAVIGATION_DOWN)
        }
        if (dy < 0 && f == 0) return true
        m.tecla = when {
            dx > 0 -> if (i == LETRAS.lastIndex) ESPACIO else if (i == ESPACIO) BORRAR else i + 1
            dx < 0 -> if (i == BORRAR) ESPACIO else if (i == ESPACIO) LETRAS.lastIndex else i - 1
            else -> tecla(f + dy, c)
        }
        return hecho(
            when {
                dx > 0 -> SoundEffectConstants.NAVIGATION_RIGHT
                dx < 0 -> SoundEffectConstants.NAVIGATION_LEFT
                dy > 0 -> SoundEffectConstants.NAVIGATION_DOWN
                else -> SoundEffectConstants.NAVIGATION_UP
            }
        )
    }

    private fun mueve(dx: Int, dy: Int, repite: Boolean): Boolean {
        val m = modelo ?: return true
        val ahora = SystemClock.uptimeMillis()
        if (repite && ahora - salto < 80) return true
        salto = ahora
        when (zona) {
            Zona.TECLAS -> return mueveTecla(dx, dy, repite)
            Zona.LADO -> when {
                dx < 0 -> if (!repite) manos?.menu()
                dx > 0 -> if (m.tarjetas.isNotEmpty() && !m.viejas) {
                    pasaA(Zona.RESULTADOS)
                    return hecho(SoundEffectConstants.NAVIGATION_RIGHT)
                }

                dy < 0 && lado == 0 -> {
                    pasaA(Zona.TECLAS)
                    m.tecla = ESPACIO
                    return hecho(SoundEffectConstants.NAVIGATION_UP)
                }

                else -> {
                    lado = (lado + dy).coerceIn(0, opciones().lastIndex)
                    return hecho(SoundEffectConstants.NAVIGATION_DOWN)
                }
            }

            Zona.RESULTADOS -> {
                val i = m.foco
                val ultima = m.tarjetas.lastIndex
                if (dx < 0 && i % ANCHAS == 0) {
                    if (repite) return true
                    pasaA(Zona.TECLAS)
                    return hecho(SoundEffectConstants.NAVIGATION_LEFT)
                }
                val n = when {
                    dy < 0 && i < ANCHAS -> i
                    dy > 0 && i + ANCHAS > ultima -> if (i / ANCHAS < ultima / ANCHAS) ultima else i
                    else -> (i + dx + dy * ANCHAS).coerceIn(0, ultima)
                }
                if (n >= ultima - ANCHAS * 2) m.mas()
                if (n == i) return true
                m.foco = n
                return hecho(if (dy > 0) SoundEffectConstants.NAVIGATION_DOWN else if (dy < 0) SoundEffectConstants.NAVIGATION_UP else if (dx > 0) SoundEffectConstants.NAVIGATION_RIGHT else SoundEffectConstants.NAVIGATION_LEFT)
            }
        }
        return true
    }

    private fun hecho(sonido: Int): Boolean {
        playSoundEffect(sonido)
        nombra()
        pideFotos()
        lienzo.invalidate()
        return true
    }

    override fun onKeyDown(codigo: Int, e: KeyEvent): Boolean {
        val repite = e.repeatCount > 0
        when (codigo) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> return mueve(1, 0, repite)
            KeyEvent.KEYCODE_DPAD_LEFT -> return mueve(-1, 0, repite)
            KeyEvent.KEYCODE_DPAD_DOWN -> return mueve(0, 1, repite)
            KeyEvent.KEYCODE_DPAD_UP -> return mueve(0, -1, repite)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_ENTER -> {
                if (!repite) e.startTracking()
                else if (zona == Zona.TECLAS && modelo?.tecla == BORRAR) aprieta(BORRAR, true)
                return true
            }

            KeyEvent.KEYCODE_DEL -> {
                aprieta(BORRAR, repite)
                return true
            }

            KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST -> if (conVoz) {
                manos?.voz()
                return true
            }
        }
        // Un teclado de verdad escribe directo.
        val letra = e.unicodeChar
        if (letra >= 32 && !e.isCtrlPressed && !e.isAltPressed) {
            modelo?.let { it.escribe(it.texto + String(Character.toChars(letra))) }
            return true
        }
        return super.onKeyDown(codigo, e)
    }

    override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean {
        val ok = codigo == KeyEvent.KEYCODE_DPAD_CENTER || codigo == KeyEvent.KEYCODE_ENTER ||
            codigo == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (!ok) return super.onKeyUp(codigo, e)
        if (e.isTracking && !e.isCanceled) pulsa()
        return true
    }

    private fun pulsa() {
        val m = modelo ?: return
        playSoundEffect(SoundEffectConstants.CLICK)
        when (zona) {
            Zona.TECLAS -> aprieta(m.tecla, false)
            Zona.LADO -> opciones().getOrNull(lado)?.let { if (conVoz && lado == 0) manos?.voz() else m.escribe(it) }
            Zona.RESULTADOS -> m.tarjetas.getOrNull(m.foco)?.let {
                m.recuerda()
                manos?.abre(it)
            }
        }
        lienzo.invalidate()
    }

    override fun performClick(): Boolean {
        super.performClick()
        pulsa()
        return true
    }

    override fun onFocusChanged(gana: Boolean, direccion: Int, previo: android.graphics.Rect?) {
        super.onFocusChanged(gana, direccion, previo)
        lienzo.invalidate()
    }

    private val mirar = Runnable {
        val m = modelo ?: return@Runnable
        val r = if (zona == Zona.RESULTADOS) m.foco / ANCHAS else 0
        m.confirma(m.tarjetas.subList(min(r * ANCHAS, m.tarjetas.size), min((r + 2) * ANCHAS, m.tarjetas.size)).toList())
    }

    private fun pideFotos() {
        val m = modelo ?: return
        if (!isAttachedToWindow) return
        removeCallbacks(mirar)
        postDelayed(mirar, 900L)
        val l = ArrayList<Fotos.Encargo>(30)
        val r = if (zona == Zona.RESULTADOS) m.foco / ANCHAS else 0
        for (d in intArrayOf(0, 1, -1, 2, 3)) {
            val a = (r + d) * ANCHAS
            if (a < 0) continue
            for (i in a until min(m.tarjetas.size, a + ANCHAS)) rejilla.encargo(m.tarjetas[i])?.let { l += it }
        }
        Fotos.quiere(this, l)
    }

    private inner class Todo(c: Context) : Lienzo(c) {
        private val letraTexto = Marca.pluma(c, 500, 64f)
        private val letraTecla = Marca.pluma(c, 500, 44f)
        private val letraTeclaFoco = Marca.pluma(c, 600, 44f, Marca.NEGRO)
        private val letraAncha = Marca.pluma(c, 500, 36f)
        private val letraLado = Marca.pluma(c, 400, 36f)
        private val letraTitulo = Marca.pluma(c, 400, 31f, Marca.TENUE)
        private val letraCuenta = Marca.pluma(c, 400, 35f, Marca.SUAVE)
        private val letraFoco = Marca.pluma(c, 600, 45f)
        private val letraDato = Marca.pluma(c, 400, 35f, Marca.DATO)
        private val letraNombre = Marca.pluma(c, 500, 31f)
        private val letraClase = Marca.pluma(c, 400, 30f, Marca.TENUE)
        private val barra = Marca.relleno(Marca.TINTA)
        private val negro = Marca.relleno(Marca.NEGRO)
        private val caja = RectF()
        private val nombres = HashMap<String, List<String>>()
        private var y = 0f
        private var ultimo = 0L

        private fun meta(): Float {
            val m = modelo ?: return 0f
            val r = if (zona == Zona.RESULTADOS) m.foco / ANCHAS else 0
            return max(0, r - 1) * PASO_Y
        }

        fun quieto() {
            y = meta()
        }

        override fun pinta(l: Canvas) {
            val m = modelo ?: return
            val ahora = SystemClock.uptimeMillis()
            val dt = if (ultimo == 0L || ahora - ultimo > 120) 16f else (ahora - ultimo).toFloat()
            ultimo = ahora
            var sigue = false
            val my = meta()
            y += (my - y) * (1f - exp(-dt / 55f))
            if (abs(my - y) < .6f) y = my else sigue = true

            if (resultados(l, m, ahora)) sigue = true
            if (y > 0f) l.drawRect(X_RES - 20f, 0f, Marca.ANCHO, ARRIBA - 14f, negro)
            arriba(l, m)
            texto(l, m)
            teclado(l, m)
            abajo(l, m)
            if (sigue) postInvalidateOnAnimation() else ultimo = 0L
        }

        /** Cuántos van; y sobre un resultado, su nombre completo con año y clase. */
        private fun arriba(l: Canvas, m: BuscarModelo) {
            val base = 88f + Marca.base(56f, 45f)
            val t = if (zona == Zona.RESULTADOS) m.tarjetas.getOrNull(m.foco) else null
            if (t == null) {
                l.drawText(Marca.unRenglon(m.frase, letraCuenta, 1090f), X_RES, base, letraCuenta)
                return
            }
            val datos = Renglones.de(t).take(3)
            val mide = datos.sumOf { (letraDato.measureText(it) + 28f).toDouble() }.toFloat()
            val nombre = Marca.unRenglon(t.obra?.titulo ?: t.nombre, letraFoco, max(520f, 1080f - mide))
            l.drawText(nombre, X_RES, base, letraFoco)
            var x = X_RES + letraFoco.measureText(nombre) + 30f
            for (d in datos) {
                val w = letraDato.measureText(d)
                if (x + w > 1860f) break
                l.drawText(d, x, base, letraDato)
                x += w + 28f
            }
        }

        private fun texto(l: Canvas, m: BuscarModelo) {
            val base = 70f + Marca.base(84f, 64f)
            if (m.texto.isEmpty()) {
                letraTexto.color = 0xFF8E8E89.toInt()
                letraTexto.textSize = 52f
                l.drawText("Escribe el nombre", 172f, base, letraTexto)
                letraTexto.textSize = 64f
                return
            }
            letraTexto.color = Marca.TINTA
            var t = m.texto
            val mide = letraTexto.measureText(t)
            letraTexto.textSize = if (mide > ANCHO_TEXTO) max(46f, 64f * ANCHO_TEXTO / mide) else 64f
            // Si ni así cabe, se ve el final, que es donde se está escribiendo.
            while (letraTexto.measureText(t) > ANCHO_TEXTO && t.length > 1) t = t.drop(1)
            l.drawText(t, 172f, base, letraTexto)
            val x = 172f + letraTexto.measureText(t) + 6f
            letraTexto.textSize = 64f
            l.drawRect(x, 83f, x + 5f, 143f, barra)
        }

        private fun teclado(l: Canvas, m: BuscarModelo) {
            val aqui = zona == Zona.TECLAS && this@BuscarView.isFocused
            for (i in 0..BORRAR) {
                val f = fila(i)
                val c = columna(i)
                val w = if (i == ESPACIO) TECLA_W * 3 else if (i == BORRAR) TECLA_W * 2 else TECLA_W
                val x = X_TEC + c * TECLA_W
                val yy = ARRIBA + f * TECLA_H
                val foco = aqui && i == m.tecla
                if (foco) {
                    caja.set(x, yy, x + w, yy + TECLA_H)
                    l.drawRoundRect(caja, 9f, 9f, barra)
                }
                val ancha = i >= ESPACIO
                val letra = if (ancha) letraAncha.also { it.color = if (foco) Marca.NEGRO else Marca.DATO } else if (foco) letraTeclaFoco else letraTecla
                val t = nombreTecla(i)
                l.drawText(t, x + (w - letra.measureText(t)) / 2f, yy + Marca.base(TECLA_H, if (ancha) 36f else 44f), letra)
            }
        }

        private fun abajo(l: Canvas, m: BuscarModelo) {
            val o = opciones()
            if (o.isEmpty()) return
            var yy = ARRIBA + FILAS * TECLA_H + 16f
            o.forEachIndexed { i, t ->
                if (i == (if (conVoz) 1 else 0) && m.recientes.isNotEmpty()) {
                    l.drawText("Antes buscaste", X_TEC + 20f, yy + Marca.base(48f, 31f), letraTitulo)
                    yy += 48f
                }
                val foco = zona == Zona.LADO && i == lado && this@BuscarView.isFocused
                if (foco) {
                    caja.set(X_TEC, yy, X_TEC + COLS * TECLA_W, yy + 62f)
                    l.drawRoundRect(caja, 9f, 9f, barra)
                }
                letraLado.color = if (foco) Marca.NEGRO else Marca.DATO
                l.drawText(Marca.unRenglon(t, letraLado, COLS * TECLA_W - 40f), X_TEC + 20f, yy + Marca.base(62f, 36f), letraLado)
                yy += 62f
            }
        }

        private fun resultados(l: Canvas, m: BuscarModelo, ahora: Long): Boolean {
            var sigue = false
            val aqui = zona == Zona.RESULTADOS && this@BuscarView.isFocused
            if (nombres.size > 300) nombres.clear()
            if (m.tarjetas.isEmpty()) {
                if (m.texto.isNotBlank() && m.buscando) for (i in 0 until ANCHAS * 2)
                    rejilla.hueco(l, X_RES + i % ANCHAS * PASO_X, ARRIBA + i / ANCHAS * PASO_Y)
                return false
            }
            var r = max(0, (y / PASO_Y).toInt())
            while (true) {
                val yy = ARRIBA + r * PASO_Y - y
                val a = r * ANCHAS
                if (yy > alto || a >= m.tarjetas.size) break
                for (i in a until min(m.tarjetas.size, a + ANCHAS)) {
                    val t = m.tarjetas[i]
                    val x = X_RES + (i - a) * PASO_X
                    if (rejilla.pinta(l, t, x, yy, aqui && i == m.foco, ahora)) sigue = true
                    letraNombre.color = if (aqui && i == m.foco) Marca.TINTA else Marca.SUAVE
                    val n = nombres.getOrPut(t.clave) { Marca.renglones(t.obra?.titulo ?: t.nombre, letraNombre, ANCHO_CARTEL, 2) }
                    n.forEachIndexed { j, s -> l.drawText(s, x, yy + ALTO_CARTEL + 14f + j * 37f + Marca.base(37f, 31f), letraNombre) }
                    // Tres que se llaman igual pueden ser una serie y dos películas: cada una dice qué es y de qué año.
                    val pie = t.pie ?: listOf(Renglones.clase(t, true), Renglones.anio(t)).filter { it.isNotEmpty() }
                        .joinToString(", ").replaceFirstChar { it.uppercase() }.also { t.pie = it }
                    l.drawText(pie, x, yy + ALTO_CARTEL + 14f + n.size * 37f + Marca.base(37f, 30f), letraClase)
                }
                r++
            }
            return sigue
        }
    }

    private companion object {
        const val LETRAS = "abcdefghijklmnñopqrstuvwxyz1234567890"
        const val ESPACIO = LETRAS.length
        const val BORRAR = ESPACIO + 1
        const val COLS = 6
        const val FILAS = 7
        const val TECLA_W = 80f
        const val TECLA_H = 80f
        const val X_TEC = 156f
        const val X_RES = 744f
        const val ARRIBA = 200f
        const val ANCHAS = 4
        const val ANCHO_CARTEL = 250f
        const val ALTO_CARTEL = 375f
        const val PASO_X = 278f
        const val PASO_Y = 526f
        const val ANCHO_TEXTO = 520f
        const val VOZ = "Buscar con la voz"
    }
}
