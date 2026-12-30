package com.lagradost.cloudstream3.orion

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.lagradost.cloudstream3.ui.player.CS3IPlayer
import kotlin.math.abs

/** De a cuánto se corre el tiempo: un toque son 10 segundos; dejar la tecla hundida acelera de a poco. */
internal class Paso {
    private var sentido = 0
    private var desde = 0L
    private var ultima = 0L
    private var movio = 0L

    /** Cuánto se corre con esta tecla, en milisegundos. 0 = la tecla sigue hundida y todavía no toca otro salto. */
    fun toca(s: Int, ahora: Long, repetida: Boolean, toque: Long = TOQUE): Long {
        // Hay controles que al dejar hundida la tecla mandan muchos toques sueltos, uno cada décima de segundo.
        val hundida = s == sentido && (repetida || ahora - ultima <= SEGUIDA)
        ultima = ahora
        if (!hundida) {
            sentido = s
            desde = ahora
            movio = ahora
            return s * toque
        }
        if (ahora - movio < RITMO) return 0L
        movio = ahora
        return s * maxOf(toque, marcha(ahora - desde))
    }

    companion object {
        const val TOQUE = 10_000L
        private const val SEGUIDA = 120L
        private const val RITMO = 200L

        /** Cinco saltos por segundo: primero de a 10 s, para no pasarse, y más largos si se sigue hundiendo. */
        fun marcha(lleva: Long): Long = when {
            lleva < 1_600 -> 10_000L
            lleva < 4_000 -> 30_000L
            lleva < 8_000 -> 60_000L
            else -> 120_000L
        }
    }
}

/**
 * Moverse por la película viendo la escena de cada punto. Mientras dura está quieta y callada, y apenas se deja de
 * tocar sigue sola desde ahí. Nada de lo que pasa en el camino se guarda como «por dónde va».
 */
internal class Recorrido(private val reproductor: () -> CS3IPlayer?, private val cambio: () -> Unit) {
    private val reloj = Handler(Looper.getMainLooper())
    private val paso = Paso()
    private var sonaba = false
    private var vence = 0L
    private var empezo = 0L
    private var acabo = 0L

    var activo = false
        private set

    /** A dónde se va moviendo. */
    var va = 0L
        private set

    /** Dónde iba cuando empezó a moverse. */
    var desde = 0L
        private set

    /** Dónde iba antes del último salto largo, mientras tenga sentido ofrecer volver. */
    var vuelta: Long? = null
        private set
        get() = field?.takeIf { SystemClock.elapsedRealtime() < vence }

    fun puede() = reproductor()?.puedeRecorrer() == true

    fun mueve(sentido: Int, repetida: Boolean, toque: Long) {
        val p = reproductor() ?: return
        empieza(p)
        val cuanto = paso.toca(sentido, SystemClock.uptimeMillis(), repetida, toque)
        if (cuanto != 0L) lleva(p, va + cuanto)
        espera()
    }

    /** Con el dedo o un puntero: directo a ese punto. */
    fun lleva(ms: Long) {
        val p = reproductor() ?: return
        empieza(p)
        lleva(p, ms)
        espera()
    }

    private fun empieza(p: CS3IPlayer) {
        if (activo) return
        activo = true
        empezo = SystemClock.elapsedRealtime()
        desde = p.getPosition() ?: 0L
        va = desde
        sonaba = p.empiezaRecorrido()
    }

    private fun lleva(p: CS3IPlayer, ms: Long) {
        // El final no se toca: ahí la aplicación pasa sola al episodio siguiente. Y adelantar nunca devuelve.
        va = ms.coerceIn(0L, maxOf(0L, (p.getDuration() ?: 0L) - ORILLA, desde))
        p.asoma(va)
    }

    private fun espera() {
        reloj.removeCallbacksAndMessages(null)
        reloj.postDelayed({ sigue() }, QUIETO)
        cambio()
    }

    /** Se queda en este punto. */
    fun sigue() {
        if (!activo) return
        val ahora = SystemClock.elapsedRealtime()
        // Mientras sigue buscando el punto, varios saltos son uno solo: se vuelve a donde iba antes del primero.
        val antes = vuelta?.takeIf { empezo - acabo < SEGUIDOS } ?: desde
        vuelta = antes.takeIf { abs(va - it) >= LARGO }
        acabo = ahora
        vence = ahora + OFRECE
        acaba(va)
    }

    /** Se arrepintió: vuelve a donde iba. */
    fun cancela() {
        if (activo) acaba(desde)
    }

    /** Después de un salto largo, volver a donde iba. */
    fun vuelve() {
        val a = vuelta ?: return
        val p = reproductor() ?: return
        vuelta = null
        val seguia = p.empiezaRecorrido()
        p.terminaRecorrido(a, seguia)
        cambio()
    }

    /** Otro episodio, otro servidor o se cerró: lo de antes ya no vale. */
    fun olvida() {
        reloj.removeCallbacksAndMessages(null)
        // Lo que se vio de paso no puede quedar guardado como «por dónde va».
        if (activo) reproductor()?.terminaRecorrido(desde, false)
        activo = false
        vuelta = null
        cambio()
    }

    private fun acaba(donde: Long) {
        reloj.removeCallbacksAndMessages(null)
        activo = false
        reproductor()?.terminaRecorrido(donde, sonaba)
        cambio()
    }

    private companion object {
        /** Cuánto se espera sin tocar nada para que siga sola. */
        const val QUIETO = 1_300L
        const val ORILLA = 8_000L
        const val LARGO = 25_000L
        const val OFRECE = 180_000L
        const val SEGUIDOS = 40_000L
    }
}
