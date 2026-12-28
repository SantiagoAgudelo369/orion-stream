package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.min

/** Dibuja carátulas sueltas. No decide nada: le dicen cuál, dónde y si tiene el foco. */
internal class Rejilla(private val c: Context, val ancho: Float, val alto: Float, private val prefijo: String = "") {
    private val llegadas = HashMap<String, Long>()
    private val nombres = HashMap<String, List<String>>()
    private val letra = Marca.pluma(c, 500, 30f, Marca.DATO)
    private val tintaFoto = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tintaCaja = Marca.relleno(Marca.CAJA)
    private val tintaHueco = Marca.relleno(0xFF111110.toInt())
    private val caja = RectF()

    fun clave(t: Tarjeta) = prefijo + t.foto

    fun encargo(t: Tarjeta): Fotos.Encargo? {
        val afiche = t.obra?.afiche
        val carta = t.carta
        val url = afiche?.let { Fotos.url("w342", it) } ?: carta?.posterUrl?.takeIf { it.isNotBlank() } ?: return null
        val cabeceras = if (afiche != null) null else carta?.posterHeaders
        return Fotos.Encargo(clave(t)) { Fotos.afiche(c, url, cabeceras, ancho.toInt(), alto.toInt(), RADIO) }
    }

    fun llego(clave: String) {
        if (clave.startsWith(prefijo) && Fotos.lista(clave) != null) llegadas[clave] = SystemClock.uptimeMillis()
    }

    /** true si todavía está apareciendo y hay que volver a pintar. */
    fun pinta(l: Canvas, t: Tarjeta, x: Float, y: Float, foco: Boolean, ahora: Long): Boolean {
        val k = clave(t)
        val b = Fotos.lista(k)?.takeIf { !it.isRecycled }
        var parte = 1f
        val desde = llegadas[k]
        if (b != null && desde != null) {
            parte = min(1f, (ahora - desde) / 170f)
            if (parte >= 1f) llegadas.remove(k)
        }
        caja.set(x, y, x + ancho, y + alto)
        if (b == null || parte < 1f) {
            l.drawRoundRect(caja, RADIO, RADIO, tintaCaja)
            if (b == null) {
                if (nombres.size > 400) nombres.clear()
                nombres.getOrPut(t.clave) { Marca.renglones(t.obra?.titulo ?: t.nombre, letra, ancho - 32f, 6) }
                    .forEachIndexed { i, s -> l.drawText(s, x + 16f, y + 16f + i * 37f + Marca.base(37f, 30f), letra) }
            }
        }
        if (b != null) {
            tintaFoto.alpha = (255 * parte).toInt()
            l.drawBitmap(b, null, caja, tintaFoto)
        }
        if (foco) Marca.foco(l, x, y, ancho, alto, RADIO)
        return b != null && parte < 1f
    }

    /** El puesto de una carátula que viene en camino. */
    fun hueco(l: Canvas, x: Float, y: Float) {
        caja.set(x, y, x + ancho, y + alto)
        l.drawRoundRect(caja, RADIO, RADIO, tintaHueco)
    }

    private companion object {
        const val RADIO = 9f
    }
}

/** Datos de un título en un renglón. */
internal object Renglones {
    private val hoy get() = Frases.dia()

    /** Qué es. Lo que dice un sitio solo se repite cuando ya se buscó en la guía y no está. */
    fun clase(t: Tarjeta, seguro: Boolean = false): String {
        val o = t.obra
        if (o != null) return o.clase
        if (seguro && !t.buscada) return ""
        return when (com.lagradost.cloudstream3.ui.result.workTypeClass(t.carta?.type)) {
            "movie" -> "Película"
            "tv" -> "Serie"
            "anime" -> "Anime"
            "cartoon" -> "Animación"
            "documentary" -> "Documental"
            else -> ""
        }
    }

    fun anio(t: Tarjeta): String = (t.obra?.anio ?: t.carta?.let { com.lagradost.cloudstream3.ui.result.yearOfSearchResponse(it) }
        ?: Frases.limpia(t.carta?.name.orEmpty()).second)?.takeIf { it in 1870..2100 }?.toString().orEmpty()

    /** Debajo de una carátula en una pestaña de una sola clase: el año, o lo que tenga de distinto. */
    fun pie(t: Tarjeta, esperada: String): String {
        val o = t.obra ?: return anio(t)
        val dia = hoy
        return when {
            o.clase != esperada -> o.clase
            o.fecha > dia -> if ((Frases.diasEntre(dia, o.fecha) ?: 999) < 300) "Sale " + Frases.corta(o.fecha, dia) else "Sale en ${o.anio}"
            else -> o.anio?.toString().orEmpty()
        }
    }

    /** «Sale el 5 de marzo de 2027» para lo que todavía no se estrena. */
    fun estreno(o: Obra): String? {
        if (o.fecha.length != 10 || o.fecha <= hoy) return null
        val (a, m, d) = o.fecha.split("-").map { it.toIntOrNull() ?: return null }
        return "Sale el $d de ${Frases.mes(m)} de $a"
    }

    fun de(t: Tarjeta): List<String> {
        val o = t.obra
        val c = clase(t)
        if (o == null) return listOfNotNull(
            c.takeIf { it.isNotEmpty() },
            (t.carta?.let { com.lagradost.cloudstream3.ui.result.yearOfSearchResponse(it) }
                ?: Frases.limpia(t.carta?.name.orEmpty()).second)?.takeIf { it in 1870..2100 }?.toString(),
            t.carta?.apiName?.let { "en $it" }
        )
        return listOfNotNull(
            c, estreno(o) ?: o.anio?.toString(),
            Frases.junta(o.temas).takeIf { it.isNotEmpty() },
            if (o.votos > 4 && o.nota > 0) "Nota " + Frases.nota(o.nota) else null
        )
    }
}
