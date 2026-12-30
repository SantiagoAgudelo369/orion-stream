package com.lagradost.cloudstream3.orion

import android.util.Log
import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.LOADTYPE_ALL
import com.lagradost.cloudstream3.ui.player.PlayerSubtitleHelper
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.result.FichaServerOption
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.optionKeyOf
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * Los servidores de una película o de un episodio, juntados de todos los sitios que la tengan. La ficha y el
 * reproductor miran la misma búsqueda: lo que la ficha ya encontró está listo cuando se oprime Ver.
 */
internal object Servidores {
    /** Las direcciones de los videos vencen: después de esto se buscan otra vez. */
    private const val VIVE = 20 * 60_000L
    private const val A_LA_VEZ = 3
    private const val TAG = "OrionServidores"
    private val alcance = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    class Busqueda {
        private val nacio = System.currentTimeMillis()
        private val juntas = LinkedHashMap<String, FichaServerOption>()
        private val textos = LinkedHashMap<String, SubtitleData>()
        private val miran = AtomicInteger()
        internal var trabajo: Job? = null

        /** Sube cada vez que aparece algo y al terminar. */
        val cambio = MutableStateFlow(0)

        private val quieta = MutableStateFlow(false)

        /** Con la película ya andando en latino y otros de repuesto, a los sitios que faltan no se les pregunta todavía. */
        fun descansa(si: Boolean) {
            // Después de una película entera ya no sirve seguir donde iba: la próxima vez se busca de nuevo.
            if (!si && vieja) trabajo?.cancel() else quieta.value = si
        }

        internal suspend fun esperaTurno() {
            quieta.first { !it }
        }

        @Volatile
        var termino = false
            private set

        @Volatile
        var cortada = false
            private set

        val vieja: Boolean get() = System.currentTimeMillis() - nacio > VIVE

        fun opciones(): List<FichaServerOption> = synchronized(juntas) { juntas.values.toList() }
        fun subtitulos(): List<SubtitleData> = synchronized(juntas) { textos.values.toList() }

        internal fun suma(o: FichaServerOption) {
            if (o.link.url.isBlank()) return
            if (synchronized(juntas) { juntas.putIfAbsent(clave(o), o) == null }) {
                Log.d(TAG, "a los ${(System.currentTimeMillis() - nacio) / 100 / 10f} s: ${Sitios.idioma(o)} | ${Sitios.calidad(o)} | ${o.origin} | ${o.link.name}")
                cambio.update { it + 1 }
            }
        }

        internal fun suma(s: SubtitleData) {
            if (s.url.isNotBlank() && synchronized(juntas) { textos.putIfAbsent(s.url, s) == null }) cambio.update { it + 1 }
        }

        internal fun cierra(completa: Boolean) {
            Log.d(TAG, "a los ${(System.currentTimeMillis() - nacio) / 100 / 10f} s: terminó, completa=$completa, ${opciones().size} opciones")
            cortada = !completa
            termino = true
            cambio.update { it + 1 }
        }

        /** Avisa cada vez que hay algo nuevo, hasta que [mira] diga que no quiere más o ya no falte nada. */
        suspend fun sigue(mira: () -> Boolean) {
            miran.incrementAndGet()
            try {
                cambio.first { !mira() || termino }
            } finally {
                // Si ya nadie la mira, la búsqueda para: en un televisor lento cada sitio cuesta.
                if (miran.decrementAndGet() <= 0) alcance.launch {
                    delay(4_000L)
                    if (miran.get() <= 0) trabajo?.cancel()
                }
            }
        }
    }

    /**
     * Lo que distingue a un servidor de otro. Un mismo sitio ofrece «Voe» en latino y «Voe» en castellano: sin el
     * idioma se confundían y quedaba solo el que llegara primero.
     */
    fun clave(o: FichaServerOption): String =
        optionKeyOf(o) + "|" + (Idiomas.de(o.link) ?: Idiomas.claves(o.link.url).firstOrNull().orEmpty())

    /** Con qué calidad compite. La automática se adapta al internet: vale un poco más que una fija de 720. */
    fun calidad(l: ExtractorLink): Int = l.quality.takeIf { it in 1..4320 && it != com.lagradost.cloudstream3.utils.Qualities.Unknown.value }
        ?: if (l.type == ExtractorLinkType.M3U8 || l.type == ExtractorLinkType.DASH) 721 else 0

    /** Primero el idioma y después la calidad. */
    val orden: Comparator<ExtractorLink> = compareBy({ Idiomas.gusto(it) }, { -calidad(it) })

    private val vivas = object : LinkedHashMap<String, Busqueda>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Busqueda>?) = size > 6
    }

    fun busca(ep: ResultEpisode, pagina: LoadResponse?, obra: Obra?, deNuevo: Boolean = false): Busqueda = synchronized(vivas) {
        val k = "${ep.apiName}/${ep.id}"
        val b = vivas[k]
        if (b != null && !deNuevo && !b.vieja && !b.cortada && (!b.termino || b.opciones().isNotEmpty())) return b
        return Busqueda().also { n ->
            vivas[k] = n
            n.trabajo = alcance.launch {
                try {
                    coroutineScope {
                        launch { propio(n, ep, deNuevo) }
                        launch { ajenos(n, ep, pagina, obra) }
                    }
                    n.cierra(true)
                } finally {
                    if (!n.termino) n.cierra(false)
                }
            }
        }
    }

    /** El sitio donde se abrió la ficha: es el único que ya se sabe que la tiene. */
    private suspend fun propio(b: Busqueda, ep: ResultEpisode, deNuevo: Boolean) {
        val sitio = getApiFromNameNull(ep.apiName)?.mainUrl.orEmpty()
        cuida {
            Idiomas.oye(sitio) {
                RepoLinkGenerator(listOf(ep)).generateLinks(
                    clearCache = deNuevo,
                    sourceTypes = LOADTYPE_ALL,
                    callback = { (l, _) ->
                        if (l != null) {
                            Idiomas.anotaSuelto(sitio, l)
                            b.suma(FichaServerOption(ep.apiName, l))
                        }
                    },
                    subtitleCallback = { b.suma(it) },
                    offset = 0,
                    isCasting = false
                )
            }
        }
    }

    private suspend fun ajenos(b: Busqueda, ep: ResultEpisode, pagina: LoadResponse?, conocida: Obra?) {
        val sitios = APIHolder.apis.filter { a ->
            a.name != ep.apiName && a.supportedTypes.any { it != TvType.Live && it != TvType.NSFW }
        }.sortedBy { turno(it.name) }
        val nombre = pagina?.name ?: ep.headerName
        val obra = conocida ?: cuida { Guia.identifica(nombre, pagina?.type ?: ep.tvType, pagina?.year) }
            ?: Frases.limpia(nombre).let { (n, a) ->
                val serie = pagina !is MovieLoadResponse && ep.tvType != TvType.Movie && ep.tvType != TvType.AnimeMovie
                Obra(if (serie) "tv" else "movie", -1, n.first(), fecha = (pagina?.year ?: a)?.let { "$it-01-01" }.orEmpty())
            }
        val nombres = (cuida { Guia.nombres(obra) } ?: listOf(obra.titulo, obra.original)).filter { it.isNotBlank() }
        val alias = Donde.alias(nombres)
        val consultas = nombres.distinctBy { Frases.normal(it) }.take(3)
        val sabidas = HashMap<Int?, Boolean>()
        val candado = Mutex()
        val unica: suspend (Int?) -> Boolean = { a ->
            candado.withLock { sabidas[a] ?: Guia.unica(obra, a).also { sabidas[a] = it } }
        }
        val puertas = Semaphore(A_LA_VEZ)
        coroutineScope {
            for (api in sitios) launch {
                puertas.withPermit {
                    b.esperaTurno()
                    cuida { deSitio(b, api, obra, ep, consultas, alias, unica) }
                }
            }
        }
    }

    private suspend fun deSitio(
        b: Busqueda, api: MainAPI, obra: Obra, ep: ResultEpisode, consultas: List<String>, alias: Set<String>,
        unica: suspend (Int?) -> Boolean
    ) {
        val desde = System.currentTimeMillis()
        fun nada(porque: String) {
            Log.d(TAG, "${api.name}: $porque, ${(System.currentTimeMillis() - desde) / 100 / 10f} s")
        }

        var contesto = false
        val carta = Donde.enSitio(api, obra, consultas, alias, unica) { contesto = true }
            ?: return nada(if (contesto) "no la tiene" else "no contestó")
        val repo = APIRepository(api)
        val pagina = (withTimeoutOrNull(20_000L) { repo.load(carta.url) } as? Resource.Success)?.value
            ?: return nada("no abrió su página")
        val dato = dato(pagina, obra.serie, ep.season, ep.episode) ?: return nada("no tiene ese episodio")
        var latino = 0L
        withTimeoutOrNull(50_000L) {
            Idiomas.oye(api.mainUrl) {
                repo.loadLinks(dato, false, { b.suma(PlayerSubtitleHelper.getSubtitleData(it)) }) { l ->
                    Idiomas.anotaSuelto(api.mainUrl, l)
                    if (latino == 0L && Idiomas.esLatino(l)) latino = System.currentTimeMillis() - desde
                    b.suma(FichaServerOption(api.name, l))
                }
            }
        }
        Log.d(TAG, "${api.name}: ${(System.currentTimeMillis() - desde) / 100 / 10f} s, latino a los ${latino / 100 / 10f}")
        aprende(api.name, latino, System.currentTimeMillis() - desde)
    }

    /** Lo que se le pide al sitio para abrir esa película o ese episodio; nunca otro parecido. */
    fun dato(p: LoadResponse, serie: Boolean, temporada: Int?, episodio: Int?): String? {
        fun suyo(l: List<Episode>): String? =
            if (!serie) l.singleOrNull()?.data
            else l.firstOrNull { it.episode == episodio && (it.season ?: 1) == (temporada ?: 1) }?.data
        return when (p) {
            is MovieLoadResponse -> p.dataUrl.takeIf { !serie }
            is TvSeriesLoadResponse -> suyo(p.episodes)
            // Lo doblado primero: ahí es donde puede estar el latino.
            is AnimeLoadResponse -> listOf(DubStatus.Dubbed, DubStatus.None, DubStatus.Subbed)
                .firstNotNullOfOrNull { d -> p.episodes[d]?.let(::suyo) }
            else -> null
        }
    }

    private suspend fun <T> cuida(haz: suspend () -> T): T? = try {
        haz()
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        logError(t)
        null
    }

    // ── A quién se le pregunta primero ─────────────────────────────────────────────────────────
    private const val TURNOS = "orion_turnos"
    private const val LENTO = 15_000L

    /** Los que casi siempre tienen latino, para la primera vez. Después manda cómo le ha ido a cada uno en este equipo. */
    private val DE_ENTRADA = mapOf(
        "Cinecalidad" to 4_000, "SoloLatino" to 9_000, "Pelispedia" to 10_000, "PelisPlusHD" to 11_000,
        "Gnula (.one)" to 14_000, "FlixLatam" to 15_000, "FlixCorn" to 16_000, "VerPeliculasUltra" to 18_000, "Gnula" to 19_000
    )

    /** Cuánto se ha demorado cada sitio en dar algo en latino: al que mejor le va se le pregunta primero. */
    fun turno(sitio: String): Int = try {
        getKey<Int>(TURNOS, sitio)
    } catch (_: Throwable) {
        null
    } ?: DE_ENTRADA[sitio] ?: 30_000

    /** El que da latino se acerca a lo que se demoró; el que solo hizo esperar pierde un puesto. */
    private fun aprende(sitio: String, latino: Long, total: Long) = try {
        val t = turno(sitio)
        if (latino > 0L) setKey(TURNOS, sitio, (t * 2 + latino.toInt()) / 3)
        else if (total > LENTO) setKey(TURNOS, sitio, (t + 2_500).coerceAtMost(40_000))
        Unit
    } catch (t: Throwable) {
        logError(t)
    }
}

/**
 * Lo que se reproduce: los servidores de todos los sitios, y al pasar de episodio, los del que sigue.
 * [elegida] es el que se escogió a mano en la ficha, para el episodio [elegidaEn].
 */
internal class TodosLosSitios(
    episodios: List<ResultEpisode>,
    val page: LoadResponse?,
    val obra: Obra?,
    val elegida: FichaServerOption? = null,
    private val elegidaEn: Int? = null,
) : VideoGenerator<ResultEpisode>(episodios) {
    override val hasCache = true
    override val canSkipLoading = true
    override fun getId(index: Int): Int? = videos.getOrNull(index)?.id

    /** El escogido a mano, mientras se esté viendo el episodio para el que se escogió. */
    fun elegidaPara(id: Int?): FichaServerOption? = elegida?.takeIf { id != null && id == elegidaEn }

    private val porEpisodio = java.util.concurrent.ConcurrentHashMap<Int, Servidores.Busqueda>()

    /** La de ese episodio: cerca del final ya se está buscando también la del que sigue. */
    fun busquedaPara(id: Int?): Servidores.Busqueda? = id?.let { porEpisodio[it] }

    override suspend fun generateLinks(
        clearCache: Boolean,
        sourceTypes: Set<ExtractorLinkType>,
        callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
        subtitleCallback: (SubtitleData) -> Unit,
        offset: Int,
        isCasting: Boolean
    ): Boolean {
        val ep = videos.getOrNull(offset) ?: return false
        val b = Servidores.busca(ep, page, obra, clearCache)
        porEpisodio[ep.id] = b
        val dados = HashSet<String>()
        val textos = HashSet<String>()
        // Si la búsqueda es la misma que mostró la ficha, el escogido sale de una.
        b.sigue {
            for (o in b.opciones()) if (o.link.type in sourceTypes && dados.add(o.link.url)) callback(o.link to null)
            for (s in b.subtitulos()) if (textos.add(s.url)) subtitleCallback(s)
            true
        }
        return dados.isNotEmpty()
    }
}
