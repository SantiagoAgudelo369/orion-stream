package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.PathParser
import com.lagradost.cloudstream3.R
import kotlin.math.max
import kotlin.math.min

/**
 * Letra, colores y trazos de Orión Stream.
 *
 * Todo sale del logotipo: una línea fina que se corta antes de tocar la estrella. Las medidas de las
 * pantallas están en un lienzo de 1920 x 1080; cada vista lo escala al ancho real del televisor.
 */
internal object Marca {
    const val ANCHO = 1920f
    const val ALTO = 1080f

    val TINTA = 0xFFF4F4F2.toInt()
    val RESENA = 0xFFDEDED9.toInt()
    val DATO = 0xFFCFCFCA.toInt()
    val SUAVE = 0xFFA9A9A4.toInt()
    val TENUE = 0xFFA3A39E.toInt()
    val LINEA = 0xFF6F6F6A.toInt()
    val CAJA = 0xFF1B1B1A.toInt()
    val APAGADO = 0xFF3A3A38.toInt()
    val NEGRO = 0xFF000000.toInt()

    private val letras = HashMap<Int, Typeface>()

    fun letra(c: Context, peso: Int): Typeface = synchronized(letras) {
        letras.getOrPut(peso) {
            val id = when (peso) {
                400 -> R.font.redhattext_400
                500 -> R.font.redhattext_500
                600 -> R.font.redhattext_600
                else -> R.font.redhattext_650
            }
            ResourcesCompat.getFont(c.applicationContext, id) ?: Typeface.DEFAULT
        }
    }

    fun pluma(c: Context, peso: Int, cuerpo: Float, color: Int = TINTA): TextPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            typeface = letra(c, peso)
            textSize = cuerpo
            this.color = color
        }

    /** Línea base de un renglón de [alto] px que empieza en 0, con la misma cuenta de la maqueta. */
    fun base(alto: Float, cuerpo: Float): Float = alto / 2f + cuerpo * 0.3565f

    fun trazo(grueso: Float, color: Int = TINTA) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = grueso
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }

    fun relleno(color: Int = TINTA) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        this.color = color
    }

    private fun camino(datos: String): Path = PathParser.createPathFromPathData(datos)

    // ── Símbolo ────────────────────────────────────────────────────────────────────────────────
    private val simboloLineas by lazy {
        camino(
            "M1.7,4.3L24.1,62.5M24.5,68.7L13.8,117M16.2,119.5L66.2,110.6M68.6,105.7L41.9,56.9" +
                "M41.2,51.4L51.6,11M49,7L4.6,0.7"
        )
    }
    private val simboloPuntos = floatArrayOf(
        0f, 0f, 5.4f, 25.3f, 65.6f, 4f, 13.1f, 120f, 4f, 70.8f, 109.8f, 5.4f,
        40.5f, 54.3f, 3.8f, 52.5f, 7.5f, 4.4f, 33.1f, 60.7f, 4.4f
    )
    private val lapizSimbolo = trazo(5f)
    private val tintaSimbolo = relleno()

    /** El símbolo dentro de una caja de [ancho] x [alto]. */
    fun simbolo(l: Canvas, x: Float, y: Float, ancho: Float, alto: Float) {
        val k = min(ancho / 85f, alto / 134f)
        l.save()
        l.translate(x + (ancho - 85f * k) / 2f, y + (alto - 134f * k) / 2f)
        l.scale(k, k)
        l.translate(7f, 7f)
        l.drawPath(simboloLineas, lapizSimbolo)
        var i = 0
        while (i < simboloPuntos.size) {
            l.drawCircle(simboloPuntos[i], simboloPuntos[i + 1], simboloPuntos[i + 2], tintaSimbolo)
            i += 3
        }
        l.restore()
    }

    private val simboloTramos = floatArrayOf(
        1.7f, 4.3f, 24.1f, 62.5f, 24.5f, 68.7f, 13.8f, 117f, 16.2f, 119.5f, 66.2f, 110.6f,
        68.6f, 105.7f, 41.9f, 56.9f, 41.2f, 51.4f, 51.6f, 11f, 49f, 7f, 4.6f, 0.7f
    )

    /** El símbolo a medio prender: seis líneas, y solo las primeras [cuantas] encendidas. */
    fun simboloAMedias(l: Canvas, x: Float, y: Float, alto: Float, cuantas: Int) {
        val k = alto / 134f
        l.save()
        l.translate(x, y)
        l.scale(k, k)
        l.translate(7f, 7f)
        lapizSimbolo.strokeWidth = 2.2f
        for (i in 0 until 6) {
            lapizSimbolo.color = if (i < cuantas) TINTA else APAGADO
            l.drawLine(simboloTramos[i * 4], simboloTramos[i * 4 + 1], simboloTramos[i * 4 + 2], simboloTramos[i * 4 + 3], lapizSimbolo)
        }
        lapizSimbolo.strokeWidth = 5f
        lapizSimbolo.color = TINTA
        for (i in 0 until 7) {
            tintaSimbolo.color = if (i <= cuantas) TINTA else LINEA
            l.drawCircle(simboloPuntos[i * 3], simboloPuntos[i * 3 + 1], simboloPuntos[i * 3 + 2] * 0.62f, tintaSimbolo)
        }
        tintaSimbolo.color = TINTA
        l.restore()
    }

    // ── Logotipo ORIÓN en una sola línea ───────────────────────────────────────────────────────
    private val nombreLineas by lazy {
        camino(
            "M-198.89,4.30L-176.47,62.54M-176.01,68.74L-186.75,116.95M-184.35,119.46L-134.32,110.64" +
                "M-131.96,105.74L-158.64,56.85M-159.32,51.40L-148.97,10.97M-151.59,7.04L-195.99,0.65" +
                "M-2.50,29.46L-2.50,91.86M5.26,29.46H8.11A16.54,16.54 0 0 1 8.11,62.53H5.26" +
                "M13.48,69.33L25.77,91.86M51.98,29.46L51.98,91.86M166.50,29.46L166.50,91.86" +
                "M200.55,29.46L200.55,91.86M172.25,40.00L194.79,81.31"
        ).apply {
            addCircle(-59.75f, 60.66f, 31.57f, Path.Direction.CW)
            addCircle(109.24f, 60.66f, 31.57f, Path.Direction.CW)
        }
    }
    private val nombrePuntos = floatArrayOf(
        -200.55f, 0f, 4.6f, -175.3f, 65.57f, 3.25f, -187.43f, 120f, 3.13f, -129.73f, 109.84f, 4.66f,
        -160.06f, 54.26f, 2.95f, -148.09f, 7.54f, 3.54f, -167.43f, 60.66f, 3.54f,
        100.23f, 21.34f, 3.64f, 109.53f, 15.53f, 3.97f, 118.24f, 7.98f, 3.31f
    )
    private val lapizNombre = trazo(4.08f)

    fun nombre(l: Canvas, x: Float, y: Float, alto: Float) {
        val k = alto / 134f
        l.save()
        l.translate(x, y)
        l.scale(k, k)
        l.translate(207f, 7f)
        l.drawPath(nombreLineas, lapizNombre)
        var i = 0
        while (i < nombrePuntos.size) {
            l.drawCircle(nombrePuntos[i], nombrePuntos[i + 1], nombrePuntos[i + 2], tintaSimbolo)
            i += 3
        }
        l.restore()
    }

    // ── Números del Top 10, con el mismo trazo ─────────────────────────────────────────────────
    private val anchos = floatArrayOf(100f, 27f, 58f, 55f, 62f, 59f, 62f, 54f, 54f, 62f)
    private val cifras by lazy {
        arrayOf(
            "M50,0A50,50 0 1 1 49.9,0",
            "M25,0V100M16,9L2,25",
            "M2.9,34A27,27 0 1 1 51.1,42.5L7,94M16,100H57",
            "M6.9,13A22,22 0 1 1 26,46M36.2,47.6A27,27 0 1 1 2.5,84.4",
            "M44,0V63M44,81V100M36,8L3,62M2,72H62",
            "M15,0H54M9,9L6.5,37M4,47.4A32,32 0 1 1 0.3,84",
            "M42,0L18,33.5M31,38A31,31 0 1 1 30.9,38",
            "M0,0H44M51.5,9L15,100",
            "M27,0A20.5,20.5 0 1 1 26.9,0M27,48.5A25.8,25.8 0 1 1 26.9,48.5",
            "M20,100L44,66.5M31,0A31,31 0 1 1 30.9,0"
        ).map { camino(it) }
    }
    private val lapizCifra = trazo(1f)

    private fun digitos(n: Int) = n.toString().map { it - '0' }

    fun anchoNumero(n: Int, alto: Float, grueso: Float): Float {
        val e = grueso * 100f / alto
        val d = digitos(n)
        return (d.sumOf { anchos[it].toDouble() }.toFloat() + 30f * (d.size - 1) + e) * alto / (100f + e)
    }

    fun numero(l: Canvas, n: Int, x: Float, y: Float, alto: Float, grueso: Float, color: Int = TINTA) {
        val e = grueso * 100f / alto
        val k = alto / (100f + e)
        lapizCifra.strokeWidth = e
        lapizCifra.color = color
        l.save()
        l.translate(x, y)
        l.scale(k, k)
        l.translate(e / 2f, e / 2f)
        digitos(n).forEach {
            l.drawPath(cifras[it], lapizCifra)
            l.translate(anchos[it] + 30f, 0f)
        }
        l.restore()
    }

    // ── Avance: la línea del logo, que se corta antes de la estrella ───────────────────────────
    private val lapizAvance = trazo(4f)
    private val tintaAvance = relleno()

    fun avance(l: Canvas, x: Float, y: Float, ancho: Float, parte: Float, grueso: Float = 4f, radio: Float = 8f) {
        val p = max(radio, min(ancho - radio, ancho * parte.coerceIn(0f, 1f)))
        val corte = radio + 9f
        lapizAvance.strokeWidth = grueso
        if (p - corte > grueso) {
            lapizAvance.color = TINTA
            l.drawLine(x + grueso / 2f, y, x + p - corte, y, lapizAvance)
        }
        l.drawCircle(x + p, y, radio, tintaAvance)
        if (p + corte < ancho - grueso) {
            lapizAvance.color = LINEA
            l.drawLine(x + p + corte, y, x + ancho - grueso / 2f, y, lapizAvance)
        }
    }

    // ── Iconos del menú ────────────────────────────────────────────────────────────────────────
    enum class Icono { INICIO, BUSCAR, EXPLORAR, ULTIMO, LISTA, DESCARGAS, AJUSTES }

    private class Dibujo(val lineas: Path, val puntos: FloatArray = floatArrayOf())

    private val dibujos by lazy {
        mapOf(
            Icono.INICIO to Dibujo(camino("M3,11.2L11,4.4M13,4.4L21,11.2M5.6,13V20H18.4V13")),
            Icono.BUSCAR to Dibujo(camino("M17.4,17.4L21,21").apply {
                addCircle(10.4f, 10.4f, 6.9f, Path.Direction.CW)
            }),
            Icono.EXPLORAR to Dibujo(Path().apply {
                addCircle(6.8f, 6.8f, 3.3f, Path.Direction.CW)
                addCircle(17.2f, 6.8f, 3.3f, Path.Direction.CW)
                addCircle(6.8f, 17.2f, 3.3f, Path.Direction.CW)
                addCircle(17.2f, 17.2f, 3.3f, Path.Direction.CW)
            }),
            Icono.ULTIMO to Dibujo(
                camino("M3,20L8.4,14.2M12.6,10.6L17.2,6.4M14,20H21"),
                floatArrayOf(10.4f, 12.4f, 2.175f, 19.4f, 4.6f, 2.575f)
            ),
            Icono.LISTA to Dibujo(camino("M6,3.6H18V20.2L13,16.2M11,16.2L6,20.2V3.6")),
            Icono.DESCARGAS to Dibujo(camino("M12,3.4V14.6M7,10.6L11,14.6M13,14.6L17,10.6M4,20.2H20")),
            Icono.AJUSTES to Dibujo(camino("M3,7.4H11.4M18.6,7.4H21M3,16.6H5.4M12.6,16.6H21").apply {
                addCircle(15f, 7.4f, 2.2f, Path.Direction.CW)
                addCircle(9f, 16.6f, 2.2f, Path.Direction.CW)
            })
        )
    }
    private val lapizIcono = trazo(1.75f)
    private val tintaIcono = relleno()

    fun icono(l: Canvas, cual: Icono, x: Float, y: Float, lado: Float, color: Int = TINTA) {
        val d = dibujos.getValue(cual)
        val k = lado / 24f
        lapizIcono.color = color
        tintaIcono.color = color
        l.save()
        l.translate(x, y)
        l.scale(k, k)
        l.drawPath(d.lineas, lapizIcono)
        var i = 0
        while (i < d.puntos.size) {
            l.drawCircle(d.puntos[i], d.puntos[i + 1], d.puntos[i + 2], tintaIcono)
            i += 3
        }
        l.restore()
    }

    // ── Foco: contorno blanco separado, sin agrandar nada ──────────────────────────────────────
    private val lapizFoco = trazo(6f)
    private val cajaFoco = RectF()

    fun foco(l: Canvas, x: Float, y: Float, ancho: Float, alto: Float, radio: Float) {
        val s = 8f
        cajaFoco.set(x - s, y - s, x + ancho + s, y + alto + s)
        l.drawRoundRect(cajaFoco, radio + s, radio + s, lapizFoco)
    }

    // ── Texto ──────────────────────────────────────────────────────────────────────────────────

    /** Parte [t] en renglones de máximo [ancho]; si no cabe en [maximo], corta en palabra completa y pone «…». */
    fun renglones(t: String, p: Paint, ancho: Float, maximo: Int): List<String> {
        val palabras = t.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.map { unRenglon(it, p, ancho) }
        if (palabras.isEmpty()) return emptyList()
        val espacio = p.measureText(" ")
        val salida = ArrayList<String>(maximo)
        val renglon = ArrayList<String>()
        var usado = 0f
        for ((i, w) in palabras.withIndex()) {
            val mide = p.measureText(w)
            val con = if (renglon.isEmpty()) mide else usado + espacio + mide
            if (con <= ancho || renglon.isEmpty()) {
                renglon.add(w)
                usado = con
                continue
            }
            if (salida.size == maximo - 1) {
                salida.add(recorta(renglon, p, ancho))
                return salida
            }
            salida.add(renglon.joinToString(" "))
            renglon.clear()
            renglon.add(w)
            usado = mide
            if (i == palabras.lastIndex) break
        }
        if (renglon.isNotEmpty()) salida.add(renglon.joinToString(" "))
        return salida
    }

    private fun recorta(renglon: MutableList<String>, p: Paint, ancho: Float): String {
        while (true) {
            val s = renglon.joinToString(" ").trimEnd(',', ';', ':', '.', ' ', '…') + "…"
            if (renglon.size <= 1 || p.measureText(s) <= ancho) return s
            renglon.removeAt(renglon.lastIndex)
        }
    }

    /** Un solo renglón con «…» si no cabe. */
    fun unRenglon(t: String, p: Paint, ancho: Float): String {
        if (p.measureText(t) <= ancho) return t
        val puntos = p.measureText("…")
        val n = p.breakText(t, true, ancho - puntos, null)
        return t.take(n).trimEnd(' ', ',', '.', ':', '-') + "…"
    }

    /** Renglones de largo parejo (un título de dos líneas no deja una palabra sola abajo). */
    fun parejos(t: String, p: Paint, ancho: Float, maximo: Int): List<String> {
        val base = renglones(t, p, ancho, maximo)
        if (base.size < 2) return base
        var a = ancho * 0.4f
        var b = ancho
        repeat(6) {
            val m = (a + b) / 2f
            val r = renglones(t, p, m, maximo + 1)
            if (r.size <= base.size && r.all { p.measureText(it) <= m + 0.5f }) b = m else a = m
        }
        return renglones(t, p, b, maximo).takeIf { it.size == base.size } ?: base
    }
}
