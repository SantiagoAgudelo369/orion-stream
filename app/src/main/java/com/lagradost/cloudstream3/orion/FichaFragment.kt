package com.lagradost.cloudstream3.orion

import android.app.Dialog
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.core.view.children
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.DubStatus
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.FragmentFichaBinding
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.mvvm.observeNullable
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.player.ExtractorLinkGenerator
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.result.ACTION_CLICK_DEFAULT
import com.lagradost.cloudstream3.ui.result.ACTION_DOWNLOAD_EPISODE
import com.lagradost.cloudstream3.ui.result.ACTION_PLAY_EPISODE_IN_PLAYER
import com.lagradost.cloudstream3.ui.result.ACTION_SHOW_OPTIONS
import com.lagradost.cloudstream3.ui.result.EpisodeClickEvent
import com.lagradost.cloudstream3.ui.result.EpisodeRange
import com.lagradost.cloudstream3.ui.result.FichaServerOption
import com.lagradost.cloudstream3.ui.result.ResultData
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.ResultFragment.getStoredData
import com.lagradost.cloudstream3.ui.result.ResultFragment.updateUIEvent
import com.lagradost.cloudstream3.ui.result.ResultViewModel2
import com.lagradost.cloudstream3.ui.result.ResumeWatchingStatus
import com.lagradost.cloudstream3.ui.result.ResultFragment.StoredData
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.ui.result.callback
import com.lagradost.cloudstream3.ui.result.getOptions
import com.lagradost.cloudstream3.ui.result.getTitle
import com.lagradost.cloudstream3.ui.result.getWatchProgress
import com.lagradost.cloudstream3.ui.result.languageHint
import com.lagradost.cloudstream3.ui.result.optionKeyOf
import com.lagradost.cloudstream3.utils.AppContextUtils.filterVideoProviders
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.AppContextUtils.loadCache
import com.lagradost.cloudstream3.utils.AppContextUtils.updateHasTrailers
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UiText
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Lo que la ficha recuerda mientras se ve la película y se vuelve. */
internal class FichaEstado : ViewModel() {
    var obra: Obra? = null

    /** Título de la guía que todavía no se sabe en qué sitio está. */
    var sinSitio = false
    var ninguno = false
    var verAlHallar = false
    var url = ""
    var sitio = ""
    var enPanel = false
    var accion: String? = null
    var renglon: String? = null

    /** Episodio del que se están mirando los servidores; null = lista de episodios. */
    var deEpisodio: ResultEpisode? = null

    /** Algún sitio no contestó, así que «no está» no se puede asegurar. */
    var faltaron = false
    var vista = ""
    var orden: List<String> = emptyList()
    var busqueda: Job? = null
}

class FichaFragment : BaseFragment<FragmentFichaBinding>(BindingCreator.Inflate(FragmentFichaBinding::inflate)) {
    private lateinit var modelo: ResultViewModel2
    private lateinit var estado: FichaEstado
    private var vista: FichaView? = null
    private var datos: StoredData? = null
    private var pagina: ResultData? = null
    private var suelta: ResultEpisode? = null

    /** La película. Hay sitios que la guardan como serie de un solo episodio: también vale. */
    private val peli: ResultEpisode?
        get() = suelta ?: episodios.singleOrNull()?.takeIf { esCine }

    /**
     * Es una película aunque el sitio la guarde como serie. Si trae varias entradas son sus partes o sus versiones;
     * con más de cuatro ya no es la misma obra, y manda el sitio.
     */
    private val esCine: Boolean
        get() = estado.obra?.let { o -> !o.serie && !o.soloNombre } == true && episodios.size <= 4
    private var episodios: List<ResultEpisode> = emptyList()
    private var sigue: ResumeWatchingStatus? = null
    private var servidores: Resource<List<FichaServerOption>>? = null
    private var servidoresDe: Int? = null

    /** Dónde quedó el foco mientras llegan los servidores del episodio escogido; null = no se espera nada. */
    private var esperando: String? = null
    private var cargando: Job? = null
    private var estaEn: WatchType = WatchType.NONE
    private var favorita: Boolean? = null
    private var avances: List<ExtractorLink> = emptyList()
    /** Serie y temporada a la que ya se le preguntaron los nombres. */
    private var nombrada: String? = null
    private var espera: Dialog? = null
    private var pregunta: Dialog? = null
    private var fallo: String? = null

    override fun fixLayout(view: View) = Unit

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View? {
        modelo = ViewModelProvider(this)[ResultViewModel2::class.java]
        modelo.EPISODE_RANGE_SIZE = 300
        estado = ViewModelProvider(this)[FichaEstado::class.java]
        updateUIEvent += ::actualiza
        return super.onCreateView(inflater, container, savedInstanceState)
    }

    override fun onDestroyView() {
        updateUIEvent -= ::actualiza
        activity?.detachBackPressedCallback(ATRAS)
        espera?.dismissSafe(activity)
        pregunta?.dismissSafe(activity)
        guarda()
        vista = null
        super.onDestroyView()
    }

    private fun guarda() {
        val v = vista ?: return
        estado.enPanel = v.enPanel
        estado.accion = v.accion?.que
        estado.renglon = v.renglon?.clave
    }

    @Suppress("UNUSED_PARAMETER")
    private fun actualiza(id: Int?) {
        modelo.reloadEpisodes()
        modelo.refreshResume()
    }

    private fun recarga(aFuerza: Boolean) {
        if (estado.sinSitio) {
            if (estado.ninguno || estado.busqueda == null) buscaSitio()
        } else if (cargando?.isActive != true && (!modelo.hasLoaded() || aFuerza)) carga()
    }

    override fun onResume() {
        afterPluginsLoadedEvent += ::recarga
        super.onResume()
        vista?.requestFocus()
        modelo.refreshResume()
    }

    override fun onStop() {
        afterPluginsLoadedEvent -= ::recarga
        super.onStop()
    }

    private fun carga() {
        val d = datos ?: return
        fallo = null
        // El arranque directo vale una sola vez: repetirlo abría dos reproductores, uno encima del otro.
        val arranque = d.start.takeIf { d.restart || !modelo.hasLoaded() }
        cargando = modelo.load(activity, estado.url, estado.sitio, d.showFillers, d.dubStatus, arranque)
    }

    override fun onBindingCreated(binding: FragmentFichaBinding) {
        val d = getStoredData() ?: return
        datos = d
        activity?.loadCache()
        hideKeyboard()
        val v = binding.orionFicha
        vista = v
        val nueva = estado.url.isEmpty() && !estado.sinSitio && estado.obra == null
        if (nueva) {
            estado.obra = Abrir.obraDe(arguments?.getString(OBRA)) ?: Abrir.obraDe(d.url)
            estado.url = d.url
            estado.sitio = d.apiName
            estado.sinSitio = d.url.isEmpty()
        }
        v.manos = manos
        // Una extensión pone aquí su propio botón: se usa desde «Más opciones» y no tapa la foto.
        (binding.root as ViewGroup).setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(padre: View?, hijo: View?) {
                if (hijo is Button) hijo.apply {
                    isFocusable = false
                    translationX = 6000f
                }
            }

            override fun onChildViewRemoved(padre: View?, hijo: View?) = Unit
        })
        pinta()
        completaObra()
        conecta(v)
        when {
            estado.sinSitio -> if (estado.busqueda == null) buscaSitio()
            d.restart || !modelo.hasLoaded() -> carga()
        }
        v.requestFocus()
    }

    // ── De la guía al sitio ────────────────────────────────────────────────────────────────────
    private fun buscaSitio() {
        val obra = estado.obra ?: return
        val a = activity as? MainActivity ?: return
        estado.ninguno = false
        val catalogo = ViewModelProvider(a)[HomeViewModel::class.java].page.value
            .let { (it as? Resource.Success)?.value.orEmpty() }.values.flatMap { it.list.list }
        estado.busqueda = estado.viewModelScope.launch {
            val r = Donde.enCatalogo(obra, catalogo) ?: run {
                val sitios = a.filterVideoProviders()
                val actual = DataStoreHelper.currentHomePage
                val h = Donde.busca(obra, sitios.sortedByDescending { it.name == actual }, Guia.nombres(obra))
                // Con la aplicación recién abierta los sitios siguen entrando: a los nuevos también se les pregunta.
                if (h.carta == null && a.filterVideoProviders().size > sitios.size) {
                    buscaSitio()
                    return@launch
                }
                estado.faltaron = h.faltaron
                h.carta
            }
            if (r == null) {
                estado.ninguno = true
            } else {
                estado.sinSitio = false
                estado.url = r.url
                estado.sitio = r.apiName
                Abrir.recuerda(r.url, obra)
            }
            if (view != null) {
                if (r != null) carga()
                pinta()
            }
        }
    }

    /** Reparto, y para lo que viene de un sitio, su ficha pública si se reconoce con seguridad. */
    private fun completaObra() {
        val c = context?.applicationContext ?: return
        // Al darle «Seguir» el reproductor tapa la ficha enseguida: lo que falta por saber llega igual.
        lifecycleScope.launch {
            Guia.abre(c)
            if (estado.obra == null) {
                // Android había cerrado la aplicación con esta ficha abierta: lo guardado se puede leer apenas ahora.
                estado.obra = Abrir.obraDe(arguments?.getString(OBRA)) ?: Abrir.obraDe(estado.url)
                if (estado.sinSitio) {
                    if (estado.obra == null) estado.ninguno = true else if (estado.busqueda == null) buscaSitio()
                    pinta()
                }
            }
            val o = estado.obra ?: pagina?.let { reconoce(it) } ?: return@launch
            val antes = peli
            estado.obra = Guia.conFoto(c, o)
            if (antes == null) peli?.let { modelo.resolveFichaServers(it) }
            pinta()
            nombraEpisodios()
            estado.obra = Guia.conGente(estado.obra ?: return@launch)
            pinta()
        }
    }

    /** Hay sitios que solo escriben «Capítulo 01»: el nombre, la reseña y la duración salen de la guía. */
    private fun nombraEpisodios() {
        val o = estado.obra ?: return
        val suyos = episodios
        val primero = suyos.firstOrNull() ?: return
        val t = primero.season ?: 1
        val cual = "${primero.parentId}/$t"
        if (cual == nombrada) return
        nombrada = cual
        lifecycleScope.launch {
            val c = Guia.temporada(o, t)
            if (c.isEmpty()) {
                // No contestó: a la próxima se le pregunta otra vez.
                if (cual == nombrada) nombrada = null
                return@launch
            }
            // Si el sitio trae más de los que tiene la temporada, los cuenta de otra forma.
            if (suyos.any { it.episode > 0 && it.episode !in c }) return@launch
            Episodios.guarda(primero.parentId, t, c)
            pinta()
        }
    }

    private suspend fun reconoce(p: ResultData): Obra? {
        val anio = p.yearText?.asStringNull(context)?.filter { it.isDigit() }?.take(4)?.toIntOrNull()
        return Guia.identifica(p.title, modelo.tipo(), anio)
    }

    // ── Lo que llega del sitio ─────────────────────────────────────────────────────────────────
    private fun conecta(v: FichaView) {
        observeNullable(modelo.page) { r ->
            when (r) {
                is Resource.Success -> {
                    val primera = pagina?.url != r.value.url
                    pagina = r.value
                    fallo = null
                    view?.findViewById<TextView>(R.id.result_title)?.text = r.value.title
                    view?.findViewById<TextView>(R.id.result_meta_site)?.text = estado.sitio
                    if (primera && estado.obra == null) completaObra()
                }

                is Resource.Failure -> fallo = r.errorString
                else -> Unit
            }
            pinta()
        }
        observeNullable(modelo.movie) { r ->
            suelta = (r as? Resource.Success)?.value?.second
            suelta?.let {
                modelo.resolveFichaServers(it)
                if (estado.verAlHallar) {
                    estado.verAlHallar = false
                    ver(it)
                }
            }
            pinta()
        }
        observeNullable(modelo.episodes) { r ->
            episodios = (r as? Resource.Success)?.value.orEmpty()
            if (suelta == null) peli?.let { modelo.resolveFichaServers(it) }
            nombraEpisodios()
            if (episodios.isNotEmpty() && estado.verAlHallar) {
                estado.verAlHallar = false
                porVer()?.let { ver(it) }
            }
            pinta()
        }
        observeNullable(modelo.resumeWatching) { r ->
            sigue = r
            pinta()
        }
        observeNullable(modelo.fichaServers) { r ->
            servidores = r
            pinta()
            llegaronServidores()
        }
        observe(modelo.watchStatus) { w ->
            estaEn = w
            pinta()
        }
        observeNullable(modelo.favoriteStatus) { f -> favorita = f }
        observe(modelo.seasonSelections) { pinta() }
        observe(modelo.dubSubSelections) { pinta() }
        observe(modelo.rangeSelections) { pinta() }
        observe(modelo.selectedSeasonIndex) { pinta() }
        observe(modelo.recommendations) { }
        observe(modelo.trailers) { t ->
            context?.updateHasTrailers()
            avances = if (LoadResponse.isTrailersEnabled) t.flatMap { it.mirros }.map { it.first } else emptyList()
            pinta()
        }
        observe(modelo.episodeSynopsis) { s ->
            val a = activity ?: return@observe
            modelo.releaseEpisodeSynopsis()
            Hoja(a, "Reseña", listOf(Hoja.Opcion("Cerrar") {}), nota = s.html().toString()).muestra()
        }
        observeNullable(modelo.selectPopup) { p ->
            pregunta?.dismissSafe(activity)
            pregunta = null
            val a = activity ?: return@observeNullable
            if (p == null) return@observeNullable
            var escogio = false
            pregunta = Hoja(a, p.getTitle(a).ifBlank { nombre() }, p.getOptions(a).mapIndexed { i, s ->
                Hoja.Opcion(s) {
                    escogio = true
                    p.callback(i)
                }
            }) { if (!escogio) p.callback(null) }.muestra()
        }
        observeNullable(modelo.loadedLinks) { n ->
            val a = activity ?: return@observeNullable
            if (n == null) {
                espera?.dismissSafe(activity)
                espera = null
                return@observeNullable
            }
            val h = (espera?.takeIf { it.isShowing } as? Espera) ?: Espera(a, "Buscando los enlaces") {
                espera = null
                modelo.cancelLinks()
            }.also {
                espera = it
                it.show()
            }
            h.lleva(n.linksLoaded) { modelo.skipLoading() }
        }
        v.enPanelInicial()
    }

    /** Al volver del reproductor el foco queda donde estaba. */
    private fun FichaView.enPanelInicial() {
        if (estado.enPanel) lado(true, estado.renglon)
    }

    // ── Pintar ─────────────────────────────────────────────────────────────────────────────────
    private fun texto(t: UiText?): String = t?.asStringNull(context).orEmpty().trim()
    private fun nombre() = estado.obra?.titulo ?: pagina?.title?.let { Frases.limpia(it).first.first() }
        ?: Frases.limpia(datos?.name.orEmpty()).first.first()

    private fun porVer(): ResultEpisode? {
        sigue?.result?.let { r -> return episodios.firstOrNull { it.id == r.id } ?: r }
        val ultimo = episodios.indexOfLast { it.getWatchProgress() >= .9f || it.videoWatchState == VideoWatchState.Watched }
        return episodios.getOrElse(ultimo + 1) { episodios.firstOrNull() }
    }

    private fun esSerie() = if (peli != null || esCine) false else episodios.isNotEmpty() || estado.obra?.serie == true

    private fun pinta() {
        val v = vista ?: return
        val c = context ?: return
        encabeza(v, c)
        v.acciones(acciones(), if (estado.accion != null && v.accion == null) estado.accion else null)
        val p = panel()
        v.panel(p, if (v.panel == null) estado.renglon else null)
        val enReparto = estado.vista == REPARTO && modelo.reparto().isNotEmpty()
        val dentro = enReparto || (peli == null && estado.deEpisodio != null)
        if (dentro) (activity as? MainActivity)?.attachBackPressedCallback(ATRAS) {
            if (estado.vista == REPARTO) {
                estado.vista = ""
                pinta()
            } else sueltaEpisodio()
        }
        else (activity as? MainActivity)?.detachBackPressedCallback(ATRAS)
    }

    /** Mientras se buscaban, el panel estaba vacío y el foco esperó a la izquierda: vuelve si nadie lo movió. */
    private fun llegaronServidores() {
        val v = vista ?: return
        val donde = esperando ?: return
        if (v.panel?.renglones.isNullOrEmpty()) return
        esperando = null
        if (!v.enPanel && v.accion?.que == donde) v.lado(true)
    }

    /** Otra temporada, otra versión u otro tramo: lo que se miraba a la derecha era de la lista anterior. */
    private fun aLaLista() {
        estado.deEpisodio = null
        estado.vista = ""
        esperando = null
    }

    private fun sueltaEpisodio() {
        val e = estado.deEpisodio ?: return
        estado.deEpisodio = null
        pinta()
        vista?.lado(true, "e:${e.id}")
    }

    private fun encabeza(v: FichaView, c: Context) {
        val o = estado.obra
        val p = pagina
        val gente = if (o != null) o.creditos() else emptyList()
        val encargos = ArrayList<Fotos.Encargo>()
        var clave: String? = null
        val contenido: Contenido
        if (o != null) {
            if (o.logo != null) encargos += InicioView.encargoLogo(c, o)
            if (o.foto != null) {
                clave = "f:${o.clave}:${o.foto}"
                encargos += Fotos.Encargo(clave) { Fotos.fondo(c, Fotos.url("w1280", o.foto)) }
            } else if (o.completa && o.fondos.isEmpty()) o.afiche?.let { a ->
                clave = "g:${o.clave}"
                encargos += Fotos.Encargo(clave!!) { Fotos.fondoDeAfiche(c, Fotos.url("w780", a), null) }
            }
            contenido = Contenido(
                "ficha", o.titulo, 0, DatosView.meta(o), o.resena,
                if (o.soloNombre) null else if (!o.completa) InicioView.ESPERA else InicioView.claveLogo(o), gente
            )
        } else {
            val foto = p?.posterBackgroundImage ?: p?.posterImage
            if (foto != null) {
                clave = "g:$foto"
                val cab = p?.posterHeaders
                encargos += Fotos.Encargo(clave!!) { Fotos.fondoDeSitio(c, foto, cab) }
            }
            val meta = if (p == null) emptyList() else listOf(
                texto(p.durationText), texto(p.yearText),
                Frases.junta(p.tags.take(3).map { it.trim() }), texto(p.ratingText).let { if (it.isEmpty()) "" else "Nota $it" }
            ).filter { it.isNotEmpty() }
            contenido = Contenido("ficha", nombre(), 0, meta, p?.plotText?.let { texto(it) }?.html()?.toString().orEmpty(), null)
        }
        v.encabeza(contenido, clave, encargos)
    }

    private fun guardada() = estaEn == WatchType.PLANTOWATCH || estaEn == WatchType.WATCHING || estaEn == WatchType.ONHOLD

    private fun acciones(): List<Accion> {
        val l = ArrayList<Accion>()
        val lista = Accion(LISTA, if (guardada()) "Quitar de Mi lista" else "Guardar en Mi lista")
        val hay = pagina != null
        if (estado.sinSitio || (!hay && fallo == null)) {
            if (!estado.ninguno) l += Accion(VER, "Ver", if (estado.verAlHallar) "apenas aparezca" else "")
            else {
                l += Accion(OTRA, "Buscar otra vez")
                l += Accion(BUSCA, "Buscar con otro nombre")
            }
            return l
        }
        if (fallo != null && !hay) return listOf(
            Accion(OTRA, "Intentar otra vez"), Accion(BUSCA, "Buscar en otros sitios")
        )
        if (pagina?.comingSoon == true) return listOfNotNull(lista, avances.takeIf { it.isNotEmpty() }?.let { Accion(AVANCE, "Tráiler") })
        val s = sigue
        if (peli != null) {
            if (s != null) {
                l += Accion(VER, "Seguir", s.progress?.let { Frases.reloj(it.progress * 1000L) }.orEmpty())
                l += Accion(CERO, "Desde el principio")
            } else l += Accion(VER, "Ver")
            // Guardada como serie puede traer una entrada por versión o por parte: las otras se escogen aquí.
            if (modelo.seasonSelections.value.orEmpty().size > 1) l += Accion(TEMPORADA, "Ver otra parte")
            val d = modelo.dubSubSelections.value.orEmpty()
            if (d.size > 1) l += Accion(AUDIO, "Versión", version(modelo.selectedDubStatusIndex.value?.let { d.getOrNull(it)?.second }))
            l += lista
            l += Accion(BAJA, "Descargar")
            if (avances.isNotEmpty()) l += Accion(AVANCE, "Tráiler")
        } else {
            val e = estado.deEpisodio ?: porVer()
            if (e != null) l += Accion(VER, if (s != null && e.id == porVer()?.id) "Seguir" else "Ver", capitulo(e))
            else if (texto(pagina?.noEpisodesFoundText).isEmpty()) l += Accion(VER, "Ver", if (estado.verAlHallar) "apenas aparezca" else "")
            val t = modelo.seasonSelections.value.orEmpty()
            if (t.size > 1) l += Accion(TEMPORADA, if (esCine) "Ver otra parte" else "Elegir temporada")
            val d = modelo.dubSubSelections.value.orEmpty()
            if (d.size > 1) l += Accion(AUDIO, "Versión", version(modelo.selectedDubStatusIndex.value?.let { d.getOrNull(it)?.second }))
            val r = modelo.rangeSelections.value.orEmpty()
            if (r.size > 1) l += Accion(TRAMO, "Ir a otro tramo", modelo.selectedRangeIndex.value?.let { r.getOrNull(it) }?.second?.let { tramo(it) }.orEmpty())
            l += lista
            if (e != null) l += Accion(BAJA, "Descargar", if (e.episode <= 0) "" else if (esCine) "parte ${e.episode}" else "episodio ${e.episode}")
            if (avances.isNotEmpty()) l += Accion(AVANCE, "Tráiler")
        }
        l += Accion(MAS, "Más opciones")
        return l
    }

    private fun version(d: DubStatus?) = when (d) {
        DubStatus.Dubbed -> "doblada"
        DubStatus.Subbed -> "subtitulada"
        else -> ""
    }

    private fun tramo(r: EpisodeRange) = "${r.startEpisode} a ${r.endEpisode}"

    private fun capitulo(e: ResultEpisode): String {
        val s = e.season
        if (esCine) return "parte ${e.episode}"
        return if (s != null && s > 0) "temporada $s, episodio ${e.episode}" else "episodio ${e.episode}"
    }

    private fun panel(): Panel {
        val sitios = Panel.Clase.SITIOS
        if (estado.vista == REPARTO) {
            val gente = modelo.reparto()
            if (gente.isNotEmpty()) return Panel("Reparto", gente.mapIndexed { i, (a, b) -> Renglon("r$i", a, b, "") }, Panel.Clase.GENTE)
        }
        if (estado.sinSitio) return if (estado.ninguno) Panel(
            "Dónde verla", emptyList(), sitios,
            aviso = if (estado.faltaron) "No apareció en los sitios que contestaron. Otros no respondieron: puedes buscar otra vez."
            else "Todavía no está en ninguno de tus sitios. Cuando la suban aparece aquí."
        ) else Panel("Dónde verla", emptyList(), sitios, aviso = "Buscando en tus sitios…")
        val f = fallo
        if (f != null && pagina == null) return Panel(
            "Dónde verla", emptyList(), sitios, aviso = "${estado.sitio} no respondió. Intenta otra vez en un momento."
        )
        if (pagina?.comingSoon == true) return Panel("Dónde verla", emptyList(), sitios, aviso = "Todavía no ha salido.")
        val e = estado.deEpisodio
        if (peli != null || e != null) return dondeVer(
            if (peli != null || e == null) "Dónde verla" else if (esCine) "Dónde ver la parte ${e.episode}" else "Dónde ver el episodio ${e.episode}"
        )
        if (episodios.isNotEmpty()) return Panel(
            if (esCine) "Partes" else tituloTemporada(),
            episodios.map { Episodios.renglon(it, if (esCine) "Parte" else "Episodio") }, Panel.Clase.EPISODIOS
        )
        val sin = texto(pagina?.noEpisodesFoundText)
        return Panel(
            if (esSerie()) "Episodios" else "Dónde verla", emptyList(), sitios,
            aviso = if (pagina != null && sin.isNotEmpty()) "Este sitio todavía no tiene episodios." else "Abriendo en ${estado.sitio}…"
        )
    }

    private fun tituloTemporada(): String {
        val t = modelo.seasonSelections.value.orEmpty()
        val i = modelo.selectedSeasonIndex.value ?: -1
        val s = episodios.firstOrNull()?.season
        val n = t.getOrNull(i)?.first?.let { texto(it) }
        return when {
            t.size > 1 && s != null && s > 0 -> "Temporada $s de ${t.size}"
            s != null && s > 0 -> "Temporada $s"
            !n.isNullOrEmpty() -> n
            else -> "Episodios"
        }
    }

    private fun dondeVer(titulo: String): Panel {
        val r = servidores
        val l = (r as? Resource.Success)?.value.orEmpty()
        if (l.isEmpty()) return Panel(
            titulo, emptyList(), Panel.Clase.SITIOS,
            aviso = when (r) {
                is Resource.Success -> "Ningún servidor respondió. Prueba con Buscar en otros sitios, en Más opciones."
                is Resource.Failure -> "No se pudieron revisar los servidores. Intenta otra vez."
                else -> "Buscando servidores…"
            }
        )
        val filas = l.map { o -> optionKeyOf(o) to o }
        // Lo que ya se vio no cambia de puesto bajo el foco: lo nuevo entra abajo.
        val dentro = vista?.enPanel == true
        val viejos = if (dentro) estado.orden.filter { k -> filas.any { it.first == k } } else emptyList()
        val nuevos = filas.filter { it.first !in viejos }.sortedWith(compareBy({ gusto(it.second) }, { -calidad(it.second) }))
        estado.orden = viejos + nuevos.map { it.first }
        val por = filas.toMap()
        val cuantos = if (l.size == 1) "1 opción" else "${l.size} opciones"
        return Panel(titulo, estado.orden.mapNotNull { k ->
            por[k]?.let { o ->
                val s = Sitios.servidor(o)
                Renglon(k, Sitios.idioma(o), Sitios.calidad(o), if (Frases.normal(s) == Frases.normal(o.origin)) o.origin else "${o.origin}, $s")
            }
        }, Panel.Clase.SITIOS, nota = cuantos)
    }

    private fun gusto(o: FichaServerOption) = when (languageHint(o.link)) {
        "Latino" -> 0
        "Español", "Dual" -> 1
        "Castellano" -> 2
        null -> 3
        else -> 4
    }

    private fun calidad(o: FichaServerOption) = o.link.quality.takeIf { it in 1..4320 && it != Qualities.Unknown.value }
        ?: if (o.link.type == ExtractorLinkType.M3U8) 721 else 0

    // ── Lo que hace cada botón ─────────────────────────────────────────────────────────────────
    private fun ver(e: ResultEpisode, desdeCero: Boolean = false) {
        GeneratorPlayer.desdeCero = if (desdeCero) e.id else null
        modelo.handleAction(EpisodeClickEvent(if (sigue != null) datos?.playerAction ?: ACTION_CLICK_DEFAULT else ACTION_CLICK_DEFAULT, e))
    }

    private val manos = object : FichaView.Manos {
        override fun menu() {
            (activity as? MainActivity)?.abreMenu(vista)
        }

        override fun mudo() = Unit

        override fun haz(a: Accion) {
            esperando = null
            val e = peli ?: estado.deEpisodio ?: porVer()
            when (a.que) {
                VER -> if (e != null && pagina != null) ver(e) else {
                    estado.verAlHallar = !estado.verAlHallar
                    pinta()
                }

                CERO -> e?.let { ver(it, desdeCero = true) }
                LISTA -> modelo.updateWatchStatus(if (guardada()) WatchType.NONE else WatchType.PLANTOWATCH, context)
                BAJA -> e?.let { modelo.handleAction(EpisodeClickEvent(ACTION_DOWNLOAD_EPISODE, it)) }
                AVANCE -> avance()
                TEMPORADA -> temporada()
                AUDIO -> audio()
                TRAMO -> tramos()
                OTRA -> if (estado.sinSitio) {
                    buscaSitio()
                    pinta()
                } else {
                    carga()
                    pinta()
                }

                BUSCA -> BuscarFragment.con(activity, nombre())
                MAS -> mas()
            }
        }

        override fun sostiene(a: Accion) {
            val e = peli ?: estado.deEpisodio ?: porVer() ?: return
            if (a.que == VER || a.que == CERO || a.que == BAJA) modelo.handleAction(EpisodeClickEvent(ACTION_SHOW_OPTIONS, e))
            else if (a.que == LISTA) estados() else haz(a)
        }

        override fun elige(r: Renglon) {
            if (r.clave.startsWith("e:")) {
                val e = episodios.firstOrNull { "e:${it.id}" == r.clave } ?: return
                estado.deEpisodio = e
                estado.orden = emptyList()
                // Si es el mismo de antes, su lista ya está y el modelo no la vuelve a mandar.
                if (servidoresDe != e.id) servidores = null
                servidoresDe = e.id
                modelo.resolveFichaServers(e)
                pinta()
                esperando = vista?.takeIf { !it.enPanel }?.accion?.que
                return
            }
            val o = (servidores as? Resource.Success)?.value?.firstOrNull { optionKeyOf(it) == r.clave } ?: return
            val e = estado.deEpisodio ?: peli ?: return
            guarda()
            GeneratorPlayer.desdeCero = null
            modelo.selectServer(o)
            modelo.handleAction(EpisodeClickEvent(ACTION_PLAY_EPISODE_IN_PLAYER, e))
        }

        override fun sostiene(r: Renglon) {
            val e = if (r.clave.startsWith("e:")) episodios.firstOrNull { "e:${it.id}" == r.clave } else estado.deEpisodio ?: peli
            modelo.handleAction(EpisodeClickEvent(ACTION_SHOW_OPTIONS, e ?: return))
        }
    }

    private fun avance() {
        if (avances.isEmpty()) return
        activity.navigate(
            R.id.global_to_navigation_player,
            GeneratorPlayer.newInstance(ExtractorLinkGenerator(avances, emptyList()), 0)
        )
    }

    private fun temporada() {
        val a = activity ?: return
        val t = modelo.seasonSelections.value.orEmpty()
        val aqui = modelo.selectedSeasonIndex.value ?: 0
        val cine = esCine
        Hoja(a, if (cine) "Ver otra parte" else "Elegir temporada", t.mapIndexed { i, (n, s) ->
            Hoja.Opcion(
                n?.let { texto(it) }?.takeIf { it.isNotEmpty() && !cine } ?: if (cine) "Parte ${i + 1}" else "Temporada $s", marcada = i == aqui
            ) {
                aLaLista()
                modelo.changeSeason(s)
                vista?.postDelayed({ vista?.lado(true) }, 120L)
            }
        }, aqui).muestra()
    }

    private fun audio() {
        val a = activity ?: return
        val t = modelo.dubSubSelections.value.orEmpty()
        val aqui = modelo.selectedDubStatusIndex.value ?: 0
        Hoja(a, "Versión", t.mapIndexed { i, (n, s) ->
            Hoja.Opcion(version(s).replaceFirstChar { it.uppercase() }.ifEmpty { texto(n) }, marcada = i == aqui) {
                aLaLista()
                modelo.changeDubStatus(s)
            }
        }, aqui).muestra()
    }

    private fun tramos() {
        val a = activity ?: return
        val t = modelo.rangeSelections.value.orEmpty()
        val aqui = modelo.selectedRangeIndex.value ?: 0
        Hoja(a, "Episodios", t.mapIndexed { i, (_, r) ->
            Hoja.Opcion("Del ${tramo(r).replace(" a ", " al ")}", marcada = i == aqui) {
                aLaLista()
                modelo.changeRange(r)
            }
        }, aqui).muestra()
    }

    private fun estados() {
        val a = activity ?: return
        val l = listOf(
            WatchType.WATCHING to "Viéndola", WatchType.PLANTOWATCH to "Por ver", WatchType.ONHOLD to "En pausa",
            WatchType.COMPLETED to "Ya la vi", WatchType.DROPPED to "La dejé", WatchType.NONE to "Ninguno"
        )
        val aqui = l.indexOfFirst { it.first == estaEn }.coerceAtLeast(0)
        Hoja(a, "Cómo vas con ${nombre()}", l.mapIndexed { i, (w, n) ->
            Hoja.Opcion(n, marcada = i == aqui) { modelo.updateWatchStatus(w, context) }
        }, aqui).muestra()
    }

    private fun mas() {
        val a = activity as? MainActivity ?: return
        val l = ArrayList<Hoja.Opcion>()
        val resena = (estado.obra?.resena?.takeIf { it.isNotEmpty() } ?: pagina?.plotText?.let { texto(it) }?.html()?.toString()).orEmpty()
        if (resena.length > 160) l += Hoja.Opcion("Leer la reseña completa") {
            Hoja(a, nombre(), listOf(Hoja.Opcion("Cerrar") {}), nota = resena).muestra()
        }
        if (modelo.reparto().isNotEmpty()) l += Hoja.Opcion(if (estado.vista == REPARTO) "Volver a dónde verla" else "Reparto") {
            estado.vista = if (estado.vista == REPARTO) "" else REPARTO
            pinta()
            if (estado.vista == REPARTO) vista?.lado(true)
        }
        val parecidas = modelo.recommendations.value.orEmpty()
        if (parecidas.isNotEmpty()) l += Hoja.Opcion("Parecidas") {
            Hoja(a, "Parecidas", parecidas.take(40).map { r ->
                Hoja.Opcion(Frases.limpia(r.name).first.first()) { Abrir.carta(vista ?: return@Opcion, r, null) }
            }).muestra()
        }
        favorita?.let { f ->
            l += Hoja.Opcion(if (f) "Quitar de favoritas" else "Marcar como favorita") { modelo.toggleFavoriteStatus(context) }
        }
        l += Hoja.Opcion("Cómo vas", estadoEnPalabras()) { estados() }
        (peli ?: estado.deEpisodio ?: porVer())?.let { e ->
            l += Hoja.Opcion("Descargas y reproducción", if (peli != null || e.episode <= 0) "" else if (esCine) "parte ${e.episode}" else "episodio ${e.episode}") {
                modelo.handleAction(EpisodeClickEvent(ACTION_SHOW_OPTIONS, e))
            }
        }
        (vista?.parent as? ViewGroup)?.children?.filterIsInstance<Button>()?.firstOrNull()?.let { b ->
            l += Hoja.Opcion("Agregar a una lista") { b.performClick() }
        }
        l += Hoja.Opcion("Buscar en otros sitios") { BuscarFragment.con(activity, nombre()) }
        Hoja(a, "Más opciones", l).muestra()
    }

    private fun estadoEnPalabras() = when (estaEn) {
        WatchType.WATCHING -> "viéndola"
        WatchType.PLANTOWATCH -> "por ver"
        WatchType.ONHOLD -> "en pausa"
        WatchType.COMPLETED -> "ya la vi"
        WatchType.DROPPED -> "la dejé"
        WatchType.NONE -> ""
    }

    companion object {
        const val OBRA = "orion_obra"
        private const val ATRAS = "FichaFragment"
        private const val REPARTO = "reparto"
        private const val VER = "ver"
        private const val CERO = "cero"
        private const val LISTA = "lista"
        private const val BAJA = "baja"
        private const val AVANCE = "avance"
        private const val TEMPORADA = "temporada"

        private const val AUDIO = "audio"
        private const val TRAMO = "tramo"
        private const val OTRA = "otra"
        private const val BUSCA = "busca"
        private const val MAS = "mas"
    }
}
