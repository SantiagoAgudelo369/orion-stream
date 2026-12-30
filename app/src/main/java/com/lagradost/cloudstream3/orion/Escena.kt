package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.max
import kotlin.math.min

/** La foto grande. Cambia de una a otra sin pasar por un parpadeo negro. */
internal class FondoView(c: Context) : Lienzo(c) {
    private var ahora: Bitmap? = null
    private var antes: Bitmap? = null
    private var desde = 0L
    private val tinta = Paint(Paint.FILTER_BITMAP_FLAG)
    private val caja = RectF()

    val hay get() = ahora != null

    fun muestra(b: Bitmap?) {
        if (b === ahora) return
        antes = ahora
        ahora = b
        desde = SystemClock.uptimeMillis()
        invalidate()
    }

    override fun pinta(l: Canvas) {
        val t = min(1f, (SystemClock.uptimeMillis() - desde) / CAMBIO)
        caja.set(0f, 0f, ancho, alto)
        val nueva = ahora
        val vieja = antes
        if (vieja != null && t < 1f) {
            tinta.alpha = if (nueva == null) (255 * (1f - t)).toInt() else 255
            l.drawBitmap(vieja, null, caja, tinta)
        }
        if (nueva != null) {
            tinta.alpha = (255 * t).toInt()
            l.drawBitmap(nueva, null, caja, tinta)
        }
        if (t < 1f) postInvalidateOnAnimation() else antes = null
    }

    override fun hasOverlappingRendering() = false

    private companion object {
        const val CAMBIO = 260f
    }
}

/** Lo que se dice de un título al lado izquierdo. */
internal class Contenido(
    val clave: String,
    val titulo: String,
    val puesto: Int,
    val meta: List<String>,
    val resena: String,
    /** Clave de la imagen del logotipo; null si el nombre va escrito. */
    val logo: String?,
    /** Quién la dirige y quién actúa (solo en la ficha). Lo que va en negrita se marca con *. */
    val gente: List<Pair<String, Boolean>> = emptyList(),
)

internal class DatosView(c: Context) : Lienzo(c) {
    private val letraTitulo = Marca.pluma(c, 650, 82f).apply { letterSpacing = -0.018f }
    private val letraMeta = Marca.pluma(c, 500, 36f)
    private val letraResena = Marca.pluma(c, 400, 36f, Marca.RESENA)
    private val letraGente = Marca.pluma(c, 400, 32f, Marca.SUAVE)
    private val letraGenteFuerte = Marca.pluma(c, 500, 32f, 0xFFD9D9D4.toInt())
    private val tintaLogo = Paint(Paint.FILTER_BITMAP_FLAG)
    private val caja = RectF()

    private var actual: Contenido? = null
    private var titulo: List<String> = emptyList()
    private var resena: List<String> = emptyList()
    private var desde = 0L
    private var logoDesde = 0L
    private var logoVisto: Bitmap? = null

    private fun anchoPuesto(n: Int) = if (n > 0) Marca.anchoNumero(n, ALTO_NUMERO, 7.5f) + 52f else 0f

    fun muestra(n: Contenido?) {
        val v = actual
        if (n != null && v != null && n.clave == v.clave && n.titulo == v.titulo && n.puesto == v.puesto &&
            n.meta == v.meta && n.resena == v.resena && n.logo == v.logo && n.gente == v.gente
        ) return
        val otro = n?.clave != v?.clave || n?.logo != v?.logo
        actual = n
        if (n == null) {
            titulo = emptyList()
            resena = emptyList()
        } else {
            titulo = Marca.parejos(n.titulo, letraTitulo, min(700f, 900f - anchoPuesto(n.puesto)), 2)
            // En la ficha cabe un renglón más: con él muchas reseñas se leen completas sin abrir nada.
            resena = Marca.renglones(n.resena, letraResena, 930f, if (n.clave == "ficha") 4 else 3)
        }
        if (otro) {
            desde = SystemClock.uptimeMillis()
            logoVisto = n?.logo?.let { Fotos.lista(it) }
            logoDesde = if (logoVisto != null) 0L else desde
        }
        invalidate()
    }

    /** Llegó una imagen: si es el logotipo que se espera, entra sin salto. */
    fun llego(clave: String) {
        if (clave != actual?.logo) return
        if (logoVisto == null) {
            logoVisto = Fotos.lista(clave)
            logoDesde = SystemClock.uptimeMillis()
        }
        invalidate()
    }

    override fun pinta(l: Canvas) {
        val c = actual ?: return
        val ahora = SystemClock.uptimeMillis()
        var x = 0f
        if (c.puesto > 0) {
            Marca.numero(l, c.puesto, 0f, BASE_TITULO - ALTO_NUMERO, ALTO_NUMERO, 7.5f)
            x = anchoPuesto(c.puesto)
        }
        val logo = logoVisto?.takeIf { !it.isRecycled }
        if (logo != null) {
            val cabe = min(620f, 860f - x)
            val f = min(1f, cabe / logo.width)
            val w = logo.width * f
            val h = logo.height * f
            val t = if (logoDesde == 0L) 1f else min(1f, (ahora - logoDesde) / 160f)
            tintaLogo.alpha = (255 * t).toInt()
            caja.set(x, BASE_TITULO - h, x + w, BASE_TITULO)
            l.drawBitmap(logo, null, caja, tintaLogo)
            if (t < 1f) postInvalidateOnAnimation()
        } else if (c.logo == null || Fotos.fallo(c.logo) || ahora - desde > ESPERA_LOGO) {
            val y0 = BASE_TITULO - 82f * titulo.size
            titulo.forEachIndexed { i, s -> l.drawText(s, x, y0 + i * 82f + Marca.base(82f, 82f), letraTitulo) }
        } else postInvalidateDelayed(max(16L, ESPERA_LOGO - (ahora - desde)))

        var mx = 0f
        val my = 342f + Marca.base(48f, 36f)
        val mide = c.meta.sumOf { (letraMeta.measureText(it) + 36f).toDouble() }.toFloat()
        var quedan = c.meta.size
        var usado = mide
        while (quedan > 3 && usado > 1010f) usado -= letraMeta.measureText(c.meta[--quedan]) + 36f
        for (i in 0 until quedan) {
            letraMeta.color = if (i == 0) Marca.TINTA else Marca.DATO
            l.drawText(c.meta[i], mx, my, letraMeta)
            mx += letraMeta.measureText(c.meta[i]) + 36f
        }
        resena.forEachIndexed { i, s -> l.drawText(s, 0f, 402f + i * 48f + Marca.base(48f, 36f), letraResena) }

        if (c.gente.isNotEmpty() && resena.size < 4) {
            var gx = 0f
            val gy = 560f + Marca.base(44f, 32f)
            for ((s, fuerte) in c.gente) {
                val p = if (fuerte) letraGenteFuerte else letraGente
                l.drawText(s, gx, gy, p)
                gx += p.measureText(s)
            }
        }
    }

    companion object {
        const val BASE_TITULO = 320f
        const val ALTO_NUMERO = 206f
        private const val ESPERA_LOGO = 420L

        /** Lo que se dice en el renglón de datos, en el orden del diseño. */
        fun meta(o: Obra?, primero: List<String> = emptyList(), conServicio: Boolean = true): List<String> {
            val s = ArrayList<String>(primero)
            if (o == null) return s
            val nuevo = if (primero.isEmpty() && !o.soloNombre) o.novedad() else null
            if (primero.isEmpty()) {
                s += o.clase
                nuevo?.let { s += it }
                if (o.minutos > 0) s += Frases.duracion(o.minutos)
                else if (o.temporadas == 1 && o.episodios > 1) s += "${o.episodios} episodios"
                else if (o.temporadas > 0) s += Frases.temporadas(o.temporadas)
            }
            if (nuevo == null) o.anio?.let { s += it.toString() }
            val nota = if (o.votos > 4 && o.nota > 0) "Nota " + Frases.nota(o.nota) else null
            // En lo nuevo pesa más si es buena que el género.
            if (nuevo != null) nota?.let { s += it }
            Frases.junta(o.temas).takeIf { it.isNotEmpty() }?.let { s += it }
            if (nuevo == null) nota?.let { s += it }
            if (conServicio && primero.isEmpty()) o.servicio?.let { s += it }
            return s
        }
    }
}
