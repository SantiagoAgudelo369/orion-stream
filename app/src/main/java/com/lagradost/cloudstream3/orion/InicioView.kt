package com.lagradost.cloudstream3.orion

import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.SoundEffectConstants
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Inicio: la película llena el televisor y las filas van abajo.
 *
 * Es una sola pieza que recibe el control remoto. Mover el foco no crea vistas ni vuelve a medir
 * nada: cambia un número y desliza imágenes que ya están listas.
 */
internal class InicioView @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : Escenario(c, a) {
    interface Manos {
        fun abre(fila: Fila, t: Tarjeta)
        fun opciones(fila: Fila, t: Tarjeta)
        fun menu()
        fun masDe(nombre: String)
        fun reintenta()
    }

    var manos: Manos? = null
    private var modelo: InicioModelo? = null

    private val fondo = pon(FondoView(c), 300f, 0f, 1620f, 911f)
    private val datos = pon(DatosView(c), 172f, 0f, 1040f, 640f)
    private val filas = pon(FilasView(c), 150f, 572f, 1770f, 508f)

    private var hay: List<Fila> = emptyList()
    private var f = 0
    private var cols = IntArray(0)
    private var tecla = 0L
    private var fondoAhora: String? = null
    private val oreja: (String) -> Unit = { llego(it) }
    private val avisa: (Tarjeta) -> Unit = { cambio(it) }

    // ── Conexión ───────────────────────────────────────────────────────────────────────────────
    fun conecta(m: InicioModelo) {
        modelo = m
        Internet.mira(context)
        m.aviso = avisa
        m.calienta()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Fotos.oye(oreja)
        if (hay.isNotEmpty()) pideFotos()
    }

    /** Mientras se estaba en otra aplicación, el equipo pudo botar las fotos. */
    override fun onWindowVisibilityChanged(v: Int) {
        super.onWindowVisibilityChanged(v)
        if (v == VISIBLE) enfocada()?.let { muestra(it) }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(asentar)
        removeCallbacks(apagar)
        removeCallbacks(vacio)
        // Con una película puesta no se sigue preparando Inicio por detrás.
        modelo?.let { if (it.aviso === avisa) it.para() }
        Fotos.calla(oreja)
        Fotos.suelta(this)
        super.onDetachedFromWindow()
    }

    fun pon(nuevas: List<Fila>) {
        val m = modelo ?: return
        val primera = hay.isEmpty()
        val antes = hay.getOrNull(f)
        val tAntes = antes?.tarjetas?.getOrNull(cols.getOrElse(f) { 0 })?.clave
        hay = nuevas
        f = if (m.tocado) nuevas.indexOfFirst { it.clave == m.fila }.coerceAtLeast(0) else 0
        cols = IntArray(nuevas.size) { i ->
            val r = nuevas[i]
            val sigue = if (r.clave == antes?.clave && tAntes != null) r.tarjetas.indexOfFirst { it.clave == tAntes } else -1
            (if (sigue >= 0) sigue else m.columnas[r.clave] ?: 0).coerceIn(0, max(0, r.tarjetas.size - 1))
        }
        removeCallbacks(vacio)
        if (nuevas.isEmpty()) {
            postDelayed(vacio, 6_000L)
            return
        }
        recuerda()
        filas.pon(nuevas, f, cols, primera)
        pideFotos()
        asienta()
    }

    private val vacio = Runnable {
        val red = Internet.hay.value
        if (hay.isEmpty()) datos.muestra(
            Contenido(
                "sin", if (red) "La guía está tardando" else "No hay conexión a internet", 0, listOf("OK para volver a intentar"),
                if (red) "" else "Lo que ya descargaste se puede ver sin internet: abre el menú con la flecha izquierda y entra a Descargas.",
                null
            )
        )
    }

    private fun recuerda() {
        val m = modelo ?: return
        val r = hay.getOrNull(f) ?: return
        m.fila = r.clave
        m.columnas[r.clave] = cols[f]
    }

    fun enfocada(): Tarjeta? = hay.getOrNull(f)?.tarjetas?.getOrNull(cols[f])

    // ── Control remoto ─────────────────────────────────────────────────────────────────────────
    private fun mueve(dx: Int, dy: Int, repite: Boolean): Boolean {
        if (hay.isEmpty()) {
            if (dx < 0 && !repite) manos?.menu()
            return true
        }
        val nf = (f + dy).coerceIn(0, hay.lastIndex)
        val nc = (cols[nf] + dx).coerceIn(0, hay[nf].tarjetas.lastIndex)
        if (nf == f && nc == cols[f]) {
            if (dx < 0 && !repite) manos?.menu()
            return true
        }
        f = nf
        cols[nf] = nc
        modelo?.tocado = true
        playSoundEffect(
            when {
                dx > 0 -> SoundEffectConstants.NAVIGATION_RIGHT
                dx < 0 -> SoundEffectConstants.NAVIGATION_LEFT
                dy > 0 -> SoundEffectConstants.NAVIGATION_DOWN
                else -> SoundEffectConstants.NAVIGATION_UP
            }
        )
        recuerda()
        filas.mueve(f, cols)
        pideFotos()
        // Con la flecha sostenida no se cambia la foto grande en cada paso, solo al soltar.
        val ahora = SystemClock.uptimeMillis()
        val seguido = ahora - tecla < 170
        tecla = ahora
        removeCallbacks(asentar)
        if (seguido) postDelayed(asentar, 130L) else asienta()
        val r = hay[f]
        if (r.deSitios != null && r.hayMas && nc >= r.tarjetas.size - 8) manos?.masDe(r.deSitios)
        return true
    }

    override fun onKeyDown(codigo: Int, e: KeyEvent): Boolean {
        val repite = e.repeatCount > 0
        return when (codigo) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> mueve(1, 0, repite)
            KeyEvent.KEYCODE_DPAD_LEFT -> mueve(-1, 0, repite)
            KeyEvent.KEYCODE_DPAD_DOWN -> mueve(0, 1, repite)
            KeyEvent.KEYCODE_DPAD_UP -> mueve(0, -1, repite)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (!repite) e.startTracking()
                true
            }

            KeyEvent.KEYCODE_MENU -> {
                opciones()
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY -> {
                abre()
                true
            }

            else -> super.onKeyDown(codigo, e)
        }
    }

    override fun onKeyLongPress(codigo: Int, e: KeyEvent): Boolean {
        if (!esOk(codigo)) return super.onKeyLongPress(codigo, e)
        opciones()
        return true
    }

    override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean {
        if (!esOk(codigo)) return super.onKeyUp(codigo, e)
        if (e.isTracking && !e.isCanceled) abre()
        return true
    }

    private fun esOk(k: Int) =
        k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER

    private fun abre() {
        if (hay.isEmpty()) {
            manos?.reintenta()
            return
        }
        playSoundEffect(SoundEffectConstants.CLICK)
        manos?.abre(hay[f], enfocada() ?: return)
    }

    private fun opciones() {
        manos?.opciones(hay.getOrNull(f) ?: return, enfocada() ?: return)
    }

    override fun performClick(): Boolean {
        super.performClick()
        abre()
        return true
    }

    override fun onFocusChanged(gana: Boolean, direccion: Int, previo: android.graphics.Rect?) {
        super.onFocusChanged(gana, direccion, previo)
        filas.foco(gana)
    }

    // ── Lo que se ve ───────────────────────────────────────────────────────────────────────────
    private val asentar = Runnable { asienta() }
    private val apagar = Runnable { fondo.muestra(null) }

    private fun asienta() {
        val r = hay.getOrNull(f) ?: return
        val t = enfocada() ?: return
        contentDescription = "${r.titulo}, ${t.obra?.titulo ?: t.nombre}"
        muestra(t)
        val vecinas = listOfNotNull(
            r.tarjetas.getOrNull(cols[f] + 1), r.tarjetas.getOrNull(cols[f] + 2),
            hay.getOrNull(f + 1)?.let { it.tarjetas.getOrNull(cols[f + 1]) },
            r.tarjetas.getOrNull(cols[f] - 1),
            hay.getOrNull(f - 1)?.let { it.tarjetas.getOrNull(cols[f - 1]) }
        )
        modelo?.atiende(t, vecinas)
    }

    private fun claveFondo(t: Tarjeta): String? = when {
        t.obra?.foto != null -> "f:${t.obra?.clave}:${t.obra?.foto}"
        t.obra != null && t.obra?.completa != true && t.obra?.soloNombre != true -> null
        t.buscada && afiche(t) != null -> "g:${t.foto}"
        else -> null
    }

    private fun muestra(t: Tarjeta) {
        datos.muestra(contenido(t))
        val k = claveFondo(t)
        fondoAhora = k
        val b = k?.let { Fotos.lista(it) }
        removeCallbacks(apagar)
        if (b != null) fondo.muestra(b) else if (fondo.hay) postDelayed(apagar, 420L)
        pideFotos()
    }

    private fun contenido(t: Tarjeta): Contenido {
        val o = t.obra
        val primero = t.retoma?.let { r -> listOfNotNull(quedan(r), capitulo(r, o)) }.orEmpty()
        val logo = when {
            o == null -> if (t.buscada) null else ESPERA
            o.soloNombre -> null
            !o.completa -> ESPERA
            else -> claveLogo(o)
        }
        val meta = if (o != null) DatosView.meta(o, primero)
        else primero + listOfNotNull(Frases.limpia(t.carta?.name.orEmpty()).second?.toString())
        return Contenido(t.clave, o?.titulo ?: t.nombre, t.puesto, meta, o?.resena.orEmpty(), logo)
    }

    private fun quedan(r: DataStoreHelper.ResumeWatchingResult): String? {
        val p = r.watchPos ?: return null
        if (p.duration <= 0) return null
        val m = ((p.duration - p.position) / 60_000f).roundToInt()
        return if (m <= 0) null else "Quedan " + Frases.duracion(m)
    }

    private fun capitulo(r: DataStoreHelper.ResumeWatchingResult, o: Obra?): String? {
        val e = r.episode ?: return null
        val s = r.season
        if (o != null && !o.soloNombre && !o.serie) return null
        // Hay sitios que guardan una película como «temporada 1, episodio 1»: sin saber qué es, no se dice.
        if ((o == null || o.soloNombre) && (s ?: 1) <= 1 && e <= 1) return null
        return if (s != null && s > 0) "Temporada $s, episodio $e" else if (e > 0) "Episodio $e" else null
    }

    /** Llegaron los datos completos de una carátula. */
    private fun cambio(t: Tarjeta) {
        if (t === enfocada()) {
            removeCallbacks(asentar)
            muestra(t)
        } else pideFotos()
        filas.invalidate()
    }

    private fun llego(clave: String) {
        filas.llego(clave)
        datos.llego(clave)
        if (clave == fondoAhora) Fotos.lista(clave)?.let {
            removeCallbacks(apagar)
            fondo.muestra(it)
        }
    }

    // ── Fotos que hacen falta ──────────────────────────────────────────────────────────────────
    private fun afiche(t: Tarjeta): Pair<String, Map<String, String>?>? =
        t.obra?.afiche?.let { Fotos.url("w342", it) to null }
            ?: t.carta?.posterUrl?.takeIf { it.isNotBlank() }?.let { it to t.carta?.posterHeaders }

    private fun encargoAfiche(t: Tarjeta): Fotos.Encargo? {
        val (url, cab) = afiche(t) ?: return null
        val c = context
        return Fotos.Encargo(t.foto) { Fotos.afiche(c, url, cab, 200, 300, 9f) }
    }

    private fun encargoTarjeta(t: Tarjeta): Fotos.Encargo? {
        val o = t.obra
        if (o == null && !t.buscada) return null
        if (o != null && (!o.completa || (o.foto2 == null && o.fondos.isNotEmpty()))) return null
        val c = context
        return Fotos.Encargo(t.claveTarjeta()) {
            Fotos.tarjeta(c, o?.foto2, t.carta?.posterUrl, t.carta?.posterHeaders, o?.logo, o?.titulo ?: t.nombre)
        }
    }

    private fun encargosGrandes(t: Tarjeta, l: MutableList<Fotos.Encargo>) {
        val c = context
        val o = t.obra
        if (o?.logo != null) l += encargoLogo(c, o)
        val k = claveFondo(t) ?: return
        if (o?.foto != null) l += Fotos.Encargo(k) { Fotos.fondo(c, Fotos.url("w1280", o.foto)) }
        else afiche(t)?.let { (url, cab) ->
            l += Fotos.Encargo(k) { Fotos.fondoDeAfiche(c, url.replace("/w342/", "/w780/"), cab) }
        }
    }

    private fun MutableList<Fotos.Encargo>.tira(r: Fila, desde: Int, hasta: Int) {
        for (i in max(0, desde)..min(r.tarjetas.lastIndex, hasta)) {
            val t = r.tarjetas[i]
            (if (r.clase == Fila.Clase.SEGUIR) encargoTarjeta(t) else encargoAfiche(t))?.let { add(it) }
        }
    }

    private fun primera(i: Int) = min(cols[i], max(0, hay[i].tarjetas.size - hay[i].clase.caben))

    private fun pideFotos() {
        if (hay.isEmpty() || !isAttachedToWindow) return
        val l = ArrayList<Fotos.Encargo>(64)
        val t = enfocada() ?: return
        encargosGrandes(t, l)
        val r = hay[f]
        l.tira(r, primera(f), primera(f) + r.clase.caben)
        hay.getOrNull(f + 1)?.let { l.tira(it, primera(f + 1), primera(f + 1) + it.clase.caben) }
        r.tarjetas.getOrNull(cols[f] + 1)?.let { encargosGrandes(it, l) }
        hay.getOrNull(f + 1)?.let { s -> s.tarjetas.getOrNull(cols[f + 1])?.let { encargosGrandes(it, l) } }
        l.tira(r, primera(f) + r.clase.caben + 1, primera(f) + r.clase.caben + 7)
        hay.getOrNull(f + 2)?.let { l.tira(it, primera(f + 2), primera(f + 2) + it.clase.caben) }
        hay.getOrNull(f - 1)?.let { l.tira(it, primera(f - 1), primera(f - 1) + it.clase.caben) }
        l.tira(r, primera(f) - 5, primera(f) - 1)
        Fotos.quiere(this, l)
    }

    companion object {
        /** Todavía no se sabe si tiene logotipo. */
        const val ESPERA = "espera"
        fun claveLogo(o: Obra) = o.logo?.let { "l:${o.clave}" }
        fun encargoLogo(c: Context, o: Obra) =
            Fotos.Encargo("l:${o.clave}") { Fotos.logo(c, o.logo!!, 78000f, 620f, 212f) }
    }
}
