package com.lagradost.cloudstream3.orion

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.view.Window
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Lo que se cuenta de un título. Los textos llevan su encabezado; el primero puede ir sin él. */
internal class Relato(
    val titulo: String,
    val meta: List<String>,
    val textos: List<Pair<String, String>>,
    val lema: String = "",
    val datos: List<Pair<String, String>> = emptyList(),
    val filas: List<Fila> = emptyList(),
    /** Todavía falta por llegar el reparto y lo demás. */
    val falta: Boolean = false,
) {
    class Fila(val titulo: String, val cosas: List<Cosa>)

    /** Una persona o una carátula. */
    class Cosa(val nombre: String, val dato: String, val foto: Fotos.Encargo?, val hace: (() -> Unit)?)
}

/**
 * Todo lo que se sabe de un título: la reseña completa, quién la hizo, quién actúa, la saga y otras parecidas.
 * Se abre igual desde la ficha y encima de la película.
 */
internal class Informacion(
    private val a: Activity,
    private val obra: Obra?,
    private val pagina: LoadResponse?,
    private val episodio: ResultEpisode? = null,
    /** Abrir otro título. null = desde aquí no se puede salir a otro. */
    private val abre: ((Obra) -> Unit)? = null,
    /** Lo mismo con lo que recomienda el sitio, para cuando la guía no recomienda nada. */
    private val abreCarta: ((SearchResponse) -> Unit)? = null,
    private val alCerrar: () -> Unit = {},
) {
    private val ambito = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var buscando: Job? = null
    private var hoja: Dialog? = null
    private var esta: Dialog? = null
    private var vista: InformacionView? = null
    private var quien = 0

    fun muestra(): Dialog? {
        if (a.isFinishing || a.isDestroyed) return null
        val d = Dialog(a, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val v = InformacionView(a, ::yaNo) { d.dismiss() }
        d.setContentView(v, ViewGroup.LayoutParams(-1, -1))
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setLayout(-1, -1)
            setDimAmount(0f)
        }
        vista = v
        d.setOnDismissListener {
            if (!a.isDestroyed) hoja?.dismiss()
            ambito.cancel()
            alCerrar()
        }
        val sabe = obra?.takeIf { it.id > 0 }
        v.pon(relato(obra, null, sabe != null || pagina != null))
        ambito.launch {
            // Lo que llega de un sitio a veces trae la reseña a medias: la de la guía es la completa.
            val o = Guia.detalle(sabe ?: pagina?.let { Guia.identifica(it.name, it.type, it.year) } ?: run {
                v.pon(relato(obra, null, false))
                return@launch
            })
            v.pon(relato(o, null, true))
            v.pon(relato(o, Guia.detalles(o), false))
        }
        esta = d
        d.show()
        return d
    }

    private fun relato(o: Obra?, x: Detalles?, falta: Boolean): Relato {
        val delSitio = pagina?.plot?.html()?.toString()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()
        val resena = o?.resena?.takeIf { it.isNotEmpty() } ?: delSitio
        val textos = ArrayList<Pair<String, String>>()
        val ep = episodio?.takeIf { o?.serie != false && (it.episode > 0) }
        if (ep != null) {
            val r = Episodios.renglon(ep)
            if (r.resena.isNotEmpty()) {
                val cual = (ep.season?.takeIf { it > 0 }?.let { "Temporada $it, episodio " } ?: "Episodio ") + ep.episode
                textos += (cual + Episodios.nombre(ep)?.let { ": $it" }.orEmpty()) to r.resena
            }
        }
        if (resena.isNotEmpty()) textos += (if (textos.isEmpty()) "" else "La serie") to resena
        if (textos.isEmpty()) textos += "" to "Nadie ha escrito todavía de qué trata."
        val meta = if (o != null) DatosView.meta(o, conServicio = false) else listOfNotNull(
            pagina?.duration?.takeIf { it > 0 }?.let { Frases.duracion(it) }, pagina?.year?.toString(),
            pagina?.tags?.take(3)?.let { Frases.junta(it) }?.takeIf { it.isNotEmpty() }
        )
        val filas = ArrayList<Relato.Fila>()
        val gente = x?.gente.orEmpty().map { p ->
            Relato.Cosa(p.nombre, p.papel, p.foto?.let { retrato(Fotos.url("w185", it), null) }) { enQueMasSale(p) }
        }.ifEmpty {
            pagina?.actors.orEmpty().filter { it.actor.name.isNotBlank() }.take(24).map { q ->
                Relato.Cosa(q.actor.name.trim(), Detalles.papel(q.roleString.orEmpty()), q.actor.image?.let { retrato(it, null) }, null)
            }
        }
        if (gente.isNotEmpty()) filas += Relato.Fila("Reparto", gente)
        fun caratulas(l: List<Obra>) = l.map { p ->
            Relato.Cosa(
                p.titulo, listOfNotNull(p.anio?.toString(), "Nota ${Frases.nota(p.nota)}".takeIf { p.votos > 4 && p.nota > 0 }).joinToString("   "),
                p.afiche?.let { retrato(Fotos.url("w342", it), null) }
            ) { if (p.clave != o?.clave) sal(p) }
        }
        if (x != null && x.saga.isNotEmpty()) filas += Relato.Fila("La saga, en orden", caratulas(x.saga))
        if (x != null && x.parecidas.isNotEmpty()) filas += Relato.Fila("Parecidas", caratulas(x.parecidas))
        else if (!falta && abreCarta != null) pagina?.recommendations.orEmpty().take(40).map { c ->
            Relato.Cosa(Frases.limpia(c.name).first.first(), "", c.posterUrl?.let { retrato(it, c.posterHeaders) }) {
                esta?.dismiss()
                abreCarta.invoke(c)
            }
        }.takeIf { it.isNotEmpty() }?.let { filas += Relato.Fila("Parecidas", it) }
        return Relato(
            o?.titulo ?: Frases.limpia(pagina?.name.orEmpty()).first.first(), meta, textos, x?.lema.orEmpty(), x?.datos.orEmpty(), filas, falta
        )
    }

    private fun retrato(url: String, cab: Map<String, String>?) =
        Fotos.Encargo("i:$url") { Fotos.afiche(a, url, cab, ANCHO, ALTO, 9f) }

    private fun sal(o: Obra) {
        val f = abre ?: return
        hoja?.dismiss()
        buscando?.cancel()
        esta?.dismiss()
        f(o)
    }

    private fun enQueMasSale(p: Persona) {
        if (abre == null || (quien == p.id && buscando?.isActive == true)) return
        buscando?.cancel()
        quien = p.id
        vista?.aviso = "Buscando en qué más sale ${p.nombre}…"
        buscando = ambito.launch {
            val l = Guia.deQuien(p.id).filter { it.clave != obra?.clave }
            vista?.aviso = if (l.isEmpty()) "No se pudo saber en qué más sale ${p.nombre}." else ""
            if (l.isNotEmpty()) hoja = Hoja(a, p.nombre, l.map { o ->
                Hoja.Opcion(o.titulo, listOfNotNull(o.clase.takeIf { it != "Película" }, o.anio?.toString()).joinToString(", ")) { sal(o) }
            }, nota = "En qué más sale").muestra()
        }
    }

    /** Se movió a otra parte: la lista de la persona anterior ya no se abre encima de lo que está leyendo. */
    private fun yaNo() {
        buscando?.cancel()
        quien = 0
    }

    private companion object {
        const val ANCHO = 220
        const val ALTO = 330
    }
}

/** La página. Se dibuja en el lienzo de 1920 x 1080 y se recorre con arriba y abajo. */
private class InformacionView(c: Context, private val alMoverse: () -> Unit, private val cierra: () -> Unit) : View(c) {
    /** Lo que se está haciendo con la persona escogida; va donde se lee su nombre. */
    var aviso = ""
        set(v) {
            field = v
            invalidate()
        }

    private var r = Relato("", emptyList(), emptyList())
    private val letraTitulo = Marca.pluma(c, 650, 74f).apply { letterSpacing = -0.015f }
    private val letraMeta = Marca.pluma(c, 500, 36f, Marca.DATO)
    private val letraLema = Marca.pluma(c, 500, 38f, Marca.DATO)
    private val letraCabeza = Marca.pluma(c, 600, 38f)
    private val letraTexto = Marca.pluma(c, 400, 39f, Marca.RESENA)
    private val letraQue = Marca.pluma(c, 400, 31f, Marca.SUAVE)
    private val letraDato = Marca.pluma(c, 500, 35f)
    private val letraNombre = Marca.pluma(c, 500, 31f)
    private val letraPapel = Marca.pluma(c, 400, 31f, Marca.SUAVE)
    private val letraFoco = Marca.pluma(c, 400, 38f, Marca.RESENA)
    private val hueco = Marca.relleno(Marca.CAJA)
    private val tintaFoto = Paint(Paint.FILTER_BITMAP_FLAG)
    private val velo = Paint()
    private val teclas = Teclas(c)
    private val caja = android.graphics.RectF()

    /** Un renglón ya partido: qué dice, con qué letra y a qué altura. */
    private class Linea(val t: String, val p: Paint, val x: Float, val y: Float)

    private var lineas: List<Linea> = emptyList()
    private var altoTexto = 0f
    private var topes: List<Float> = emptyList()
    private var total = 0f

    /** −1 = la reseña; de ahí en adelante, las filas de fotos. */
    private var zona = -1
    private var lugar = IntArray(0)
    private var corrido = FloatArray(0)
    private var meta = 0f
    private var y = 0f
    private var ultimo = 0L
    private val oreja: (String) -> Unit = { invalidate() }

    /** Alto real de la pantalla en el lienzo: 1080, menos donde Android deja puesta su barra. */
    private var pantalla = Marca.ALTO

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
        mideVelo()
    }

    private fun mideVelo() {
        velo.shader = LinearGradient(0f, pantalla - VELO, 0f, pantalla - 112f, 0, Marca.NEGRO, Shader.TileMode.CLAMP)
    }

    override fun onSizeChanged(w: Int, h: Int, antesW: Int, antesH: Int) {
        if (w == 0 || h == 0) return
        pantalla = h * Marca.ANCHO / w
        mideVelo()
        acomoda()
    }

    fun pon(n: Relato) {
        val antes = r.filas.getOrNull(zona)?.titulo
        r = n
        // El reparto del sitio y el de la guía no traen la misma cantidad: el foco no puede quedar por fuera.
        lugar = IntArray(n.filas.size) { i -> lugar.getOrElse(i) { 0 }.coerceIn(0, max(0, n.filas[i].cosas.lastIndex)) }
        corrido = FloatArray(n.filas.size) { corrido.getOrElse(it) { 0f } }
        if (zona >= n.filas.size || (zona >= 0 && n.filas[zona].titulo != antes)) zona = -1
        acomoda()
        pide()
        nombra()
        invalidate()
    }

    /** Reparte el texto a la izquierda y la ficha técnica a la derecha; lo que no quepe a la derecha va debajo. */
    private fun acomoda() {
        val l = ArrayList<Linea>()
        var ya = ARRIBA
        Marca.parejos(r.titulo, letraTitulo, TEXTO, 2).forEach { l += Linea(it, letraTitulo, IZQ, ya + Marca.base(82f, 74f)); ya += 82f }
        ya += 14f
        var mx = IZQ
        r.meta.forEach { s ->
            val w = letraMeta.measureText(s)
            if (mx + w <= IZQ + TEXTO) l += Linea(s, letraMeta, mx, ya + Marca.base(48f, 36f))
            mx += w + 36f
        }
        ya += 74f
        if (r.lema.isNotEmpty()) {
            Marca.renglones(r.lema, letraLema, TEXTO, 2).forEach { l += Linea(it, letraLema, IZQ, ya + Marca.base(52f, 38f)); ya += 52f }
            ya += 16f
        }
        r.textos.forEachIndexed { i, (cabeza, t) ->
            if (i > 0) ya += 30f
            if (cabeza.isNotEmpty()) Marca.renglones(cabeza, letraCabeza, TEXTO, 2).forEach {
                l += Linea(it, letraCabeza, IZQ, ya + Marca.base(56f, 38f)); ya += 56f
            }
            Marca.renglones(t, letraTexto, TEXTO, 60).forEach { l += Linea(it, letraTexto, IZQ, ya + Marca.base(56f, 39f)); ya += 56f }
        }
        var yd = ARRIBA + 12f
        var i = 0
        while (i < r.datos.size) {
            val (que, v) = r.datos[i]
            val suyas = Marca.renglones(v, letraDato, DATOS, 3)
            val alto = 42f + suyas.size * 46f + 24f
            if (yd + alto > pantalla - 120f) break
            l += Linea(que, letraQue, DERECHA, yd + Marca.base(42f, 31f))
            suyas.forEachIndexed { n, s -> l += Linea(s, letraDato, DERECHA, yd + 42f + n * 46f + Marca.base(46f, 35f)) }
            yd += alto
            i++
        }
        // Lo que no cupo a la derecha, en dos columnas debajo de la reseña.
        if (i < r.datos.size) ya += 44f
        while (i < r.datos.size) {
            var alto = 0f
            for (col in 0..1) {
                val (que, v) = r.datos.getOrNull(i) ?: break
                val x = IZQ + col * (TEXTO / 2f + 20f)
                val suyas = Marca.renglones(v, letraDato, TEXTO / 2f - 20f, 2)
                l += Linea(que, letraQue, x, ya + Marca.base(42f, 31f))
                suyas.forEachIndexed { n, s -> l += Linea(s, letraDato, x, ya + 42f + n * 46f + Marca.base(46f, 35f)) }
                alto = max(alto, 42f + suyas.size * 46f + 24f)
                i++
            }
            ya += alto
        }
        lineas = l
        altoTexto = max(ya, yd) + 50f
        var t = max(altoTexto, pantalla - ASOMA)
        topes = r.filas.map { t.also { _ -> t += FILA } }
        // Sin fotos debajo, el último renglón tiene que quedar por encima de las teclas.
        total = if (r.filas.isEmpty()) altoTexto + 150f else t + 30f
        meta = meta.coerceIn(0f, tope())
        if (zona >= 0) meta = centro(zona)
    }

    private fun tope() = max(0f, total - pantalla)
    private fun centro(z: Int) = (topes[z] - (pantalla - FILA) / 2f).coerceIn(0f, tope())

    /** Las fotos de la fila que se mira y de la que sigue. */
    private fun pide() {
        val l = ArrayList<Fotos.Encargo>()
        for (z in listOf(max(0, zona), max(0, zona) + 1)) {
            val f = r.filas.getOrNull(z) ?: continue
            val desde = max(0, lugar[z] - 7)
            f.cosas.subList(desde, min(f.cosas.size, lugar[z] + 9)).sortedBy { abs(f.cosas.indexOf(it) - lugar[z]) }.mapNotNullTo(l) { it.foto }
        }
        if (isAttachedToWindow) Fotos.quiere(this, l)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Fotos.oye(oreja)
        pide()
        requestFocus()
    }

    override fun onDetachedFromWindow() {
        Fotos.calla(oreja)
        Fotos.suelta(this)
        super.onDetachedFromWindow()
    }

    private fun nombra() {
        contentDescription = r.filas.getOrNull(zona)?.cosas?.getOrNull(lugar[zona])?.let { "${it.nombre}, ${it.dato}" }
            ?: (r.titulo + ". " + r.textos.joinToString(" ") { it.second })
    }

    private fun va(z: Int, hasta: Float): Boolean {
        val movio = z != zona || abs(hasta - meta) > 1f
        zona = z
        meta = hasta
        if (movio) {
            playSoundEffect(SoundEffectConstants.NAVIGATION_DOWN)
            pide()
            nombra()
            invalidate()
        }
        return true
    }

    override fun onKeyDown(codigo: Int, e: KeyEvent): Boolean {
        val finTexto = if (r.filas.isEmpty()) tope() else max(0f, altoTexto - pantalla + 90f)
        if (codigo in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT && aviso.isNotEmpty()) {
            aviso = ""
            alMoverse()
        }
        when (codigo) {
            KeyEvent.KEYCODE_DPAD_DOWN -> return when {
                // Si lo que falta por leer es un par de renglones, se alcanzan a ver encima del reparto.
                zona < 0 && meta < finTexto - if (r.filas.isEmpty()) 1f else 170f -> va(-1, min(finTexto, meta + PASO))
                zona < r.filas.lastIndex -> va(zona + 1, centro(zona + 1))
                else -> true
            }

            KeyEvent.KEYCODE_DPAD_UP -> return when {
                zona > 0 -> va(zona - 1, centro(zona - 1))
                zona == 0 -> va(-1, finTexto)
                else -> va(-1, max(0f, meta - PASO))
            }

            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val f = r.filas.getOrNull(zona) ?: return true
                val n = (lugar[zona] + if (codigo == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1).coerceIn(0, f.cosas.lastIndex)
                if (n != lugar[zona]) {
                    lugar[zona] = n
                    playSoundEffect(SoundEffectConstants.NAVIGATION_RIGHT)
                    pide()
                    nombra()
                    invalidate()
                }
                return true
            }

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) e.startTracking()
                return true
            }
        }
        return super.onKeyDown(codigo, e)
    }

    override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean {
        val ok = codigo == KeyEvent.KEYCODE_DPAD_CENTER || codigo == KeyEvent.KEYCODE_ENTER || codigo == KeyEvent.KEYCODE_NUMPAD_ENTER
        if (!ok) return super.onKeyUp(codigo, e)
        // La tecla que abrió esta página se hundió en la de antes: esa no cuenta.
        if (e.isTracking && !e.isCanceled) {
            playSoundEffect(SoundEffectConstants.CLICK)
            if (zona < 0) cierra() else r.filas[zona].cosas.getOrNull(lugar[zona])?.hace?.invoke()
        }
        return true
    }

    override fun onDraw(l: Canvas) {
        val k = width / Marca.ANCHO
        if (k <= 0f) return
        l.scale(k, k)
        l.drawColor(Marca.NEGRO)
        val ahora = SystemClock.uptimeMillis()
        val dt = if (ultimo == 0L || ahora - ultimo > 120) 16f else (ahora - ultimo).toFloat()
        ultimo = ahora
        val parte = 1f - exp(-dt / 70f)
        y += (meta - y) * parte
        var sigue = abs(meta - y) >= .6f
        if (!sigue) y = meta

        val n = l.save()
        l.translate(0f, -y)
        for (q in lineas) if (q.y > y - 20f && q.y < y + pantalla + 80f) l.drawText(q.t, q.x, q.y, q.p)
        r.filas.forEachIndexed { z, f ->
            val top = topes[z]
            if (top - y < pantalla && top + FILA - y > 0f && pintaFila(l, f, z, top, parte)) sigue = true
        }
        l.restoreToCount(n)

        if (zona < 0) {
            l.drawRect(0f, pantalla - VELO, Marca.ANCHO, pantalla, velo)
            teclas.pinta(l, IZQ, pantalla - 62f, listOfNotNull(
                when {
                    r.filas.isNotEmpty() -> Tecla(Tecla.Cual.ABAJO, Frases.junta(r.filas.map { it.titulo.substringBefore(',').lowercase().removePrefix("la ") }))
                    meta < tope() - 1f -> Tecla(Tecla.Cual.ABAJO, "Seguir leyendo")
                    else -> null
                },
                Tecla(Tecla.Cual.ATRAS, "Cerrar"),
            ))
            if (r.falta && r.filas.isEmpty()) l.drawText("Trayendo el reparto…", DERECHA, pantalla - 50f, letraQue)
        }
        if (sigue) postInvalidateOnAnimation() else ultimo = 0L
    }

    private fun pintaFila(l: Canvas, f: Relato.Fila, z: Int, top: Float, parte: Float): Boolean {
        val aqui = zona == z
        l.drawText(f.titulo, IZQ, top + Marca.base(56f, 38f), letraCabeza)
        if (aqui) f.cosas.getOrNull(lugar[z])?.let { c ->
            // Debajo de la foto el nombre puede quedar cortado: el de la escogida se lee completo aquí.
            val x = IZQ + letraCabeza.measureText(f.titulo) + 40f
            val dice = if (f.titulo != "Reparto") listOf(c.nombre, c.dato).filter { it.isNotEmpty() }.joinToString("   ")
            else if (c.dato.isEmpty()) c.nombre else "${c.nombre} es ${c.dato}".takeIf { c.dato != "En persona" } ?: "${c.nombre}, en persona"
            l.drawText(Marca.unRenglon(aviso.ifEmpty { dice }, letraFoco, Marca.ANCHO - 120f - x), x, top + Marca.base(56f, 38f), letraFoco)
        }
        val caben = ((Marca.ANCHO - IZQ - 40f) / PIEZA).toInt()
        val quiere = (lugar[z] - caben / 2).coerceIn(0, max(0, f.cosas.size - caben)) * PIEZA
        corrido[z] += (quiere - corrido[z]) * parte
        val sigue = abs(quiere - corrido[z]) >= .6f
        if (!sigue) corrido[z] = quiere
        val ty = top + 76f
        f.cosas.forEachIndexed { i, c ->
            val x = IZQ + i * PIEZA - corrido[z]
            if (x > Marca.ANCHO || x + FOTO < 0f) return@forEachIndexed
            caja.set(x, ty, x + FOTO, ty + FOTO * 1.5f)
            val b = c.foto?.let { Fotos.lista(it.clave) }?.takeIf { !it.isRecycled }
            if (b != null) l.drawBitmap(b, null, caja, tintaFoto) else {
                l.drawRoundRect(caja, 9f, 9f, hueco)
                // Sin foto quedan las iniciales, que ayudan más que un muñeco gris.
                val s = c.nombre.split(' ').filter { it.isNotEmpty() }.let { p -> listOfNotNull(p.firstOrNull(), p.drop(1).lastOrNull()) }
                    .joinToString("") { it.take(1).uppercase() }
                l.drawText(s, x + (FOTO - letraTitulo.measureText(s)) / 2f, ty + FOTO * .75f + 26f, letraTitulo)
            }
            if (aqui && i == lugar[z]) Marca.foco(l, x, ty, FOTO, FOTO * 1.5f, 9f)
            val yt = ty + FOTO * 1.5f + 18f
            l.drawText(Marca.unRenglon(c.nombre, letraNombre, FOTO), x, yt + Marca.base(40f, 31f), letraNombre)
            if (c.dato.isNotEmpty()) l.drawText(Marca.unRenglon(c.dato, letraPapel, FOTO), x, yt + 40f + Marca.base(40f, 31f), letraPapel)
        }
        return sigue
    }

    override fun hasOverlappingRendering() = false

    private companion object {
        const val IZQ = 120f
        const val TEXTO = 1080f
        const val DERECHA = 1300f
        const val DATOS = 510f
        const val ARRIBA = 84f
        const val PASO = 280f
        const val VELO = 230f
        const val FOTO = 220f
        const val PIEZA = 254f
        const val FILA = 76f + 330f + 18f + 80f + 60f

        /** Cuánto se alcanza a ver de la primera fila cuando la reseña es corta. */
        const val ASOMA = 150f
    }
}
