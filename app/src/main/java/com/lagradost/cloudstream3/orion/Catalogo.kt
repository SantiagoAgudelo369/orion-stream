package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.ui.result.yearOfSearchResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.min

/*
 * El catálogo completo.
 *
 * Son dos corrientes que se juntan en una sola pared: todo lo que existe según la guía pública (TMDB) y
 * todo lo que ofrecen los sitios instalados, sección por sección y hasta su última página. No se descarta
 * nada por tener pocos votos, por ser anime, por no tener carátula o por venir escrito en otro alfabeto.
 * Quedan por fuera los canales en vivo y lo de adultos.
 */

/** Días contados desde 1970, para partir fechas sin depender de la versión de Android. */
internal object Dias {
    private val utc = TimeZone.getTimeZone("UTC")
    const val UNO = 86_400_000L

    fun de(anio: Int, mes: Int, dia: Int): Int = Math.floorDiv(
        Calendar.getInstance(utc, Locale.US).apply { clear(); set(anio, mes - 1, dia) }.timeInMillis, UNO
    ).toInt()

    fun texto(d: Int): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = utc }.format(Date(d * UNO))

    fun anio(): Int = Calendar.getInstance(Frases.bogota, Locale.US).get(Calendar.YEAR)
}

/**
 * Todo lo que la guía tiene con unos filtros, de lo más conocido a lo menos.
 *
 * La guía entrega máximo 500 páginas por pregunta. Cuando hay más, se sigue por años y, si un año tampoco
 * cabe, por mitades cada vez más cortas, hasta llegar al último título.
 */
internal class Corriente(
    val tipo: String,
    private val filtros: List<Pair<String, String>> = emptyList(),
    desde: Int? = null,
    hasta: Int? = null,
    private val ruta: String = "discover/$tipo",
    private val parte: Boolean = true,
    private val pide: suspend (String, String?, Int, List<Pair<String, String>>) -> Guia.Hojeada =
        { r, t, p, f -> Guia.hojea(r, t, p, f) },
) {
    private class Tramo(val desde: Int?, val hasta: Int?)

    private val campo = if (tipo == "tv") "first_air_date" else "primary_release_date"
    private val cola = ArrayDeque<Tramo>().apply { add(Tramo(desde, hasta)) }
    private var pagina = 1
    private var paginas = 1
    val fin: Boolean get() = cola.isEmpty()

    private fun mitades(t: Tramo): List<Tramo> {
        val a = t.desde
        val b = t.hasta
        if (a == null || b == null) {
            val ultimo = Dias.anio() + 5
            return listOf(Tramo(Dias.de(ultimo + 1, 1, 1), Dias.de(2200, 12, 31))) +
                (ultimo downTo 1870).map { Tramo(Dias.de(it, 1, 1), Dias.de(it, 12, 31)) } +
                Tramo(Dias.de(1800, 1, 1), Dias.de(1869, 12, 31))
        }
        if (a >= b) return emptyList()
        val m = Math.floorDiv(a + b, 2)
        return listOf(Tramo(m + 1, b), Tramo(a, m))
    }

    /** Los que siguen. Si la red falla lanza el error y la próxima vez repite la misma página. */
    suspend fun mas(): List<Obra> {
        val t = cola.firstOrNull() ?: return emptyList()
        val f = filtros + listOfNotNull(
            t.desde?.let { "$campo.gte" to Dias.texto(it) }, t.hasta?.let { "$campo.lte" to Dias.texto(it) }
        )
        val de = if (tipo == "movie" || tipo == "tv") tipo else null
        val ps = if (pagina == 1) listOf(1) else (pagina..min(pagina + 1, paginas)).toList()
        val hojas = coroutineScope { ps.map { p -> async { pide(ruta, de, p, f) } }.awaitAll() }
        if (pagina == 1) {
            paginas = min(hojas[0].paginas, TOPE)
            if (parte && hojas[0].paginas > TOPE) mitades(t).forEach { cola.addLast(it) }
        }
        pagina = ps.last() + 1
        if (pagina > paginas) {
            cola.removeFirst()
            pagina = 1
        }
        return hojas.flatMap { it.obras }
    }

    companion object {
        const val TOPE = 500
    }
}

/** Recorre todas las secciones de los sitios instalados, página por página, hasta que no quede nada. */
internal class Rastreo(
    private val aLaVez: Int = 2,
    private val seccion: Int? = null,
    private val lee: suspend (MainAPI, Int, Int) -> Pagina? = ::deSitio,
    private val sitios: () -> List<MainAPI>,
) {
    class Pagina(val cartas: List<SearchResponse>, val sigue: Boolean)

    private class Seccion(val api: MainAPI, val n: Int) {
        var pagina = 1
        var fallas = 0
        val vistas = HashSet<String>()
    }

    /** Crece por detrás; lo que ya está no cambia de puesto. */
    private val cartas = ArrayList<SearchResponse>()
    private val urls = HashSet<String>()
    private val cola = ArrayDeque<Seccion>()
    private val conocidos = HashSet<String>()
    private val paso = Mutex()

    /** Un sitio puede terminar de cargar después de abierta la pantalla. */
    private fun actualiza() {
        val nuevos = sitios().filter { it.hasMainPage && conocidos.add(it.name + "|" + it.mainUrl) }
        if (nuevos.isEmpty()) return
        // Primero la portada de cada sitio, después su segunda sección, y así.
        val hondo = nuevos.maxOf { it.mainPage.size }
        for (n in 0 until hondo) for (api in nuevos)
            if (n < api.mainPage.size && (seccion == null || seccion == n)) cola.addLast(Seccion(api, n))
    }

    private suspend fun lista(desde: Int): List<SearchResponse> =
        synchronized(cartas) { if (desde < cartas.size) ArrayList(cartas.subList(desde, cartas.size)) else emptyList() }

    /** Lo que haya después de [desde], leyendo más si hace falta. Vacía = no quedó nada por leer. */
    suspend fun despuesDe(desde: Int): List<SearchResponse> {
        lista(desde).takeIf { it.isNotEmpty() }?.let { return it }
        return paso.withLock {
            lista(desde).takeIf { it.isNotEmpty() }?.let { return@withLock it }
            actualiza()
            while (cola.isNotEmpty()) {
                val turno = List(min(aLaVez, cola.size)) { cola.removeFirst() }
                val leidas = coroutineScope {
                    turno.map { s -> async(Dispatchers.IO) { s to lee(s.api, s.n, s.pagina) } }.awaitAll()
                }
                for ((s, p) in leidas) {
                    if (p == null) {
                        // Una caída del sitio no puede dejar por fuera el resto de su catálogo.
                        if (++s.fallas < 3) cola.addLast(s)
                        continue
                    }
                    s.fallas = 0
                    val frescas = p.cartas.filter { s.vistas.add(it.url) }
                    if (frescas.isEmpty()) continue
                    s.pagina++
                    if (p.sigue) cola.addLast(s)
                    synchronized(cartas) { frescas.forEach { if (urls.add(it.apiName + "|" + it.url)) cartas.add(it) } }
                }
                lista(desde).takeIf { it.isNotEmpty() }?.let { return@withLock it }
            }
            emptyList()
        }
    }

    companion object {
        fun sirve(c: SearchResponse) = c.type != TvType.Live && c.type != TvType.NSFW

        private suspend fun deSitio(api: MainAPI, seccion: Int, pagina: Int): Pagina? = try {
            val r = withTimeoutOrNull(25_000L) { APIRepository(api).getMainPage(pagina, seccion) }
            (r as? Resource.Success)?.value?.filterNotNull()?.let { hojas ->
                Pagina(hojas.flatMap { it.items }.flatMap { it.list }.filter(::sirve), hojas.any { it.hasNext })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            logError(t)
            null
        }
    }
}

/** Una sola carátula por obra, venga de donde venga. Solo agrega: lo que ya se ve no se quita ni se corre. */
internal class Union {
    private class Puesto(val t: Tarjeta, val clase: String, val anio: Int?)

    private val porNombre = HashMap<String, MutableList<Puesto>>()
    private val claves = HashSet<String>()

    private fun k(nombre: String) = Frases.normal(nombre).ifEmpty { nombre.trim().lowercase(Locale.ROOT) }

    /** Los sitios rotulan un documental o un anime de las dos formas; solo película y serie se contradicen. */
    private fun mismaClase(a: String, b: String) =
        a == b || !(a in FIRMES && b in FIRMES)

    /** true: misma; false: otra; null: se llaman igual y falta el año para saberlo. */
    private fun misma(p: Puesto, clase: String, anio: Int?): Boolean? {
        val cuadra = if (p.anio != null && anio != null) abs(p.anio - anio) <= 1 else null
        if (cuadra == false) return false
        // Hay sitios que guardan una película como serie de un episodio: ahí solo vale el mismo año.
        if (!mismaClase(p.clase, clase)) return cuadra == true && p.anio == anio
        return cuadra
    }

    private fun registra(p: Puesto, nombres: List<String>) =
        nombres.forEach { porNombre.getOrPut(it) { ArrayList(1) }.add(p) }

    @Synchronized
    fun agrega(o: Obra): Tarjeta? {
        if (!claves.add(o.clave)) return null
        val nombres = listOf(o.titulo, o.original).map(::k).filter { it.isNotEmpty() }.distinct()
        for (n in nombres) for (p in porNombre[n].orEmpty()) {
            if (p.t.obra != null) continue
            when (misma(p, o.tipo, o.anio)) {
                true -> {
                    p.t.obra = o
                    registra(p, nombres - n)
                    return null
                }
                // Sin año en el sitio: un nombre largo no se repite; uno corto («Avatar») puede ser otra.
                null -> if (n.length >= 9 && n.contains(' ')) return null
                false -> Unit
            }
        }
        return Tarjeta("o:${o.clave}", o.titulo, o).also { registra(Puesto(it, o.tipo, o.anio), nombres) }
    }

    /** La carátula de lo que trae un sitio, y si hubo que ponerla. null: esa misma página ya se había visto. */
    class Puesta(val t: Tarjeta, val nueva: Boolean)

    @Synchronized
    fun junta(c: SearchResponse): Puesta? {
        if (!claves.add(c.apiName + "|" + c.url)) return null
        val (limpios, suyo) = Frases.limpia(c.name)
        val anio = yearOfSearchResponse(c)?.takeIf { it in 1870..2100 } ?: suyo
        val clase = workTypeClass(c.type)
        val nombres = (limpios + c.name).map(::k).filter { it.isNotEmpty() }.distinct()
        var parecida: Puesto? = null
        for (n in nombres) for (p in porNombre[n].orEmpty()) when (misma(p, clase, anio)) {
            // Con el año confirmado se abre directo en el sitio, sin volver a buscar dónde está.
            true -> {
                if (p.t.carta == null) p.t.carta = c
                return Puesta(p.t, false)
            }
            null -> if (parecida == null) parecida = p
            false -> Unit
        }
        parecida?.let { return Puesta(it.t, false) }
        val t = Tarjeta("p:${c.apiName}|${c.url}", limpios.first(), Guia.conocida(c), c)
        registra(Puesto(t, clase, anio), nombres)
        return Puesta(t, true)
    }

    fun agrega(c: SearchResponse): Tarjeta? = junta(c)?.takeIf { it.nueva }?.t

    private companion object {
        val FIRMES = setOf("movie", "tv")
    }
}

/** Lo que hay en una pestaña. Se llena por detrás mientras la persona baja. */
internal class Catalogo(
    private val corrientes: List<Corriente> = emptyList(),
    private val sitios: Rastreo? = null,
    fijas: List<Tarjeta> = emptyList(),
    val puestos: Boolean = false,
    val vacio: String = "Aquí todavía no hay nada.",
    /** false = tal como lo entrega el sitio, sin juntar con la guía. */
    private val une: Boolean = true,
    private val sirve: (SearchResponse) -> Boolean = { true },
) {
    /** Solo se toca en el hilo de la pantalla. */
    val tarjetas = ArrayList(fijas)
    var foco = 0
    var alCambiar: (() -> Unit)? = null
    var fallo = false
        private set

    private val union = Union()
    private var guia: Job? = null
    private var rastro: Job? = null
    private var leidas = 0
    private var sitiosFin = sitios == null

    /** Lo de los sitios que llegó antes que lo de la guía espera aquí: arriba va lo más conocido. */
    private val antes = ArrayList<Tarjeta>()
    private var abierta = corrientes.isEmpty()

    val cargando get() = guia?.isActive == true || rastro?.isActive == true
    val fin get() = corrientes.all { it.fin } && sitiosFin

    private fun agrega(nuevas: List<Tarjeta>) {
        tarjetas += nuevas
        alCambiar?.invoke()
    }

    private fun abre() {
        if (abierta) return
        abierta = true
        tarjetas += antes
        antes.clear()
    }

    /** Película, serie, película, serie… */
    private fun intercala(l: List<List<Obra>>): List<Obra> =
        (0 until (l.maxOfOrNull { it.size } ?: 0)).flatMap { i -> l.mapNotNull { it.getOrNull(i) } }

    fun mas(ambito: CoroutineScope) {
        if (guia?.isActive != true && corrientes.any { !it.fin }) guia = ambito.launch {
            try {
                var puestas = 0
                var vueltas = 0
                // Si toda la tanda ya estaba puesta por un sitio, sigue con la próxima.
                while (puestas < 7 && vueltas++ < 6 && corrientes.any { !it.fin }) {
                    val nuevas = withContext(Dispatchers.IO) {
                        val tandas = coroutineScope {
                            corrientes.filter { !it.fin }.map { c -> async { c.mas() } }.awaitAll()
                        }
                        intercala(tandas).mapNotNull { union.agrega(it) }
                    }
                    fallo = false
                    puestas += nuevas.size
                    agrega(nuevas)
                    abre()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
                fallo = true
                abre()
            }
        }.also { j -> j.invokeOnCompletion { if (it == null) ambito.launch { alCambiar?.invoke() } } }

        if (sitios != null && !sitiosFin && rastro?.isActive != true) rastro = ambito.launch {
            var puestas = 0
            var vueltas = 0
            while (puestas < 7 && vueltas++ < 5) {
                val cartas = withContext(Dispatchers.IO) { sitios.despuesDe(leidas) }
                if (cartas.isEmpty()) {
                    sitiosFin = true
                    break
                }
                leidas += cartas.size
                val nuevas = withContext(Dispatchers.Default) {
                    cartas.filter(sirve).mapNotNull {
                        if (une) union.agrega(it)
                        else Tarjeta("p:${it.apiName}|${it.url}", Frases.limpia(it.name).first.first(), Guia.conocida(it), it)
                    }
                }
                puestas += nuevas.size
                if (abierta) agrega(nuevas) else antes += nuevas
            }
        }.also { j -> j.invokeOnCompletion { if (it == null) ambito.launch { alCambiar?.invoke() } } }
    }

    /** Terminaron de cargar los sitios: puede haber más de lo que se creía. */
    fun hayMasSitios() {
        if (sitios != null) sitiosFin = false
    }
}
