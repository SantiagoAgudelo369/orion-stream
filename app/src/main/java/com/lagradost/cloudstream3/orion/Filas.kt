package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Una carátula de Inicio. Puede venir de la guía pública ([obra]) o de un sitio ([carta]). */
internal class Tarjeta(
    val clave: String,
    val nombre: String,
    obra: Obra? = null,
    carta: SearchResponse? = null,
    val puesto: Int = 0,
) {
    @Volatile var obra: Obra? = obra
    @Volatile var carta: SearchResponse? = carta

    /** Ya se buscó en la guía, se haya encontrado o no. */
    @Volatile var buscada = obra != null

    /** Lo que dice debajo de la carátula: qué es, o desde cuándo se puede ver. null = falta decidirlo. */
    @Volatile var pie: String? = null

    val retoma: DataStoreHelper.ResumeWatchingResult? get() = carta as? DataStoreHelper.ResumeWatchingResult

    /** Imagen de la carátula. Se decide una vez para que no cambie a la vista. */
    val foto: String by lazy {
        this.carta?.let { "a:${it.apiName}|${it.url}" } ?: "a:${this.obra?.clave}"
    }

    fun claveTarjeta(): String = "s:${carta?.url}|${obra?.clave.orEmpty()}"

    fun avance(): Float {
        val p = retoma?.watchPos ?: return 0f
        return if (p.duration <= 0) 0f else (p.position.toFloat() / p.duration).coerceIn(0f, 1f)
    }
}

internal class Fila(
    val clave: String,
    val titulo: String,
    val nota: String,
    val clase: Clase,
    val tarjetas: List<Tarjeta>,
    /** Nombre de la fila en el catálogo de los sitios, para pedir más al llegar al final. */
    val deSitios: String? = null,
    val hayMas: Boolean = false,
) {
    enum class Clase(val alto: Float, val paso: Float, val caben: Int, val ancho: Float, val altoFoto: Float) {
        SEGUIR(338f, 396f, 4, 372f, 209f),
        TOP(450f, 224f, 7, 200f, 300f),
        AFICHES(406f, 224f, 7, 200f, 300f),
        CON_PIE(450f, 224f, 7, 200f, 300f),
    }
}

/** Las filas de abajo. Solo mueve imágenes ya listas: ni mide, ni crea vistas, ni abre archivos. */
internal class FilasView(c: Context) : Lienzo(c) {
    private var filas: List<Fila> = emptyList()
    private var cimas = FloatArray(0)
    private var fila = 0
    private var columnas = IntArray(0)
    private var conFoco = true

    private var y = 0f
    private var x = FloatArray(0)
    private var ultimo = 0L
    private val llegadas = HashMap<String, Long>()

    private val letraFila = Marca.pluma(c, 600, 38f)
    private val letraNota = Marca.pluma(c, 400, 31f, Marca.TENUE)
    private val letraCaja = Marca.pluma(c, 500, 30f, Marca.DATO)
    private val letraPie = Marca.pluma(c, 500, 30f, Marca.DATO)
    private val pies = HashMap<String, String>()
    private val tintaFoto = Paint(Paint.FILTER_BITMAP_FLAG)
    private val tintaCaja = Marca.relleno(Marca.CAJA)
    private val caja = RectF()
    private val nombres = HashMap<String, List<String>>()

    private fun corrida(f: Int): Float {
        val r = filas[f]
        return min(columnas[f], max(0, r.tarjetas.size - r.clase.caben)) * r.clase.paso
    }

    /** Cambia lo que hay. [quieto] = sin animar (la primera vez o al volver). */
    fun pon(nuevas: List<Fila>, f: Int, c: IntArray, quieto: Boolean) {
        val antes = filas
        val corridas = x
        filas = nuevas
        cimas = FloatArray(nuevas.size + 1)
        nuevas.forEachIndexed { i, r -> cimas[i + 1] = cimas[i] + r.clase.alto }
        fila = f
        columnas = c
        x = FloatArray(nuevas.size) { i ->
            val j = antes.indexOfFirst { it.clave == nuevas[i].clave }
            if (quieto || j < 0) corrida(i) else corridas[j]
        }
        // Entran filas nuevas por encima o por debajo y la que se está mirando no se mueve.
        y = cimas.getOrElse(f) { 0f }
        nombres.clear()
        invalidate()
    }

    fun mueve(f: Int, c: IntArray) {
        fila = f
        columnas = c
        invalidate()
    }

    fun foco(si: Boolean) {
        if (conFoco == si) return
        conFoco = si
        invalidate()
    }

    fun llego(clave: String) {
        if (Fotos.lista(clave) != null) llegadas[clave] = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun pinta(l: Canvas) {
        if (filas.isEmpty()) return
        val ahora = SystemClock.uptimeMillis()
        val dt = if (ultimo == 0L || ahora - ultimo > 120) 16f else (ahora - ultimo).toFloat()
        ultimo = ahora
        val avance = 1f - exp(-dt / SUAVE)
        var sigue = false

        val metaY = cimas[fila]
        y += (metaY - y) * avance
        if (abs(metaY - y) < .6f) y = metaY else sigue = true

        val desdeFila = max(0, fila - 1)
        for (r in desdeFila until filas.size) {
            val arriba = cimas[r] - y
            if (arriba > alto) break
            val f = filas[r]
            if (arriba + f.clase.alto <= 0f) continue
            // La fila que se va hacia arriba se apaga antes de chocar con la reseña.
            val luz = if (arriba >= 0f) 1f else max(0f, 1f + arriba / 110f)
            if (luz <= 0f) continue
            val meta = corrida(r)
            x[r] += (meta - x[r]) * avance
            if (abs(meta - x[r]) < .6f) x[r] = meta else sigue = true
            if (pintaFila(l, r, f, arriba, luz, ahora)) sigue = true
        }
        if (sigue) postInvalidateOnAnimation() else ultimo = 0L
    }

    private fun pintaFila(l: Canvas, r: Int, f: Fila, arriba: Float, luz: Float, ahora: Long): Boolean {
        var sigue = false
        val a = (255 * luz).toInt()
        val base = arriba + Marca.base(48f, 38f)
        letraFila.color = if (r == fila) Marca.TINTA else Marca.TENUE
        letraFila.alpha = a
        l.drawText(f.titulo, MARGEN, base, letraFila)
        if (f.nota.isNotEmpty()) {
            letraNota.alpha = a
            l.drawText(f.nota, MARGEN + letraFila.measureText(f.titulo) + 22f, base, letraNota)
        }
        val c = f.clase
        val top = arriba + 64f
        val primera = max(0, ((x[r] - MARGEN - c.ancho) / c.paso).toInt())
        var i = primera
        while (i < f.tarjetas.size) {
            val cx = MARGEN + i * c.paso - x[r]
            if (cx > ancho) break
            if (cx + c.ancho > 0f) {
                val t = f.tarjetas[i]
                if (pintaTarjeta(l, f, t, cx, top, luz, ahora)) sigue = true
                if (r == fila && i == columnas[r] && conFoco) {
                    Marca.foco(l, cx, top, c.ancho, c.altoFoto, if (c == Fila.Clase.SEGUIR) 10f else 9f)
                }
            }
            i++
        }
        return sigue
    }

    private fun pintaTarjeta(l: Canvas, f: Fila, t: Tarjeta, cx: Float, top: Float, luz: Float, ahora: Long): Boolean {
        val c = f.clase
        val seguir = c == Fila.Clase.SEGUIR
        val clave = if (seguir) t.claveTarjeta() else t.foto
        val b: Bitmap? = Fotos.lista(clave)?.takeIf { !it.isRecycled }
        var parte = 1f
        val desde = llegadas[clave]
        if (b != null && desde != null) {
            parte = min(1f, (ahora - desde) / 170f)
            if (parte >= 1f) llegadas.remove(clave)
        }
        caja.set(cx, top, cx + c.ancho, top + c.altoFoto)
        if (b == null || parte < 1f) {
            tintaCaja.alpha = (255 * luz).toInt()
            l.drawRoundRect(caja, 9f, 9f, tintaCaja)
            if (b == null && (t.buscada || !seguir)) pintaNombre(l, t, cx, top, c, luz)
        }
        if (b != null) {
            tintaFoto.alpha = (255 * luz * parte).toInt()
            l.drawBitmap(b, null, caja, tintaFoto)
        }
        if (seguir) Marca.avance(l, cx, top + c.altoFoto + 28f, c.ancho, t.avance())
        else if (t.puesto > 0) {
            val w = Marca.anchoNumero(t.puesto, 36f, 3.8f)
            val pie = t.pie.orEmpty()
            val dice = if (pie.isEmpty()) 0f else letraPie.measureText(pie) + 16f
            val x0 = cx + (c.ancho - w - dice) / 2f
            Marca.numero(l, t.puesto, x0, top + c.altoFoto + 18f, 36f, 3.8f)
            if (dice > 0f) {
                letraPie.color = Marca.TENUE
                letraPie.alpha = (255 * luz).toInt()
                l.drawText(pie, x0 + w + 16f, top + c.altoFoto + 16f + Marca.base(40f, 30f), letraPie)
            }
        } else t.pie?.takeIf { it.isNotEmpty() }?.let { pie ->
            letraPie.color = if (reciente(pie)) Marca.TINTA else Marca.TENUE
            letraPie.alpha = (255 * luz).toInt()
            val s = pies.getOrPut(pie) { Marca.unRenglon(pie, letraPie, c.paso - 8f) }
            l.drawText(s, cx + 2f, top + c.altoFoto + 16f + Marca.base(40f, 30f), letraPie)
        }
        return b != null && parte < 1f
    }

    private fun pintaNombre(l: Canvas, t: Tarjeta, cx: Float, top: Float, c: Fila.Clase, luz: Float) {
        val renglones = nombres.getOrPut(t.clave) {
            Marca.renglones(t.obra?.titulo ?: t.nombre, letraCaja, c.ancho - 32f, if (c == Fila.Clase.SEGUIR) 2 else 5)
        }
        letraCaja.alpha = (255 * luz).toInt()
        renglones.forEachIndexed { i, s -> l.drawText(s, cx + 16f, top + 16f + i * 37f + Marca.base(37f, 30f), letraCaja) }
    }

    companion object {
        const val MARGEN = 22f
        private const val SUAVE = 55f

        /** Lo de esta semana va en blanco. */
        fun reciente(pie: String) = pie.startsWith("H") || pie.startsWith("Ayer") || pie.endsWith("hoy") || pie.endsWith("ayer")
    }
}
