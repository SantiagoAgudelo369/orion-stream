package com.lagradost.cloudstream3.ui.search

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.ui.result.dedupSearchByWork
import com.lagradost.cloudstream3.ui.result.normalizeWorkTitle
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKeys
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.debugAssert
import com.lagradost.cloudstream3.mvvm.debugWarning
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext


data class ExpandableSearchList(
    var list: List<SearchResponse>, var currentPage: Int, var hasNext: Boolean,
)

const val SEARCH_HISTORY_KEY = "search_history"

// Chispa §1 · mensajes que distinguen los estados de la búsqueda: no confundir "sin resultados"
// (al menos un proveedor respondió, pero sin coincidencias) con "sin proveedores" (ninguno activo)
// ni con "error de red". Una IP de Cloudflare no es prueba de bloqueo: eso llega como Success.
const val SEARCH_NO_PROVIDERS =
    "No hay proveedores compatibles activados. Actívalos en Ajustes › Proveedores."
const val SEARCH_NETWORK_ERROR =
    "Sin conexión con las fuentes. Revisa tu red e inténtalo de nuevo."
const val SEARCH_GENERIC_ERROR =
    "Las fuentes no respondieron. Inténtalo de nuevo."

class SearchViewModel : ViewModel() {
    private val _searchResponse: MutableLiveData<Resource<ExpandableSearchList>> =
        MutableLiveData()
    val searchResponse: LiveData<Resource<ExpandableSearchList>> get() = _searchResponse

    private val _currentSearch: MutableLiveData<Map<String, ExpandableSearchList>> =
        MutableLiveData()
    val currentSearch: LiveData<Map<String, ExpandableSearchList>> get() = _currentSearch

    private val _currentHistory: MutableLiveData<List<SearchHistoryItem>> = MutableLiveData()
    val currentHistory: LiveData<List<SearchHistoryItem>> get() = _currentHistory

    private val _searchSuggestions: MutableLiveData<List<String>> = MutableLiveData()
    val searchSuggestions: LiveData<List<String>> get() = _searchSuggestions

    private var suggestionJob: Job? = null

    private var repos = apis.withLock { apis.map { APIRepository(it) } }

    fun clearSearch() {
        _searchResponse.postValue(Resource.Success(ExpandableSearchList(emptyList(), 0, false)))
        _currentSearch.postValue(emptyMap())
        synchronized(expandableSearches) { expandableSearches.clear() }
    }

    var lastQuery: String? = null

    /** Save which providers can searched again and which search result page they are on.
     * Maps provider name to search list.
     * @see [HomeViewModel.expandable] */
    private val expandableSearches: MutableMap<String, ExpandableSearchList> = mutableMapOf()

    @Volatile private var currentSearchIndex = 0
    private var onGoingSearch: Job? = null

    fun reloadRepos() {
        repos = apis.withLock { apis.map { APIRepository(it) } }
    }

    fun searchAndCancel(
        query: String,
        providersActive: Set<String> = setOf(),
        ignoreSettings: Boolean = false,
        isQuickSearch: Boolean = false,
    ) {
        currentSearchIndex++
        onGoingSearch?.cancel()
        onGoingSearch = search(query, providersActive, ignoreSettings, isQuickSearch)
    }

    fun updateHistory() = ioSafe {
        val items = getKeys("$currentAccount/$SEARCH_HISTORY_KEY")?.mapNotNull {
            getKey<SearchHistoryItem>(it)
        }?.sortedByDescending { it.searchedAt } ?: emptyList()
        _currentHistory.postValue(items)
    }

    /**
     * Fetches search suggestions with debouncing.
     * Waits 300ms before making the API call to avoid too many requests.
     * 
     * @param query The search query to get suggestions for
     */
    fun fetchSuggestions(query: String) {
        suggestionJob?.cancel()
        
        if (query.isBlank() || query.length < 2) {
            _searchSuggestions.postValue(emptyList())
            return
        }
        
        suggestionJob = ioSafe {
            delay(300) // Debounce
            val suggestions = SearchSuggestionApi.getSuggestions(query)
            _searchSuggestions.postValue(suggestions)
        }
    }

    /**
     * Clears the current search suggestions.
     */
    fun clearSuggestions() {
        suggestionJob?.cancel()
        _searchSuggestions.postValue(emptyList())
    }

    private val lock: MutableSet<String> = mutableSetOf()

    // ExpandableHomepageList because the home adapter is reused in the search fragment
    suspend fun expandAndReturn(name: String): HomeViewModel.ExpandableHomepageList? {
        if (lock.contains(name)) return null
        val query = lastQuery ?: return null
        val repo = repos.find { it.name == name } ?: return null

        lock += name

        expandableSearches[name]?.let { current ->
            debugAssert({ !current.hasNext }) {
                "Expand called when not needed"
            }

            val nextPage = current.currentPage + 1
            val next = repo.search(query, nextPage)
            if (next is Resource.Success) {
                val nextValue = next.value
                expandableSearches[name]?.apply {
                    this.hasNext = nextValue.hasNext
                    this.currentPage = nextPage

                    debugWarning({ nextValue.items.any { outer -> this.list.any { it.url == outer.url } } }) {
                        "Expanded search contained an item that was previously already in the list.\nQuery = $query, ${nextValue.items} = ${this.list}"
                    }

                    // just to be sure we are not adding the same shit for some reason
                    // Avoids weird behavior in the recyclerview by recreating the list
                    this.list = (this.list + nextValue.items).distinctBy { it.url }
                } ?: debugWarning {
                    "Expanded an item not in search load named $name, current list is ${expandableSearches.keys}"
                }
            } else {
                current.hasNext = false
            }

            _searchResponse.postValue(Resource.Success(bundleSearch(expandableSearches)))
            _currentSearch.postValue(expandableSearches)
        }

        lock -= name

        val item = expandableSearches[name] ?: return null
        return HomeViewModel.ExpandableHomepageList(
            HomePageList(name, item.list),
            item.currentPage,
            item.hasNext
        )
    }

    private fun bundleSearch(lists: Map<String, ExpandableSearchList>): ExpandableSearchList {
        // Una carátula por obra (encargo §5): deduplica la misma película/serie de varios proveedores
        // conservando el primero que la trajo, y excluye directos aunque un proveedor los mezcle (§9).
        // Es la MISMA función que usa Inicio (dedupSearchByWork), así ambas rutas quedan unificadas por
        // una sola lógica, probada en Mac sin reimplementarla. La ficha reúne luego TODOS los orígenes.
        val raw = dedupSearchByWork(lists.values.map { it.list })
        // A provider may omit the year while another states it. Merge only if
        // the same normalized title and kind have exactly one known year.
        val names = raw.map { it ->
            normalizeWorkTitle(it.name) to com.lagradost.cloudstream3.ui.result.workTypeClass(it.type)
        }
        val years = raw.map { com.lagradost.cloudstream3.ui.result.yearOfSearchResponse(it) }
        val known = HashMap<Pair<String,String>,Int>()
        names.forEachIndexed { index, key ->
            val year = years[index]
            if (key.first.isNotBlank() && year != null && year > 0) {
                val previous = known[key]
                known[key] = if (previous == null || previous == year) year else -1
            }
        }
        val unified = raw.filterIndexed { index, _ ->
            val y = years[index]
            y != null && y > 0 || (known[names[index]] ?: -1) <= 0
        }
        // Four stable buckets keep relevance order without repeatedly normalizing each
        // title during sorting. This path runs for every batch of provider results.
        val q = normalizeWorkTitle(lastQuery ?: "")
        val ordered = if (q.isBlank()) unified else {
            val groups = List(4) { ArrayList<SearchResponse>() }
            unified.forEach { sr ->
                val t = normalizeWorkTitle(sr.name)
                val rank = when {
                    t == q -> 0
                    t.startsWith(q) -> 1
                    t.contains(q) -> 2
                    else -> 3
                }
                groups[rank].add(sr)
            }
            groups.flatten()
        }
        return ExpandableSearchList(ordered, 1, false)
    }

    private fun search(
        query: String,
        providersActive: Set<String>,
        ignoreSettings: Boolean = false,
        isQuickSearch: Boolean = false,
    ) =
        viewModelScope.launchSafe {
            val currentIndex = currentSearchIndex
            if (query.length <= 1) {
                clearSearch()
                return@launchSafe
            }

            if (!isQuickSearch) {
                val key = query.hashCode().toString()
                setKey(
                    "$currentAccount/$SEARCH_HISTORY_KEY",
                    key,
                    SearchHistoryItem(
                        searchedAt = System.currentTimeMillis(),
                        searchText = query,
                        type = emptyList(), // TODO implement tv type
                        key = key,
                    )
                )
            }

            _searchResponse.postValue(Resource.Loading())
            _currentSearch.postValue(emptyMap())
            synchronized(expandableSearches) { expandableSearches.clear() }

            lastQuery = query

            withContext(Dispatchers.IO) { // This interrupts UI otherwise
                val active = repos.filter { a ->
                    (ignoreSettings || (providersActive.isEmpty() || providersActive.contains(a.name))) && (!isQuickSearch || a.hasQuickSearch)
                }

                // §1: AUSENCIA DE PROVEEDORES — ningún proveedor compatible/activo. Es distinto de
                // "sin resultados"; se informa como fallo con mensaje propio, no como lista vacía.
                if (active.isEmpty()) {
                    if (currentSearchIndex == currentIndex) {
                        _searchResponse.postValue(Resource.Failure(false, SEARCH_NO_PROVIDERS))
                    }
                    return@withContext
                }

                val outcomes = active.amap { a -> // Parallel
                    val search = if (isQuickSearch) a.quickSearch(query) else a.search(query, 1)
                    if (currentSearchIndex != currentIndex) return@amap null
                    if (search is Resource.Success) {
                        val searchValue = search.value
                        // amap corre los proveedores en paralelo; la copia se toma bajo candado para
                        // leerla sin choque de hilos (evita ConcurrentModificationException).
                        val snapshot = synchronized(expandableSearches) {
                            if (currentSearchIndex != currentIndex) return@amap null
                            expandableSearches[a.name] =
                                ExpandableSearchList(searchValue.items, 1, searchValue.hasNext)
                            LinkedHashMap(expandableSearches)
                        }
                        _currentSearch.postValue(snapshot)
                        // Chispa (punto 3): la rejilla unificada se llena a medida que responde cada
                        // proveedor, sin esperar al más lento. El guard de arriba ya cortó si entró una
                        // búsqueda nueva, así no se mezclan resultados de búsquedas anteriores.
                        val aggregate = bundleSearch(snapshot)
                        synchronized(expandableSearches) {
                            if (currentSearchIndex == currentIndex && snapshot.size == expandableSearches.size) {
                                _searchResponse.postValue(Resource.Success(aggregate))
                            }
                        }
                    }
                    search
                }

                if (currentSearchIndex != currentIndex) return@withContext // this should prevent rewrite of existing data bug

                val finalSnapshot = synchronized(expandableSearches) { LinkedHashMap(expandableSearches) }
                _currentSearch.postValue(finalSnapshot)

                val responded = outcomes.filterNotNull()
                val okCount = responded.count { it is Resource.Success }
                val failures = responded.filterIsInstance<Resource.Failure>()

                when {
                    // §1: ERROR — nadie respondió bien y hubo fallos reales del proveedor. Solo se
                    // marca "sin conexión" si TODOS fueron error de red; una IP de Cloudflare NO es
                    // prueba de bloqueo (eso llega como Success, no como Failure).
                    okCount == 0 && failures.isNotEmpty() -> {
                        val allNetwork = failures.all { it.isNetworkError }
                        _searchResponse.postValue(
                            Resource.Failure(
                                allNetwork,
                                if (allNetwork) SEARCH_NETWORK_ERROR
                                else failures.firstOrNull()?.errorString?.takeIf { it.isNotBlank() }
                                    ?: SEARCH_GENERIC_ERROR
                            )
                        )
                    }
                    // §1: CERO RESULTADOS o CON resultados — al menos un proveedor respondió bien;
                    // bundleSearch puede dar lista vacía (sin resultados) o con ítems.
                    else -> _searchResponse.postValue(Resource.Success(bundleSearch(finalSnapshot)))
                }
            }
        }
}
