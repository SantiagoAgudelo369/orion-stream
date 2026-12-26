package com.lagradost.cloudstream3.ui.home

import android.os.Build
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.CloudStreamApp.Companion.context
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.chispa.TrendingRanking
import com.lagradost.cloudstream3.chispa.OrbitGuide
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.APIRepository.Companion.noneApi
import com.lagradost.cloudstream3.ui.APIRepository.Companion.randomApi
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_FOCUSED
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.ui.search.SearchHelper
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.addProgramsToContinueWatching
import com.lagradost.cloudstream3.utils.AppContextUtils.filterHomePageListByFilmQuality
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.canonicalWorkKey
import com.lagradost.cloudstream3.ui.result.isLiveSearchResponse
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.ui.result.yearOfSearchResponse
import com.lagradost.cloudstream3.utils.AppContextUtils.filterProviderByPreferredMedia
import com.lagradost.cloudstream3.utils.AppContextUtils.filterSearchResultByFilmQuality
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE_BACKUP
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.DataStoreHelper.deleteAllResumeStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getAllResumeStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getAllWatchStateIds
import com.lagradost.cloudstream3.utils.DataStoreHelper.getBookmarkedData
import com.lagradost.cloudstream3.utils.DataStoreHelper.getCurrentAccount
import com.lagradost.cloudstream3.utils.DataStoreHelper.getLastWatched
import com.lagradost.cloudstream3.utils.DataStoreHelper.getResultWatchState
import com.lagradost.cloudstream3.utils.DataStoreHelper.getViewPos
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.EnumSet
import java.util.concurrent.CopyOnWriteArrayList

class HomeViewModel : ViewModel() {
    companion object {
        suspend fun getResumeWatching(): List<DataStoreHelper.ResumeWatchingResult>? {
            val resumeWatching = withContext(Dispatchers.IO) {
                getAllResumeStateIds()?.mapNotNull { id ->
                    getLastWatched(id)
                }?.sortedBy { -it.updateTime }
            }
            val resumeWatchingResult = withContext(Dispatchers.IO) {
                resumeWatching?.mapNotNull { resume ->
                    val headerCache = getKey<DownloadObjects.DownloadHeaderCached>(
                        DOWNLOAD_HEADER_CACHE,
                        resume.parentId.toString()
                    )

                    val data = if (headerCache == null) {
                        // We store resume watching data in download header cache
                        // Because downloads automatically pruned outdated download headers we
                        // removed resume watching data. We should restore the data for affected users.
                        val oldData = getKey<DownloadObjects.DownloadHeaderCached>(
                            DOWNLOAD_HEADER_CACHE_BACKUP,
                            resume.parentId.toString()
                        ) ?: return@mapNotNull null

                        // Restore data
                        setKey(DOWNLOAD_HEADER_CACHE, resume.parentId.toString(), oldData)
                        oldData
                    } else {
                        headerCache
                    }

                    val watchPos = getViewPos(resume.episodeId)

                    DataStoreHelper.ResumeWatchingResult(
                        data.name,
                        data.url,
                        data.apiName,
                        data.type,
                        data.poster,
                        watchPos,
                        resume.episodeId,
                        resume.parentId,
                        resume.episode,
                        resume.season,
                        resume.isFromDownload
                    )
                }
            }
            // Chispa (§9): cero televisión en vivo también en el historial de "Seguir viendo".
            return resumeWatchingResult?.filter { it.type != TvType.Live }
        }
    }

    fun deleteResumeWatching() {
        deleteAllResumeStateIds()
        loadResumeWatching()
    }

    fun deleteBookmarks(list: List<SearchResponse>) {
        list.forEach { DataStoreHelper.deleteBookmarkedData(it.id) }
        loadStoredData()
    }

    var repo: APIRepository? = null

    private val _apiName = MutableLiveData<String>()
    val apiName: LiveData<String> = _apiName

    private val _currentAccount = MutableLiveData<DataStoreHelper.Account?>()
    val currentAccount: MutableLiveData<DataStoreHelper.Account?> = _currentAccount

    private val _randomItems = MutableLiveData<List<SearchResponse>?>(null)
    val randomItems: LiveData<List<SearchResponse>?> = _randomItems

    private var currentShuffledList: List<SearchResponse> = listOf()

    private fun autoloadRepo(): APIRepository {
        // Prefer the same filtered list the None/Random paths use (it excludes live TV
        // and NSFW), so an unset/removed home preference can never auto-display a
        // live-only or adult homepage. Only if that yields nothing fall back to the
        // first provider with a homepage, and finally the empty noneApi so a fresh
        // install does not crash with NoSuchElementException.
        val filtered = context?.filterProviderByPreferredMedia()?.firstOrNull { it.hasMainPage }
        return APIRepository(
            filtered ?: apis.withLock { apis.firstOrNull { it.hasMainPage } } ?: noneApi
        )
    }

    private val _availableWatchStatusTypes =
        MutableLiveData<Pair<Set<WatchType>, Set<WatchType>>>()
    val availableWatchStatusTypes: LiveData<Pair<Set<WatchType>, Set<WatchType>>> =
        _availableWatchStatusTypes
    private val _bookmarks = MutableLiveData<Pair<Boolean, List<SearchResponse>>>()
    val bookmarks: LiveData<Pair<Boolean, List<SearchResponse>>> = _bookmarks

    private val _resumeWatching = MutableLiveData<List<SearchResponse>>()
    private val _preview = MutableLiveData<Resource<Pair<Boolean, List<LoadResponse>>>>()
    private val previewResponses = CopyOnWriteArrayList<LoadResponse>()
    private val previewResponsesAdded = mutableSetOf<String>()

    val resumeWatching: LiveData<List<SearchResponse>> = _resumeWatching
    val preview: LiveData<Resource<Pair<Boolean, List<LoadResponse>>>> = _preview

    private fun loadResumeWatching() = viewModelScope.launchSafe {
        val resumeWatchingResult = getResumeWatching()
        if (isLayout(TV) && resumeWatchingResult != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ioSafe {
                // this WILL crash on non tvs, so keep this inside a try catch
                activity?.addProgramsToContinueWatching(resumeWatchingResult)
            }
        }
        resumeWatchingResult?.let {
            _resumeWatching.postValue(it)
        }
    }

    fun loadStoredData(preferredWatchStatus: Set<WatchType>?) = viewModelScope.launchSafe {
        val watchStatusIds = withContext(Dispatchers.IO) {
            getAllWatchStateIds()?.map { id ->
                Pair(id, getResultWatchState(id))
            }
        }?.distinctBy { it.first } ?: return@launchSafe

        val length = WatchType.entries.size
        val currentWatchTypes = mutableSetOf<WatchType>()

        for (watch in watchStatusIds) {
            currentWatchTypes.add(watch.second)
            if (currentWatchTypes.size >= length) {
                break
            }
        }

        currentWatchTypes.remove(WatchType.NONE)

        if (currentWatchTypes.size <= 0) {
            DataStoreHelper.homeBookmarkedList = intArrayOf()
            _availableWatchStatusTypes.postValue(setOf<WatchType>() to setOf())
            _bookmarks.postValue(Pair(false, ArrayList()))
            return@launchSafe
        }

        val watchPrefNotNull = preferredWatchStatus ?: EnumSet.of(currentWatchTypes.first())
        //if (currentWatchTypes.any { watchPrefNotNull.contains(it) }) watchPrefNotNull else listOf(currentWatchTypes.first())

        DataStoreHelper.homeBookmarkedList = watchPrefNotNull.map { it.internalId }.toIntArray()
        _availableWatchStatusTypes.postValue(

            watchPrefNotNull to
                    currentWatchTypes,

            )

        val list = withContext(Dispatchers.IO) {
            watchStatusIds.filter { watchPrefNotNull.contains(it.second) }
                .mapNotNull { getBookmarkedData(it.first) }
                .sortedBy { -it.latestUpdatedTime }
        }
        _bookmarks.postValue(Pair(true, list))
    }

    private var onGoingLoad: Job? = null
    private var isCurrentlyLoadingName: String? = null
    private fun loadAndCancel(api: MainAPI, displayName: String? = null) {
        //println("loaded ${api.name}")
        onGoingLoad?.cancel()
        // When displayName is set (the "None"/autoload fallback), report it as the
        // currently-loading name too so the dedup early-return matches the stored
        // preference and staged plugin-load events do not restart the fetch.
        isCurrentlyLoadingName = displayName ?: api.name
        onGoingLoad = load(api, displayName)
    }

    data class ExpandableHomepageList(
        var list: HomePageList,
        var currentPage: Int,
        var hasNext: Boolean,
    )

    @Volatile private var orbitUpdatedAt = 0L
    @Volatile private var orbitRows = emptyList<ExpandableHomepageList>()
    private val pageBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    // Guide refreshes never start a player, write history, or refresh the hidden screen.
    fun refreshOrbit() {
        viewModelScope.launch(Dispatchers.IO) {
            OrbitGuide.refresh()
            if (isCombinedMode && isActive) updateOrbitRows()
        }
    }

    fun renewIfDue() {
        if (!isCombinedMode || orbitUpdatedAt == 0L || isCurrentlyLoadingName != null) return
        val age = System.currentTimeMillis() - orbitUpdatedAt
        if (age !in 0L until 3L*3600000L) {
            orbitUpdatedAt = System.currentTimeMillis()
            loadAndCancel(DataStoreHelper.currentHomePage,true)
        }
    }

    private fun updateOrbitRows() {
        val available = synchronized(combinedMerge) {
            expandable.values.filterNot { filaEsAnime(it) }.flatMap { it.list.list }
        }
        val matches = OrbitGuide.match(available)
        orbitRows = matches.map { (label,rows) ->
            ExpandableHomepageList(HomePageList(label,rows),1,false)
        }
        if (available.isNotEmpty()) _page.postValue(Resource.Success(snapshotExpandable()))
    }

    private val expandable: MutableMap<String, ExpandableHomepageList> = mutableMapOf()
    private val _page =
        MutableLiveData<Resource<Map<String, ExpandableHomepageList>>>(Resource.Loading())
    val page: LiveData<Resource<Map<String, ExpandableHomepageList>>> = _page

    // ------------------------------------------------------------------
    // Chispa (encargo §5/§10): Inicio combinado de varios proveedores.
    // Estado para paginar las filas combinadas (cada proveedor su página) y candado para serializar
    // la mezcla entre hilos. isCombinedMode enruta la paginación por el camino combinado.
    // ------------------------------------------------------------------
    private var isCombinedMode: Boolean = false
    private var combinedProviders: List<MainAPI> = emptyList()
    private val combinedProviderPage: MutableMap<String, Pair<Int, Boolean>> = mutableMapOf()
    private val combinedMerge = Any()

    // Chispa (25-dic, puntos 1 y 2): fila "Tendencias ..." que encabeza el Inicio con el ranking real
    // (sin anime) y cuya etiqueta INDICA si es Colombia o global. La construye loadCombined al final.
    @Volatile
    private var destacadosRow: ExpandableHomepageList? = null

    // Chispa (punto 2): el destacado/carrusel se arma UNA sola vez y temprano (desde caché o el primer
    // grupo útil), con el ranking TMDB que corre en paralelo. Esta marca evita rearmarlo (evita el salto
    // de foco de reinsertar la fila o reordenar el héroe cuando el usuario ya está navegando).
    @Volatile
    private var destacadoHecho = false

    // Para el reporte: de dónde salió el ranking y su fecha.
    @Volatile
    var featuredFuente: TrendingRanking.Fuente = TrendingRanking.Fuente.ESTABLE
        private set

    @Volatile
    var featuredFecha: String = ""
        private set

    /** Una fila es "de anime" si su nombre lo dice o si la mayoría de sus ítems son de tipo anime. */
    private fun filaEsAnime(ex: ExpandableHomepageList): Boolean {
        val nombre = ex.list.name.lowercase()
        if (nombre.contains("anime") || nombre.contains("donghua")) return true
        val items = ex.list.list
        if (items.isEmpty()) return false
        val anime = items.count { TrendingRanking.esAnime(it.type) }
        return anime * 2 > items.size
    }

    /** Caché persistente del catálogo combinado (metadatos) para el arranque en caliente (§10). Se
     * guarda con el mapper de la app (Jackson), no expone URLs de video ni datos personales. */
    private data class CachedHomeItem(
        val apiName: String = "",
        val name: String = "",
        val url: String = "",
        val posterUrl: String? = null,
        val type: Int? = null,
        val releaseYear: Int? = null,
        val rating: Double? = null,
    )

    private data class CachedHomeRow(val name: String = "", val items: List<CachedHomeItem> = emptyList())
    private data class CachedHome(val savedAt: Long = 0L, val rows: List<CachedHomeRow> = emptyList())

    private val combinedCacheKey: String
        get() = "${DataStoreHelper.currentAccount}/chispa_combined_home"

    /**
     * Copia del catálogo para postear sin exponer el mapa mutable a la diff del adaptador.
     * Chispa (punto 1): "Tendencias ..." encabeza; las filas de ANIME van al final (siguen disponibles
     * en su categoría), así las PRIMERAS filas son películas, series y documentales. Orden estable.
     */
    private fun snapshotExpandable(): Map<String, ExpandableHomepageList> =
        synchronized(combinedMerge) {
            val destacados = destacadosRow
            val out = LinkedHashMap<String, ExpandableHomepageList>()
            if (isLayout(TV)) orbitRows.forEach { out[it.list.name] = it }
            destacados?.let { out[it.list.name] = it }
            val entradas = expandable.entries.filter { it.key != destacados?.list?.name }
            val (noAnime, anime) = entradas.partition { !filaEsAnime(it.value) }
            // Chispa (punto 1): en las filas que NO son de anime (las primeras) se apartan TAMBIÉN los
            // ítems individuales de anime de una fila mixta; el anime queda solo en sus filas (al final).
            // Se copia la fila, nunca se muta el catálogo vivo (la caché y la paginación lo siguen usando).
            noAnime.forEach { (k, v) ->
                val limpia = v.list.list.filter { !TrendingRanking.esAnime(it.type) }
                if (limpia.isNotEmpty()) {
                    out[k] = ExpandableHomepageList(v.list.copy(list=limpia),v.currentPage,v.hasNext)
                }
            }
            anime.forEach { out[it.key] = it.value }
            out
        }

    val lock: MutableSet<String> = mutableSetOf()

    suspend fun expandAndReturn(name: String): ExpandableHomepageList? {
        // Catálogo combinado (varios proveedores): la paginación pide la siguiente página a cada
        // proveedor y mezcla; el camino de un solo proveedor (repo) queda para el modo clásico.
        if (isCombinedMode) return combinedExpandAndReturn(name)
        if (lock.contains(name)) return null
        lock += name

        repo?.apply {
            waitForHomeDelay()

            expandable[name]?.let { current ->
                debugAssert({ !current.hasNext }) {
                    "Expand called when not needed"
                }

                val nextPage = current.currentPage + 1
                val next = getMainPage(nextPage, mainPage.indexOfFirst { it.name == name })
                if (next is Resource.Success) {
                    next.value.filterNotNull().forEach { main ->
                        main.items.forEach { newList ->
                            val key = newList.name
                            expandable[key]?.apply {
                                hasNext = main.hasNext
                                currentPage = nextPage

                                debugWarning({ newList.list.any { outer -> this.list.list.any { it.url == outer.url } } }) {
                                    "Expanded contained an item that was previously already in the list\n${list.name} = ${this.list.list}\n${newList.name} = ${newList.list}"
                                }

                                this.list.list += newList.list
                                this.list.list.distinctBy { it.url } // just to be sure we are not adding the same shit for some reason
                            } ?: debugWarning {
                                "Expanded an item not in main load named $key, current list is ${expandable.keys}"
                            }
                        }
                    }
                } else {
                    current.hasNext = false
                }
            }
            _page.postValue(Resource.Success(expandable))
        }

        lock -= name

        return expandable[name]
    }

    // this is soo over engineered, but idk how I can make it clean without making the main api harder to use :pensive:
    fun expand(name: String) = viewModelScope.launchSafe {
        expandAndReturn(name)
    }

    // returns the amount of items added and modifies current
    private suspend fun updatePreviewResponses(
        current: MutableList<LoadResponse>,
        alreadyAdded: MutableSet<String>,
        shuffledList: List<SearchResponse>,
        size: Int
    ): Int {
        var count = 0

        val addItems = arrayListOf<SearchResponse>()
        for (searchResponse in shuffledList) {
            if (!alreadyAdded.contains(searchResponse.url)) {
                addItems.add(searchResponse)
                previewResponsesAdded.add(searchResponse.url)
                if (++count >= size) {
                    break
                }
            }
        }

        // Chispa (§5): en Inicio combinado los destacados vienen de VARIOS proveedores, así que cada uno
        // se carga con SU proveedor (por apiName), no con el `repo` único. Antes se usaba `repo?.load`
        // para todos y los de otro proveedor lanzaban ErrorLoadingException, lo que tumbaba el preview de
        // TV y dejaba el Inicio sin filas. En modo de un solo proveedor el resultado es el mismo.
        val add = addItems.amap { searchResponse ->
            val api = getApiFromNameNull(searchResponse.apiName)
            val itemRepo = if (api != null) APIRepository(api) else repo
            try { itemRepo?.load(searchResponse.url) } catch (_: Throwable) { null }
        }.mapNotNull { if (it != null && it is Resource.Success) it.value else null }
        current.addAll(add)
        return add.size
    }

    private var addJob: Job? = null
    fun loadMoreHomeScrollResponses() {
        addJob = ioSafe {
            updatePreviewResponses(previewResponses, previewResponsesAdded, currentShuffledList, 1)
            _preview.postValue(Resource.Success((previewResponsesAdded.size < currentShuffledList.size) to previewResponses))
        }
    }

    private fun load(api: MainAPI, displayName: String? = null): Job = ioSafe {
        // Modo clásico de un solo proveedor: la paginación vuelve al camino de repo, no al combinado.
        isCombinedMode = false
        repo = //if (api != null) {
            APIRepository(api)
        //} else {
        //    autoloadRepo()
        //}

        // displayName keeps the shown source as "None" while the posters come from a
        // real provider, so the reload-provider button stays hidden and the apiFab
        // guard fires: the autoloaded fallback is never persisted as the home choice.
        _apiName.postValue(displayName ?: repo?.name)
        _randomItems.postValue(listOf())

        if (repo?.hasMainPage != true) {
            _page.postValue(Resource.Success(emptyMap()))
            _preview.postValue(Resource.Failure(false, "No homepage"))
            return@ioSafe
        }


        _page.postValue(Resource.Loading())
        _preview.postValue(Resource.Loading())
        // cancel the current preview expand as that is no longer relevant
        addJob?.cancel()

        when (val data = repo?.getMainPage(1, null)) {
            is Resource.Success -> {
                try {
                    expandable.clear()
                    data.value.forEach { home ->
                        home?.items?.forEach { list ->
                            val filteredList =
                                context?.filterHomePageListByFilmQuality(list) ?: list
                            expandable[list.name] =
                                ExpandableHomepageList(
                                    filteredList.copy(
                                        list = CopyOnWriteArrayList(
                                            filteredList.list
                                        )
                                    ), 1, home.hasNext
                                )
                        }
                    }

                    val items = data.value.mapNotNull { it?.items }.flatten()


                    previewResponses.clear()
                    previewResponsesAdded.clear()

                    //val home = data.value
                    if (items.isNotEmpty()) {
                        // Chispa (punto 1 y 2): un solo proveedor también va SIN azar y SIN anime en el
                        // carrusel. Orden estable del propio proveedor; el anime queda en sus filas.
                        val currentList =
                            items.filter { it.list.isNotEmpty() }
                                .flatMap { it.list }
                                .distinctBy { it.url }
                                .filter { !TrendingRanking.esAnime(it.type) }
                                .toList()

                        if (currentList.isNotEmpty()) {
                            val randomItems =
                                context?.filterSearchResultByFilmQuality(currentList)
                                    ?: currentList

                            updatePreviewResponses(
                                previewResponses,
                                previewResponsesAdded,
                                randomItems,
                                3
                            )

                            _randomItems.postValue(randomItems)
                            currentShuffledList = randomItems
                        }
                    }
                    if (previewResponses.isEmpty()) {
                        _preview.postValue(
                            Resource.Failure(
                                false,
                                "No homepage responses"
                            )
                        )
                    } else {
                        _preview.postValue(Resource.Success((previewResponsesAdded.size < currentShuffledList.size) to previewResponses))
                    }
                    _page.postValue(Resource.Success(expandable))
                } catch (e: Exception) {
                    _randomItems.postValue(emptyList())
                    logError(e)
                }
            }

            is Resource.Failure -> {
                @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                _page.postValue(data!!)
                @Suppress("UNNECESSARY_NOT_NULL_ASSERTION")
                _preview.postValue(data!!)
            }

            else -> Unit
        }
        isCurrentlyLoadingName = null
    }

    /**
     * Chispa (encargo §5): Inicio UNIFICADO. En vez de tomar UN solo proveedor (el viejo
     * firstUsable), arma la portada combinando la página principal de varios proveedores elegibles
     * (la misma lista que ya excluye TV en vivo y adultos) y deduplica las carátulas por identidad
     * de obra (título+año+tipo), para que la misma película no aparezca repetida. Cada carátula
     * conserva su proveedor de origen, así que al abrirla la ficha resuelve los servidores de TODOS
     * los proveedores que la tengan. Las filas combinadas no paginan (hasNext=false): ya vienen
     * nutridas por varios proveedores.
     */
    private fun loadCombined(displayName: String?): Job = ioSafe {
        val preferidos = (context?.filterProviderByPreferredMedia()
            ?.filter { it.hasMainPage } ?: emptyList())
        // §1: si el filtro de medios/idioma deja la lista vacía (ajuste estrecho), NO vaciar el
        // Inicio. Caer a TODAS las fuentes instaladas con portada que no sean TV en vivo ni NSFW,
        // así el Inicio combinado une todo lo compatible aun con una preferencia antigua.
        val base = preferidos.ifEmpty {
            apis.withLock {
                apis.filter {
                    it.hasMainPage && it.supportedTypes.any { t -> t != TvType.Live && t != TvType.NSFW }
                }
            }
        }
        // §10: rotación amplia, sin cortar en las primeras seis (el tope solo evita raspar cientos).
        val providers = base.take(20)

        if (providers.isEmpty()) {
            // Nada que combinar aún: dejar en Loading para que el retry tras cargar plugins
            // vuelva a resolver (no postear la página vacía que bloquearía el reintento).
            _page.postValue(Resource.Loading())
            _preview.postValue(Resource.Loading())
            isCurrentlyLoadingName = null
            return@ioSafe
        }

        // El proveedor base solo evita NPE en código que referencia repo; la paginación va por el
        // camino combinado (combinedExpandAndReturn), que pide a cada proveedor su siguiente página.
        repo = APIRepository(providers.first())
        _apiName.postValue(displayName ?: noneApi.name)
        addJob?.cancel()

        isCombinedMode = true
        combinedProviders = providers
        synchronized(combinedMerge) {
            expandable.clear()
            previewResponses.clear()
            previewResponsesAdded.clear()
            combinedProviderPage.clear()
            destacadosRow = null
            orbitRows = emptyList()
            destacadoHecho = false
        }

        fun workKey(sr: SearchResponse) =
            canonicalWorkKey(sr.name, yearOfSearchResponse(sr), workTypeClass(sr.type))

        // Mezcla la página de UN proveedor en las filas combinadas: deduplica por obra y EXCLUYE
        // directos aunque el proveedor los mezcle (§9). Serializada entre hilos (§6). Dice si cambió.
        fun mergePage(responses: List<HomePageResponse?>): Boolean = synchronized(combinedMerge) {
            var changed = false
            responses.forEach { home ->
                home?.items?.forEach { list ->
                    val filtered = context?.filterHomePageListByFilmQuality(list) ?: list
                    val existing = expandable[filtered.name]
                    if (existing == null) {
                        val seen = HashSet<String>()
                        val deduped = filtered.list.filter { !isLiveSearchResponse(it) && seen.add(workKey(it)) }
                        if (deduped.isNotEmpty()) {
                            expandable[filtered.name] = ExpandableHomepageList(
                                filtered.copy(list = CopyOnWriteArrayList(deduped)), 1, false
                            )
                            changed = true
                        }
                    } else {
                        val seen = HashSet<String>()
                        existing.list.list.forEach { seen.add(workKey(it)) }
                        val fresh = filtered.list.filter { !isLiveSearchResponse(it) && seen.add(workKey(it)) }
                        if (fresh.isNotEmpty()) { existing.list.list += fresh; changed = true }
                    }
                }
            }
            changed
        }

        // Chispa (punto 2): el ranking TMDB corre EN PARALELO con la carga de proveedores, así no suma
        // espera. prefetch nunca lanza (cae a null ante demora/fallo).
        orbitUpdatedAt = System.currentTimeMillis()
        val trendingJob = async { TrendingRanking.prefetch() }
        if (isLayout(TV)) launch(Dispatchers.IO) {
            OrbitGuide.refresh()
            if (isActive && isCombinedMode) updateOrbitRows()
        }

        // Chispa (punto 2): arma el destacado/carrusel. esTemprano=true lo hace UNA vez, apenas hay un
        // grupo útil (caché o el primer proveedor), sin esperar al join. esTemprano=false (al completar
        // el catálogo) lo recalcula con TODAS las fuentes y, solo si el ranking cambió (p. ej. el primer
        // grupo no tenía coincidencias y las siguientes sí), lo reemplaza EN SU LUGAR: la fila ya está en
        // posición 0 y no se reinserta, así no se mueve el foco de las filas. El anime queda fuera (la
        // unión excluye filas de anime y ordenar() filtra por tipo).
        suspend fun armarYPublicarDestacado(esTemprano: Boolean) {
            val dedupUnion = synchronized(combinedMerge) {
                val union = expandable.entries.filter { !filaEsAnime(it.value) }
                    .flatMap { it.value.list.list }
                if (union.isEmpty()) return
                // El gate temprano se reclama atómico, para que dos proveedores no lo armen a la vez.
                if (esTemprano) { if (destacadoHecho) return; destacadoHecho = true }
                val seen = HashSet<String>()
                union.filter { seen.add(workKey(it)) }
            }
            val trending = try {
                trendingJob.await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (!isActive) return
            val ranked = TrendingRanking.armar(dedupUnion, trending, TrendingRanking.fechaHoy())
            // The carousel stops when real matches end. No arbitrary padding.
            val picks = if (ranked.coincidencias>0) ranked.items.take(ranked.coincidencias) else ranked.items.take(15)
            val heroList = context?.filterSearchResultByFilmQuality(picks) ?: picks
            if (heroList.isEmpty()) return
            // La fila etiquetada lleva SOLO las coincidencias reales cuando es "Tendencias (global)";
            // en "Destacados" lleva el catálogo (sin anime) en orden estable.
            val filaItems = if (ranked.fuente == TrendingRanking.Fuente.GLOBAL)
                ranked.items.take(ranked.coincidencias) else ranked.items
            val filaFiltrada = (context?.filterSearchResultByFilmQuality(filaItems) ?: filaItems).take(60)
            // Al completar: si nada cambió respecto a lo ya mostrado, no re-postear (no toca el foco).
            if (!esTemprano && destacadoHecho && ranked.fuente == featuredFuente &&
                filaFiltrada.map { it.url } == destacadosRow?.list?.list?.map { it.url }
            ) return
            featuredFuente = ranked.fuente
            featuredFecha = ranked.fecha
            destacadoHecho = true
            destacadosRow = if (filaFiltrada.isNotEmpty()) ExpandableHomepageList(
                HomePageList(TrendingRanking.etiqueta(ranked.fuente), CopyOnWriteArrayList(filaFiltrada)),
                1, false
            ) else null
            // updatePreviewResponses es aditivo; se limpia el héroe para reconstruirlo desde cero.
            synchronized(combinedMerge) { previewResponses.clear(); previewResponsesAdded.clear() }
            updatePreviewResponses(previewResponses, previewResponsesAdded, heroList, 3)
            _randomItems.postValue(heroList)
            currentShuffledList = heroList
            _preview.postValue(Resource.Success((previewResponsesAdded.size < currentShuffledList.size) to previewResponses))
            _page.postValue(Resource.Success(snapshotExpandable()))
        }

        // Limpia el héroe anterior ANTES del arranque en caliente, para no pisar el que arme la caché.
        _preview.postValue(Resource.Loading())
        _randomItems.postValue(listOf())

        // Arranque en caliente: si hay catálogo guardado del mismo perfil, mostrarlo YA mientras se
        // refresca (§10, caché persistente de metadatos). Nunca rompe Inicio: ante cualquier error,
        // arranque en frío normal.
        val restored = restoreCachedCombined()
        _page.postValue(if (restored) Resource.Success(snapshotExpandable()) else Resource.Loading())
        // Con caché, el carrusel y "Tendencias ..." aparecen de una, sin esperar a los proveedores.
        if (restored) armarYPublicarDestacado(esTemprano = true)

        // SIN barrera awaitAll (§3): cada proveedor se pide y se MEZCLA en cuanto llega, con tope de
        // 2 consultas a la vez. Una fila aparece apenas el primer proveedor la trae; los demás la
        // nutren después (resultados parciales; no se bloquea el hilo esperando al más lento, §10-1).
        val sem = Semaphore(2)
        coroutineScope {
            providers.map { provider ->
                launch {
                    sem.withPermit {
                        if (!isActive) return@withPermit
                        val resp = try {
                            // §10: tiempo límite por proveedor; uno colgado no retiene el permiso
                            // del semáforo ni bloquea los otros (aislamiento de fallos).
                            val data = withTimeoutOrNull(15_000L) {
                                APIRepository(provider).getMainPage(1, null)
                            }
                            when (data) {
                                is Resource.Success -> data.value
                                else -> emptyList()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            emptyList()
                        }
                        synchronized(combinedMerge) {
                            combinedProviderPage[provider.name] = 2 to resp.any { it?.hasNext == true }
                        }
                        val changed = mergePage(resp)
                        if (changed && isActive) {
                            synchronized(combinedMerge) {
                                val more = combinedProviders.any { combinedProviderPage[it.name]?.second == true }
                                expandable.values.forEach { it.hasNext = more }
                            }
                            _page.postValue(Resource.Success(snapshotExpandable()))
                            // Primer grupo útil: arma el destacado/carrusel ya (una sola vez), sin
                            // esperar a los demás proveedores. El guard interno lo hace idempotente.
                            armarYPublicarDestacado(esTemprano = true)
                        }
                    }
                }
            }.forEach { it.join() }
        }

        if (!isActive) { isCurrentlyLoadingName = null; return@ioSafe }

        try {
            // Al completar el catálogo: recalcula con TODAS las fuentes y aprovecha las coincidencias de
            // las siguientes (si el primer grupo no tenía). Solo reemplaza si el ranking cambió, en el
            // mismo lugar de la fila; si nada cambió, no toca nada (no mueve el foco).
            if (isLayout(TV)) updateOrbitRows()
            armarYPublicarDestacado(esTemprano = false)

            if (previewResponses.isEmpty()) {
                _preview.postValue(Resource.Failure(false, "No homepage responses"))
            } else {
                _preview.postValue(Resource.Success((previewResponsesAdded.size < currentShuffledList.size) to previewResponses))
            }
            _page.postValue(Resource.Success(snapshotExpandable()))
            saveCachedCombined()
        } catch (_: CancellationException) {
        } catch (e: Exception) {
            _randomItems.postValue(emptyList())
            logError(e)
        }
        isCurrentlyLoadingName = null
    }

    /** Reconstruye tarjetas mínimas (título+póster) de un ítem cacheado, por su proveedor. */
    private fun CachedHomeItem.toSearchResponse(): SearchResponse? {
        val api = getApiFromNameNull(apiName) ?: return null
        val tvType = type?.let { TvType.entries.getOrNull(it) } ?: TvType.Movie
        val poster = posterUrl
        return api.newMovieSearchResponse(name, url, tvType, fix = false) {
            this.posterUrl = poster
            this.year = releaseYear
            this.score = com.lagradost.cloudstream3.Score.from10(rating)
        }
    }

    /** Carga el catálogo combinado guardado (si existe y es reciente, ≤24 h) para pintar Inicio al
     * instante. Totalmente protegido: cualquier error deja el arranque en frío normal. */
    private fun restoreCachedCombined(): Boolean {
        return try {
            val cached = getKey<CachedHome>(combinedCacheKey) ?: return false
            if (System.currentTimeMillis() - cached.savedAt > 24L * 60 * 60 * 1000) return false
            var any = false
            synchronized(combinedMerge) {
                cached.rows.forEach { row ->
                    val items = row.items.mapNotNull { it.toSearchResponse() }
                    if (items.isNotEmpty()) {
                        expandable[row.name] = ExpandableHomepageList(
                            HomePageList(row.name, CopyOnWriteArrayList(items)), 1, true
                        )
                        any = true
                    }
                }
            }
            any
        } catch (e: Exception) {
            logError(e)
            false
        }
    }

    /** Guarda el catálogo combinado (metadatos: título, póster, url, proveedor, tipo). No guarda URLs
     * de video ni datos personales. Tope de 20 filas x 30 ítems para no inflar las preferencias. */
    private fun saveCachedCombined() {
        try {
            val rows = synchronized(combinedMerge) {
                expandable.entries.take(20).map { (name, ex) ->
                    CachedHomeRow(name, ex.list.list.take(30).map {
                        CachedHomeItem(it.apiName, it.name, it.url, it.posterUrl, it.type?.ordinal, yearOfSearchResponse(it), it.score?.toDouble())
                    })
                }
            }
            if (rows.isNotEmpty()) {
                setKey(combinedCacheKey, CachedHome(System.currentTimeMillis(), rows))
            }
        } catch (e: Exception) {
            logError(e)
        }
    }

    /** Paginación del catálogo combinado (§5): pide a cada proveedor con más su siguiente página
     * (máx 2 a la vez), mezcla deduplicando por obra y excluyendo directos, y vuelve a postear. */
    private suspend fun combinedExpandAndReturn(name: String): ExpandableHomepageList? {
        // All combined rows use the same provider page counters. Serialize this path globally.
        if (!pageBusy.compareAndSet(false,true)) return synchronized(combinedMerge) { expandable[name] }
        try {
            fun workKey(sr: SearchResponse) =
                canonicalWorkKey(sr.name, yearOfSearchResponse(sr), workTypeClass(sr.type))
            val sem = Semaphore(2)
            coroutineScope {
                combinedProviders.mapNotNull { provider ->
                    val st = synchronized(combinedMerge) { combinedProviderPage[provider.name] } ?: return@mapNotNull null
                    if (!st.second) return@mapNotNull null
                    val nextPage = st.first
                    launch {
                        sem.withPermit {
                            if (!isActive) return@withPermit
                            val resp = try {
                                when (val d = withTimeoutOrNull(12000L) { APIRepository(provider).getMainPage(nextPage, null) }) {
                                    is Resource.Success -> d.value
                                    else -> emptyList()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                emptyList()
                            }
                            synchronized(combinedMerge) {
                                combinedProviderPage[provider.name] =
                                    (nextPage + 1) to resp.any { it?.hasNext == true }
                                resp.forEach { home ->
                                    home?.items?.forEach { list ->
                                        val filtered = context?.filterHomePageListByFilmQuality(list) ?: list
                                        val existing = expandable[filtered.name]
                                        if (existing != null) {
                                            val seen = HashSet<String>()
                                            existing.list.list.forEach { seen.add(workKey(it)) }
                                            val fresh = filtered.list.filter {
                                                !isLiveSearchResponse(it) && seen.add(workKey(it))
                                            }
                                            if (fresh.isNotEmpty()) existing.list.list += fresh
                                        } else {
                                            val seen = HashSet<String>()
                                            val deduped = filtered.list.filter {
                                                !isLiveSearchResponse(it) && seen.add(workKey(it))
                                            }
                                            if (deduped.isNotEmpty()) expandable[filtered.name] =
                                                ExpandableHomepageList(
                                                    filtered.copy(list = CopyOnWriteArrayList(deduped)), 1, false
                                                )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }.forEach { it.join() }
            }
            synchronized(combinedMerge) {
                val more = combinedProviders.any { combinedProviderPage[it.name]?.second == true }
                expandable.values.forEach { it.hasNext = more }
            }
            _page.postValue(Resource.Success(snapshotExpandable()))
        } catch (_: CancellationException) {
        } catch (e: Exception) {
            logError(e)
        } finally {
            pageBusy.set(false)
        }
        return expandable[name]
    }

    private fun loadCombinedAndCancel(displayName: String?) {
        onGoingLoad?.cancel()
        isCurrentlyLoadingName = displayName ?: noneApi.name
        onGoingLoad = loadCombined(displayName)
    }

    fun click(callback: SearchClickCallback) {
        if (callback.action != SEARCH_ACTION_FOCUSED) {
            SearchHelper.handleSearchClickCallback(callback)
        }
    }

    private val _popup = MutableLiveData<Pair<ExpandableHomepageList, (() -> Unit)?>?>(null)
    val popup: LiveData<Pair<ExpandableHomepageList, (() -> Unit)?>?> = _popup

    fun popup(list: ExpandableHomepageList?, deleteCallback: (() -> Unit)? = null) {
        if (list == null)
            _popup.postValue(null)
        else
            _popup.postValue(list to deleteCallback)
    }

    private fun bookmarksUpdated(unused: Boolean) {
        reloadStored()
    }

    private fun afterPluginsLoaded(forceReload: Boolean) {
        loadAndCancel(DataStoreHelper.currentHomePage, forceReload)
    }

    private fun afterMainPluginsLoaded(unused: Boolean = false) {
        loadAndCancel(DataStoreHelper.currentHomePage, false)
    }

    private fun reloadHome(unused: Boolean = false) {
        loadAndCancel(DataStoreHelper.currentHomePage, true)
    }

    private fun reloadAccount(unused: Boolean = false) {
        _currentAccount.postValue(
            getCurrentAccount()
        )
    }

    init {
        MainActivity.bookmarksUpdatedEvent += ::bookmarksUpdated
        MainActivity.afterPluginsLoadedEvent += ::afterPluginsLoaded
        MainActivity.mainPluginsLoadedEvent += ::afterMainPluginsLoaded
        MainActivity.reloadHomeEvent += ::reloadHome
        MainActivity.reloadAccountEvent += ::reloadAccount
    }

    override fun onCleared() {
        MainActivity.bookmarksUpdatedEvent -= ::bookmarksUpdated
        MainActivity.afterPluginsLoadedEvent -= ::afterPluginsLoaded
        MainActivity.mainPluginsLoadedEvent -= ::afterMainPluginsLoaded
        MainActivity.reloadHomeEvent -= ::reloadHome
        MainActivity.reloadAccountEvent -= ::reloadAccount
        super.onCleared()
    }

    fun queryTextSubmit(query: String) {
        // §1: la búsqueda desde el Inicio une TODAS las fuentes compatibles por defecto (antes
        // forzaba repo?.name, el único proveedor del Inicio). Solo respeta el filtro EXPLÍCITO de
        // Ajustes de búsqueda; si está vacío, null => QuickSearchFragment usa todas las compatibles.
        val explicitas = DataStoreHelper.searchPreferenceProviders
        QuickSearchFragment.pushSearch(
            query,
            explicitas.takeIf { it.isNotEmpty() }?.toTypedArray()
        )
    }

    fun queryTextChange(newText: String) {
        // do nothing
    }

    fun loadStoredData() {
        val list = EnumSet.noneOf(WatchType::class.java)
        DataStoreHelper.homeBookmarkedList.map { WatchType.fromInternalId(it) }.let {
            list.addAll(it)
        }
        loadStoredData(list)
    }

    fun reloadStored() {
        loadResumeWatching()
        loadStoredData()
    }

    fun click(load: LoadClickCallback) {
        loadResult(load.response.url, load.response.apiName, load.response.name, load.action)
    }

    // only save the key if it is from UI, as we don't want internal functions changing the setting
    fun loadAndCancel(
        preferredApiName: String?,
        forceReload: Boolean = true,
        fromUI: Boolean = false
    ) =
        ioSafe {
            //println("trying to load $preferredApiName")
            // Since plugins are loaded in stages this function can get called multiple times.
            // The issue with this is that the homepage may be fetched multiple times while the first request is loading
            // api?.let { expandable[it.name]?.list?.list?.isNotEmpty() } == true
            val currentPage = page.value

            // if we don't need to reload and we have a valid homepage or currently loading the same thing then return
            val currentLoading = isCurrentlyLoadingName
            if (!forceReload && (currentPage is Resource.Success && currentPage.value.isNotEmpty() || (currentLoading != null && currentLoading == preferredApiName))) {
                return@ioSafe
            }

            val api = getApiFromNameNull(preferredApiName)
            if (preferredApiName == noneApi.name) {
                // "None" is selected/stored: still show a catalog with posters by loading the
                // first usable provider (same reliable list the source picker and "Random"
                // use, already excluding live TV), but keep the user's preference as "None"
                // (never persist the autoloaded provider). If no provider is ready yet, post
                // Loading (not the empty none page) so the afterPluginsLoaded retry re-resolves
                // instead of getting locked out by the not-empty-success early return above.
                if (fromUI) {
                    DataStoreHelper.currentHomePage = noneApi.name
                    DataStoreHelper.homeApiExplicit = false
                }
                // §1: "None" SIEMPRE une (loadCombined ya cae a todas las fuentes si el filtro de
                // medios queda vacío, así nunca deja el Inicio en blanco). Si los plugins aún no
                // cargan, Loading para que el reintento de afterPluginsLoaded vuelva a resolver.
                if (PluginManager.loadedOnlinePlugins || PluginManager.isSafeMode()) {
                    loadCombinedAndCancel(displayName = noneApi.name)
                } else {
                    _page.postValue(Resource.Loading())
                }
            } else if (preferredApiName == randomApi.name) {
                // randomize the api, if none exist like if not loaded or not installed
                // then use nothing
                val validAPIs = context?.filterProviderByPreferredMedia()
                if (validAPIs.isNullOrEmpty()) {
                    loadAndCancel(noneApi)
                } else {
                    val apiRandom = validAPIs.random()
                    loadAndCancel(apiRandom)
                    if (fromUI) {
                        DataStoreHelper.currentHomePage = apiRandom.name
                        DataStoreHelper.homeApiExplicit = false
                    }
                }
            } else if (api == null) {
                // API is not found aka not loaded or removed (this also covers an unset
                // preference, where preferredApiName is null). Once plugins have loaded,
                // show an autoloaded homepage with posters instead of the empty noneApi
                // page. Nothing is persisted here, so the stored preference (None/unset or
                // the removed provider) is left untouched.
                if (PluginManager.loadedOnlinePlugins || PluginManager.isSafeMode()) {
                    // Chispa: preferencia sin resolver/removida → también Inicio combinado.
                    loadCombinedAndCancel(displayName = noneApi.name)
                } else {
                    _page.postValue(Resource.Loading())
                    if (preferredApiName != null)
                        _apiName.postValue(preferredApiName)
                }
            } else {
                // Proveedor encontrado. Si viene de una elección en Ajustes (fromUI) es un filtro
                // EXPLÍCITO: se guarda el nombre y se marca explícito; el Inicio usa ese único
                // proveedor.
                if (fromUI) {
                    DataStoreHelper.currentHomePage = api.name
                    DataStoreHelper.homeApiExplicit = true
                }
                // §1: una preferencia de proveedor que NO es explícita (heredada de una sesión
                // vieja, sin la marca) une por defecto; solo el filtro explícito de Ajustes
                // restringe a un solo proveedor.
                if (DataStoreHelper.homeApiExplicit) {
                    loadAndCancel(api)
                } else {
                    loadCombinedAndCancel(displayName = noneApi.name)
                }
            }
            reloadAccount()
        }
}