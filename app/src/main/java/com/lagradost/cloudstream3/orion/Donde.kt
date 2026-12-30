package com.lagradost.cloudstream3.orion

import android.util.Log
import android.util.LruCache
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.result.isLiveSearchResponse
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.ui.result.yearOfSearchResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Dado un título de la guía pública, encuentra en qué sitio instalado está. */
internal object Donde {
    enum class Fe { SI, DUDA, NO }

    /** [alias] son los nombres del título ya normalizados. */
    fun juzga(nombre: String, anio: Int?, clase: String, alias: Set<String>, obra: Obra): Fe {
        val (nombres, suyo) = Frases.limpia(nombre)
        if (nombres.none { Frases.normal(it) in alias } && Frases.normal(nombre) !in alias) return Fe.NO
        val a = anio?.takeIf { it in 1870..2100 } ?: suyo
        val b = obra.anio
        val cuadra = a != null && b != null && abs(a - b) <= 1
        if (a != null && b != null && !cuadra) return Fe.NO
        val mismaClase = when (clase) {
            "movie" -> !obra.serie
            "tv" -> obra.serie
            "live" -> return Fe.NO
            else -> true
        }
        // Hay sitios que guardan una película como serie de un episodio: solo se cree si el año es el mismo.
        if (!mismaClase) return if (cuadra) Fe.DUDA else Fe.NO
        return if (cuadra) Fe.SI else Fe.DUDA
    }

    fun alias(nombres: List<String>): Set<String> =
        nombres.map { Frases.normal(it) }.filter { it.isNotEmpty() }.toSet()

    private fun anioDe(x: SearchResponse): Int? =
        yearOfSearchResponse(x)?.takeIf { it in 1870..2100 } ?: Frases.limpia(x.name).second

    /** Lo que se encontró. [faltaron]: muchos sitios no contestaron, así que «no está» no se puede asegurar. */
    class Hallazgo(val carta: SearchResponse?, val faltaron: Boolean)

    /** En lo que Inicio ya cargó; no usa red. */
    fun enCatalogo(obra: Obra, cartas: List<SearchResponse>): SearchResponse? {
        val a = alias(listOf(obra.titulo, obra.original))
        return cartas.firstOrNull {
            !isLiveSearchResponse(it) && anioDe(it) == obra.anio &&
                juzga(it.name, yearOfSearchResponse(it), workTypeClass(it.type), a, obra) == Fe.SI
        }
    }

    /**
     * El mismo año abre de una. Con un año de diferencia, o sin año, solo si no hay otra obra que se llame
     * igual: «The Killer» de 2023 y la de 2024 son dos películas.
     */
    suspend fun enSitio(
        api: MainAPI, obra: Obra, consultas: List<String>, alias: Set<String>,
        unica: suspend (Int?) -> Boolean, contesto: () -> Unit
    ): SearchResponse? {
        val repo = APIRepository(api)
        var falto = false
        for (q in consultas) {
            val r = withTimeoutOrNull(12_000L) { repo.search(q, 1) } as? Resource.Success
            if (r == null) {
                falto = true
                continue
            }
            val cerca = ArrayList<Pair<SearchResponse, Int?>>()
            val dudas = ArrayList<SearchResponse>()
            for (x in r.value.items) {
                if (isLiveSearchResponse(x) || x.type == TvType.NSFW) continue
                when (juzga(x.name, yearOfSearchResponse(x), workTypeClass(x.type), alias, obra)) {
                    Fe.SI -> if (anioDe(x) == obra.anio) return x else cerca += x to anioDe(x)
                    Fe.DUDA -> dudas += x
                    Fe.NO -> Unit
                }
            }
            // Lo que la lista no deja claro se confirma en su página, que además queda lista para abrir.
            for (x in dudas.take(3)) {
                val p = withTimeoutOrNull(12_000L) { repo.load(x.url) } as? Resource.Success
                if (p == null) {
                    falto = true
                    continue
                }
                val unSolo = (p.value as? TvSeriesLoadResponse)?.episodes?.size == 1
                val claseBien = when (workTypeClass(p.value.type)) {
                    "movie" -> !obra.serie
                    "tv" -> obra.serie || unSolo
                    "live" -> false
                    else -> true
                }
                if (!claseBien) continue
                val anio = p.value.year?.takeIf { it in 1870..2100 } ?: anioDe(x)
                val suyo = obra.anio
                if (anio != null && anio == suyo) return x
                if (anio == null || suyo == null || abs(anio - suyo) <= 1) cerca += x to anio
            }
            for ((x, anio) in cerca) if (unica(anio)) return x
        }
        if (!falto) contesto()
        return null
    }

    /**
     * Pregunta en los sitios, tres a la vez, y se queda con el primero que la tenga. Los demás los reúne
     * después la ficha, que ya sabe juntar los servidores de todos.
     */
    suspend fun busca(
        obra: Obra, sitios: List<MainAPI>, nombres: List<String>, aLaVez: Int = 3, limite: Long = 45_000L
    ): Hallazgo = coroutineScope {
        val a = alias(nombres)
        val consultas = nombres.distinctBy { Frases.normal(it) }.take(3)
        val hallada = CompletableDeferred<SearchResponse?>()
        val contestaron = AtomicInteger()
        val sabidas = HashMap<Int?, Boolean>()
        val candado = Mutex()
        val unica: suspend (Int?) -> Boolean = { anio ->
            candado.withLock { sabidas[anio] ?: Guia.unica(obra, anio).also { sabidas[anio] = it } }
        }
        val trabajo = launch(Dispatchers.IO) {
            val turno = Semaphore(aLaVez)
            sitios.map { api ->
                launch {
                    turno.withPermit {
                        if (hallada.isCompleted) return@withPermit
                        try {
                            enSitio(api, obra, consultas, a, unica) { contestaron.incrementAndGet() }?.let { hallada.complete(it) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            logError(t)
                        }
                    }
                }
            }.joinAll()
            hallada.complete(null)
        }
        val r = withTimeoutOrNull(limite) { hallada.await() }
        trabajo.cancel()
        // Siempre hay algún sitio caído: con dos de cada tres que digan que no, no está.
        val h = Hallazgo(r, r == null && (sitios.isEmpty() || contestaron.get() * 3 < sitios.size * 2))
        if (r != null) {
            halladas.put(obra.clave, r)
            Guia.anotaSiEsta(obra, true)
        } else if (!h.faltaron && sitios.size >= 5) Guia.anotaSiEsta(obra, false)
        h
    }

    /** Dónde se halló cada una: al abrirla ya no hay que buscarla. */
    private val halladas = LruCache<String, SearchResponse>(80)
    fun yaHallada(obra: Obra): SearchResponse? = halladas.get(obra.clave)

    /** Trabajo de fondo: si una película nueva ya está en algún sitio. true si se supo que no. */
    suspend fun revisa(obra: Obra): Boolean {
        val sitios = APIHolder.apis.filter { a -> a.supportedTypes.any { it != TvType.Live && it != TvType.NSFW } }
            .sortedBy { Servidores.turno(it.name) }
        // Con la aplicación recién abierta los sitios todavía están entrando.
        if (sitios.size < 5) return false
        val desde = System.currentTimeMillis()
        val h = busca(obra, sitios, Guia.nombres(obra), aLaVez = 2, limite = 100_000L)
        Log.d("OrionNuevas", "${obra.titulo}: ${h.carta?.apiName ?: if (h.faltaron) "no se sabe" else "no está"}, ${(System.currentTimeMillis() - desde) / 1000} s")
        return Guia.esta(obra) == false
    }
}
