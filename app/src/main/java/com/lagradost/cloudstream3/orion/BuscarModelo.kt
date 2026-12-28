package com.lagradost.cloudstream3.orion

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.search.SEARCH_HISTORY_KEY
import com.lagradost.cloudstream3.ui.search.SearchHistoryItem
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Qué tan cerca está un nombre de lo que se escribió. */
internal object Cercania {
    /** 0 es ese mismo; 1 empieza así; 2 tiene una palabra que empieza así; 3 lo lleva por dentro; 4 otra cosa. */
    fun de(escrito: String, nombres: List<String>): Int {
        val q = Frases.normal(escrito)
        if (q.isEmpty()) return if (nombres.any { it.contains(escrito.trim(), true) }) 1 else 4
        return nombres.minOfOrNull { x ->
            val n = Frases.normal(x)
            when {
                n == q -> 0
                n.startsWith(q) -> 1
                " $n".contains(" $q") -> 2
                n.contains(q) -> 3
                else -> 4
            }
        } ?: 4
    }
}

/** Buscar en todo a la vez: la guía pública contesta primero y los sitios van entrando a medida que responden. */
internal class BuscarModelo : ViewModel() {
    private class EnSitio(val api: MainAPI, var pagina: Int = 1, var sigue: Boolean = true)

    /** Una búsqueda. Al escribir otra letra se bota entera: nunca se mezclan dos. */
    private class Sesion(val q: String) {
        val union = Union()
        val rango = HashMap<String, Int>()
        val porEstrenar = HashMap<String, Boolean>()
        val enSitios = HashSet<String>()
        var empezo = false
        var pagina = 0
        var paginas = 1
        var sitios: List<EnSitio> = emptyList()
        var faltan = 1
        var respondieron = 0
        var sinRed = false
        var sinGuia = false
    }

    var sitios: () -> List<MainAPI> = { emptyList() }
    var alCambiar: (() -> Unit)? = null
    var texto = ""
        private set

    /** Solo se toca en el hilo de la pantalla. */
    val tarjetas = ArrayList<Tarjeta>()
    var foco = 0
    var tecla = 0
    var enResultados = false
    var recientes: List<String> = emptyList()
        private set

    private var sesion: Sesion? = null
    private var trabajo: Job? = null
    private var siguiente: Job? = null
    private var tarde: Job? = null

    val buscando get() = trabajo?.isActive == true || tarde?.isActive == true

    /** Lo que hay en pantalla es de lo que se escribió antes: todavía no se entra ahí. */
    val viejas get() = texto.isNotBlank() && sesion?.empezo != true
    val frase: String
        get() {
            val s = sesion
            val n = tarjetas.size
            return when {
                texto.isBlank() -> if (n > 0) "Lo que más se mira hoy en el mundo" else ""
                s == null || !s.empezo && buscando -> if (Internet.hay.value) "Buscando" else "No hay conexión a internet"
                n == 0 && buscando -> "Buscando en tus sitios"
                n == 0 && s.sinRed -> if (Internet.hay.value) "La guía no contestó. Prueba otra vez." else "No hay conexión a internet"
                n == 0 && s.sinGuia -> "La guía no contestó. Prueba otra vez."
                n == 0 -> "Nada con ese nombre. Prueba con menos letras."
                else -> (if (n == 1) "1 resultado" else Frases.miles(n) + " resultados") + if (buscando) ", y buscando más" else ""
            }
        }

    init {
        lee()
    }

    private fun lee() {
        viewModelScope.launch {
            recientes = withContext(Dispatchers.IO) {
                getKeys("$currentAccount/$SEARCH_HISTORY_KEY").orEmpty().mapNotNull { getKey<SearchHistoryItem>(it) }
                    .sortedByDescending { it.searchedAt }.map { it.searchText }.distinctBy { it.lowercase() }.take(4)
            }
            alCambiar?.invoke()
        }
    }

    private var dudas: Job? = null

    /** Con la pantalla quieta se confirma qué es lo que trajo cada sitio: película, serie o programa. */
    fun confirma(l: List<Tarjeta>) {
        dudas?.cancel()
        dudas = viewModelScope.launch { Guia.confirma(l) { alCambiar?.invoke() } }
    }

    /** Se recuerda lo que sirvió: cuando se abre un resultado. */
    fun recuerda() {
        val q = texto.trim()
        if (q.length < 2) return
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val k = q.hashCode().toString()
                setKey("$currentAccount/$SEARCH_HISTORY_KEY", k, SearchHistoryItem(System.currentTimeMillis(), q, emptyList(), k))
            }
            lee()
        }
    }

    /** Sin nada escrito se ofrece lo de hoy. */
    fun sugiere() {
        if (texto.isNotBlank()) return
        val hoy = Guia.listas.value.find { it.clave == "hoy" }?.obras.orEmpty()
        if (tarjetas.isNotEmpty() && hoy.isEmpty()) return
        tarjetas.clear()
        tarjetas += hoy.map { Tarjeta("o:${it.clave}", it.titulo, Guia.sabida(it)) }
        alCambiar?.invoke()
    }

    fun escribe(t: String) {
        if (t == texto && sesion != null) return
        texto = t.take(80)
        trabajo?.cancel()
        siguiente?.cancel()
        tarde?.cancel()
        sesion = null
        foco = 0
        val q = texto.trim()
        if (q.isEmpty()) {
            tarjetas.clear()
            sugiere()
            alCambiar?.invoke()
            return
        }
        trabajo = viewModelScope.launch {
            delay(230)
            val s = Sesion(q)
            sesion = s
            coroutineScope {
                launch { deGuia(s) }
                // Con la mano todavía escribiendo no se molesta a los sitios.
                delay(420)
                if (q.length > 1) deSitios(s)
            }
            // Nadie trajo nada: lo que se había buscado antes no se puede quedar en pantalla.
            s.faltan = 0
            if (!s.empezo) pon(s, emptyList())
        }.also(::alAcabar)
        alCambiar?.invoke()
    }

    private fun alAcabar(j: Job) {
        j.invokeOnCompletion { if (it == null) viewModelScope.launch { alCambiar?.invoke() } }
    }

    /** Con la aplicación recién abierta los sitios siguen entrando: a los nuevos también se les pregunta. */
    fun hayMasSitios() {
        val s = sesion ?: return
        if (s.q.length < 2) return
        val antes = tarde
        tarde = viewModelScope.launch {
            deSitios(s)
            antes?.join()
        }.also(::alAcabar)
        alCambiar?.invoke()
    }

    private fun rango(s: Sesion, t: Tarjeta): Int {
        val o = t.obra
        val cerca = s.rango.getOrPut(if (o == null) t.clave else t.clave + "+") {
            Cercania.de(s.q, listOfNotNull(t.nombre, o?.titulo, o?.original))
        }
        val sinEstrenar = o != null && t.carta == null && t.clave !in s.enSitios &&
            s.porEstrenar.getOrPut(o.clave) { Renglones.estreno(o) != null }
        return (if (sinEstrenar) 100 else 0) + cerca * 2 + if (t.carta != null || t.clave in s.enSitios) 0 else 1
    }

    /** Lo que se está mirando no se corre: con el foco en los resultados, lo nuevo entra por el final. */
    private fun pon(s: Sesion, nuevas: List<Tarjeta>) {
        if (s !== sesion) return
        if (!s.empezo) {
            if (nuevas.isEmpty() && s.faltan > 0) return
            s.empezo = true
            tarjetas.clear()
            foco = 0
        }
        if (enResultados && tarjetas.isNotEmpty()) tarjetas += nuevas.sortedBy { rango(s, it) }
        else {
            val todas = (tarjetas + nuevas).map { it to rango(s, it) }.sortedBy { it.second }.map { it.first }
            tarjetas.clear()
            tarjetas += todas
        }
        alCambiar?.invoke()
    }

    private suspend fun deGuia(s: Sesion) {
        try {
            val h = Guia.busca(s.q, s.pagina + 1)
            s.pagina++
            s.paginas = h.paginas
            val nuevas = withContext(Dispatchers.Default) { h.obras.mapNotNull { s.union.agrega(it) } }
            s.faltan = 0
            pon(s, nuevas)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            s.sinRed = s.respondieron == 0
            s.sinGuia = true
        }
    }

    private suspend fun deSitio(s: Sesion, x: EnSitio) {
        val r = withContext(Dispatchers.IO) {
            try {
                withTimeoutOrNull(16_000L) { APIRepository(x.api).search(s.q, x.pagina) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                logError(t)
                null
            }
        } as? Resource.Success
        if (r == null) {
            x.sigue = false
            return
        }
        s.respondieron++
        s.sinRed = false
        x.sigue = r.value.hasNext && r.value.items.isNotEmpty()
        x.pagina++
        val puestas = withContext(Dispatchers.Default) {
            r.value.items.filter(Rastreo::sirve).mapNotNull { s.union.junta(it) }
        }
        puestas.forEach { s.enSitios += it.t.clave }
        pon(s, puestas.filter { it.nueva }.map { it.t })
    }

    private suspend fun deSitios(s: Sesion) = coroutineScope {
        val nuevos = sitios().filter { a -> s.sitios.none { it.api.name == a.name && it.api.mainUrl == a.mainUrl } }.map { EnSitio(it) }
        s.sitios += nuevos
        val turno = Semaphore(5)
        nuevos.forEach { x -> launch { turno.withPermit { deSitio(s, x) } } }
    }

    /** Al llegar al final se piden las páginas que siguen, de la guía y de los sitios que tengan más. */
    fun mas() {
        val s = sesion ?: return
        if (buscando || siguiente?.isActive == true) return
        val otros = s.sitios.filter { it.sigue }
        if (s.pagina >= s.paginas && otros.isEmpty()) return
        siguiente = viewModelScope.launch {
            if (s.pagina < s.paginas) launch { deGuia(s) }
            val turno = Semaphore(3)
            otros.forEach { x -> launch { turno.withPermit { deSitio(s, x) } } }
        }
    }
}
