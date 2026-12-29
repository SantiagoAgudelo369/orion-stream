package com.lagradost.cloudstream3.orion

import android.content.Context
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Lo que Inicio muestra y dónde quedó la persona. Vive con la aplicación, así que al volver de una
 * película la fila, la carátula y el foco están donde estaban.
 */
internal class InicioModelo : ViewModel() {
    private val _filas = MutableLiveData<List<Fila>>()
    val filas: LiveData<List<Fila>> = _filas

    /** Fila enfocada y, por fila, la carátula enfocada. */
    var fila: String? = null
    val columnas = HashMap<String, Int>()
    var tocado = false

    private var app: Context? = null
    private var seguir: List<Tarjeta>? = null
    private var mia: List<Tarjeta> = emptyList()
    private var publicas: List<Fila> = emptyList()
    private var sitios: List<Fila> = emptyList()
    private val conocidas = HashMap<String, Tarjeta>()

    fun arranca(c: Context) {
        if (app == null) {
            app = c.applicationContext
            Fotos.vigila(c)
            viewModelScope.launch {
                Guia.abre(c)
                launch {
                    Guia.listas.collect { l ->
                        publicas = l.map { lista ->
                            Fila(
                                lista.clave, lista.titulo, lista.nota,
                                if (lista.puestos) Fila.Clase.TOP else Fila.Clase.CON_PIE,
                                lista.obras.mapIndexed { i, o ->
                                    val puesto = if (lista.puestos) i + 1 else 0
                                    val s = Guia.sabida(o)
                                    tarjeta("${lista.clave}:$puesto:${o.clave}") { Tarjeta(it, o.titulo, s, puesto = puesto) }.also {
                                        // La carátula es la misma, pero pudo salir otro episodio desde la última vez.
                                        if (s.completa || it.obra?.completa != true) it.obra = s
                                        it.pie = Guia.pie(lista.clave, s)
                                    }
                                }
                            )
                        }
                        arma()
                    }
                }
                Guia.renueva()
            }
        } else renueva()
        guardado()
    }

    fun renueva() {
        viewModelScope.launch { Guia.renueva() }
    }

    /** «Seguir viendo» y «Mi lista» salen del equipo, sin red. */
    fun guardado() {
        viewModelScope.launch {
            try {
                // Con los nombres ya leídos no se vuelve a buscar en la red lo que ya se conoce.
                app?.let { Guia.abre(it) }
                val vistas = HomeViewModel.getResumeWatching().orEmpty().map { r ->
                    val k = "v:${r.parentId ?: r.url}"
                    val vieja = conocidas[k]
                    Tarjeta(k, Frases.limpia(r.name).first.first(), vieja?.obra ?: Guia.conocida(r), r).also {
                        it.buscada = it.obra != null
                        conocidas[k] = it
                    }
                }
                seguir = vistas
                mia = withContext(Dispatchers.IO) { miLista() }.map { r -> deSitio(r) }
                arma()
                // Las de «Seguir viendo» se resuelven de una: son las que se ven al abrir.
                vistas.take(8).forEach { t ->
                    launch {
                        if (resuelve(t)) {
                            aviso?.invoke(t)
                            if (vistas === seguir && vistas.distinctBy(::cual).size != van) arma()
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
                if (seguir == null) seguir = emptyList()
                arma()
            }
        }
    }

    private fun miLista(): List<SearchResponse> {
        val guardadas = DataStoreHelper.getAllWatchStateIds().orEmpty().mapNotNull { id ->
            when (DataStoreHelper.getResultWatchState(id)) {
                WatchType.PLANTOWATCH, WatchType.WATCHING, WatchType.ONHOLD -> DataStoreHelper.getBookmarkedData(id)
                else -> null
            }
        }.map { it.latestUpdatedTime to (it as SearchResponse) }
        val favoritas = DataStoreHelper.getAllFavorites().map { it.latestUpdatedTime to (it as SearchResponse) }
        return (guardadas + favoritas).sortedByDescending { it.first }.map { it.second }
            .distinctBy { it.apiName + it.url }
    }

    private var van = 0
    private fun cual(t: Tarjeta) = t.obra?.takeIf { !it.soloNombre }?.clave ?: t.clave

    /** La misma película empezada en dos sitios sale una sola vez en «Seguir viendo»; al quitarla se van todas. */
    fun iguales(t: Tarjeta): List<Tarjeta> = seguir.orEmpty().filter { cual(it) == cual(t) }

    /** Las filas de los sitios instalados: solo si la guía no ha contestado nunca. Lo suyo está en «Lo nuevo» y en Explorar. */
    fun deSitios(pagina: Map<String, HomeViewModel.ExpandableHomepageList>) {
        sitios = pagina.mapNotNull { (nombre, l) ->
            val cartas = l.list.list.filter { it.type != TvType.Live && it.type != TvType.NSFW }
            if (cartas.isEmpty()) null
            else Fila("p:$nombre", nombre, "", Fila.Clase.AFICHES, cartas.map { deSitio(it) }, deSitios = nombre, hayMas = l.hasNext)
        }
        arma()
    }

    private fun deSitio(r: SearchResponse) = tarjeta("p:${r.apiName}|${r.url}") {
        Tarjeta(it, Frases.limpia(r.name).first.first(), Guia.conocida(r), r)
    }

    /** La misma carátula sigue siendo el mismo objeto cuando la fila se actualiza. */
    private inline fun tarjeta(k: String, crea: (String) -> Tarjeta): Tarjeta =
        conocidas[k] ?: crea(k).also { conocidas[k] = it }

    private fun arma() {
        val s = seguir ?: return
        val l = ArrayList<Fila>()
        val unas = s.distinctBy(::cual)
        van = unas.size
        if (s.isNotEmpty()) l += Fila("seguir", "Seguir viendo", "", Fila.Clase.SEGUIR, unas)
        // «Hoy» y «ayer» cambian aunque la lista sea la misma.
        for (f in publicas) f.tarjetas.forEach(::ponPie)
        // Lo nuevo primero, después lo más visto, y al final los géneros.
        val arriba = publicas.takeWhile { it.clave.startsWith("nuevo") || it.clave.startsWith("netflix") }
        l += arriba.map(::soloLasQueEstan)
        if (mia.isNotEmpty()) l += Fila("mia", "Mi lista", "", Fila.Clase.CON_PIE, mia.onEach(::ponPie))
        l += publicas.drop(arriba.size)
        if (publicas.isEmpty() || (tocado && sitios.any { it.clave == fila })) l += sitios
        _filas.value = l
    }

    /** Una película nueva que todavía no está en ningún sitio no se ofrece. Con el foco ahí la fila no se mueve. */
    private fun soloLasQueEstan(f: Fila): Fila {
        if (f.clave != Guia.NUEVAS) return f
        if (fila == f.clave && tocado) return nuevas ?: f
        val quedan = f.tarjetas.filter { t -> t.obra?.let { Guia.esta(it) } != false }
        return Fila(f.clave, f.titulo, f.nota, f.clase, quedan).also { nuevas = it }
    }

    private var nuevas: Fila? = null

    private fun ponPie(t: Tarjeta) {
        val lista = t.clave.substringBefore(':')
        t.pie = if (lista == "p") Renglones.clase(t, true) else t.obra?.let { Guia.pie(lista, it) }
    }

    // ── Datos de cada título ───────────────────────────────────────────────────────────────────
    var aviso: ((Tarjeta) -> Unit)? = null
    private var urgente: Job? = null
    private var calor: Job? = null
    private var quietoDesde = 0L

    private fun lista(o: Obra?) = o != null && (o.soloNombre || (Guia.vigente(o) && (o.foto2 != null || o.fondos.isEmpty())))

    /** true si cambió algo que se ve. */
    suspend fun resuelve(t: Tarjeta): Boolean {
        val c = app ?: return false
        if (lista(t.obra)) return false
        var o = t.obra
        if (o == null) {
            val carta = t.carta ?: return false
            if (t.buscada) return false
            o = Guia.identifica(carta)
            t.buscada = o != null || Guia.sinFicha(carta)
            if (o == null) {
                if (t.buscada) ponPie(t)
                return t.buscada
            }
            t.obra = o
        }
        val n = Guia.conFoto(c, o)
        t.obra = n
        ponPie(t)
        return true
    }

    /** Primero la enfocada; después las que siguen, para que ya estén al llegar. */
    fun atiende(t: Tarjeta, vecinas: List<Tarjeta>) {
        quietoDesde = System.currentTimeMillis()
        urgente?.cancel()
        urgente = viewModelScope.launch {
            if (resuelve(t)) aviso?.invoke(t)
            for (v in vecinas) if (resuelve(v)) aviso?.invoke(v)
        }
    }

    /** Con la pantalla quieta va dejando listas las primeras de cada fila pública. */
    fun calienta() {
        if (calor?.isActive == true) return
        calor = viewModelScope.launch {
            delay(4_000)
            val todas = _filas.value.orEmpty().filter { it.deSitios == null }.flatMap { it.tarjetas.take(10) }
            for (t in todas) {
                while (System.currentTimeMillis() - quietoDesde < 2_500) delay(700)
                if (lista(t.obra)) continue
                if (resuelve(t)) aviso?.invoke(t)
                delay(250)
            }
            withContext(Dispatchers.IO) { Guia.guardaNombres() }
            // De las nuevas, cuáles se pueden abrir: de a una, y solo con la pantalla quieta.
            for (o in Guia.porRevisar()) {
                while (System.currentTimeMillis() - quietoDesde < 6_000) delay(1_000)
                if (Donde.revisa(o)) arma()
                withContext(Dispatchers.IO) { Guia.guardaSitios() }
                delay(400)
            }
        }
    }

    fun para() {
        calor?.cancel()
        urgente?.cancel()
        aviso = null
    }
}
