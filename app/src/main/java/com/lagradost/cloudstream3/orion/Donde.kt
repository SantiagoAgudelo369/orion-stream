package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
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

    /** En lo que Inicio ya cargó; no usa red. */
    fun enCatalogo(obra: Obra, cartas: List<SearchResponse>): SearchResponse? {
        val a = alias(listOf(obra.titulo, obra.original))
        return cartas.firstOrNull {
            !isLiveSearchResponse(it) && juzga(it.name, yearOfSearchResponse(it), workTypeClass(it.type), a, obra) == Fe.SI
        }
    }

    private suspend fun enSitio(api: MainAPI, obra: Obra, consultas: List<String>, alias: Set<String>): SearchResponse? {
        val repo = APIRepository(api)
        for (q in consultas) {
            val r = withTimeoutOrNull(12_000L) { repo.search(q, 1) } as? Resource.Success ?: continue
            val dudas = ArrayList<SearchResponse>()
            for (x in r.value.items) {
                if (isLiveSearchResponse(x) || x.type == TvType.NSFW) continue
                when (juzga(x.name, yearOfSearchResponse(x), workTypeClass(x.type), alias, obra)) {
                    Fe.SI -> return x
                    Fe.DUDA -> dudas += x
                    Fe.NO -> Unit
                }
            }
            // Mismo nombre pero sin año en la lista: se confirma en su página, que además queda lista para abrir.
            for (x in dudas.take(3)) {
                val p = withTimeoutOrNull(12_000L) { repo.load(x.url) } as? Resource.Success ?: continue
                val clase = workTypeClass(p.value.type)
                val anio = p.value.year
                if (anio == null && dudas.size == 1 && (clase != "tv") == !obra.serie) return x
                if (anio != null && juzga(x.name, anio, clase, alias, obra) == Fe.SI) return x
            }
        }
        return null
    }

    /**
     * Pregunta en los sitios, tres a la vez, y se queda con el primero que la tenga. Los demás los reúne
     * después la ficha, que ya sabe juntar los servidores de todos.
     */
    suspend fun busca(obra: Obra, sitios: List<MainAPI>, nombres: List<String>): SearchResponse? = coroutineScope {
        val a = alias(nombres)
        val consultas = nombres.distinctBy { Frases.normal(it) }.take(3)
        val hallada = CompletableDeferred<SearchResponse?>()
        val trabajo = launch(Dispatchers.IO) {
            val turno = Semaphore(3)
            sitios.map { api ->
                launch {
                    turno.withPermit {
                        if (hallada.isCompleted) return@withPermit
                        try {
                            enSitio(api, obra, consultas, a)?.let { hallada.complete(it) }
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
        val r = withTimeoutOrNull(45_000L) { hallada.await() }
        trabajo.cancel()
        r
    }
}
