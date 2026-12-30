package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.max

/** Una tecla del control y lo que hace. */
internal class Tecla(val cual: Cual, val hace: String) {
    enum class Cual { LADOS, OK, ARRIBA, ABAJO, ATRAS }
}

/** Las teclas del control dibujadas, con lo que hacen al lado: nadie tiene que adivinar. */
internal class Teclas(c: Context) {
    private val letra = Marca.pluma(c, 400, 34f, Marca.RESENA).apply { setShadowLayer(10f, 0f, 1f, SOMBRA) }
    private val enTecla = Marca.pluma(c, 600, 26f)
    private val sombra = Marca.relleno(0x66000000)
    private val borde = Marca.trazo(2.5f, Marca.DATO)
    private val tinta = Marca.relleno()
    private val caja = RectF()
    private val flecha = Path().apply {
        moveTo(-6f, -10f)
        lineTo(9f, 0f)
        lineTo(-6f, 10f)
        close()
    }

    /** [y] es la mitad del renglón. */
    fun pinta(l: Canvas, x: Float, y: Float, t: List<Tecla>) {
        var px = x
        for (q in t) {
            px = when (q.cual) {
                Tecla.Cual.LADOS -> una(l, una(l, px, y, "", 180f) + 8f, y, "", 0f)
                Tecla.Cual.ARRIBA -> una(l, px, y, "", 270f)
                Tecla.Cual.ABAJO -> una(l, px, y, "", 90f)
                Tecla.Cual.OK -> una(l, px, y, "OK", 0f)
                Tecla.Cual.ATRAS -> una(l, px, y, "Atrás", 0f)
            } + 14f
            l.drawText(q.hace, px, y + 12f, letra)
            px += letra.measureText(q.hace) + 46f
        }
    }

    /** Dibuja una tecla y devuelve dónde termina. Sin texto lleva una flecha hacia [giro] grados. */
    private fun una(l: Canvas, px: Float, y: Float, texto: String, giro: Float): Float {
        val w = if (texto.isEmpty()) LADO else max(LADO, enTecla.measureText(texto) + 24f)
        caja.set(px, y - LADO / 2f, px + w, y + LADO / 2f)
        l.drawRoundRect(caja, 9f, 9f, sombra)
        l.drawRoundRect(caja, 9f, 9f, borde)
        if (texto.isEmpty()) {
            val n = l.save()
            l.translate(px + w / 2f, y)
            l.rotate(giro)
            l.drawPath(flecha, tinta)
            l.restoreToCount(n)
        } else l.drawText(texto, px + (w - enTecla.measureText(texto)) / 2f, y + 9.5f, enTecla)
        return px + w
    }

    private companion object {
        const val LADO = 42f
        val SOMBRA = 0xB3000000.toInt()
    }
}
