package com.lagradost.cloudstream3.ui.result

import com.lagradost.cloudstream3.AnimeLoadResponse
import com.lagradost.cloudstream3.AnimeSearchResponse
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvSeriesLoadResponse
import com.lagradost.cloudstream3.TvSeriesSearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Chispa — resolución de servidores de una obra desde VARIOS proveedores (encargo §6).
 *
 * La ficha de una obra junta las opciones de todos los proveedores que tienen esa misma obra, no
 * solo el proveedor con el que se abrió. Lógica Android-free (usa MainAPI/APIRepository/APIHolder,
 * sin Context ni prefs), para poder probarla en JVM inyectando proveedores de prueba por el catálogo.
 */

/** Una opción de servidor en la ficha, con el proveedor (origen) que la resolvió. */
data class FichaServerOption(val origin: String, val link: ExtractorLink)

/** Firma de audio de un enlace: las urls de sus pistas de audio, ordenadas (vacío si no hay). */
fun audioSignatureOf(link: ExtractorLink): String =
    link.audioTracks.map { it.url }.sorted().joinToString(",")

/** Clave única de una opción: incluye el origen y el audio, para que dos opciones con el mismo
 * servidor/host/calidad pero distinto proveedor o audio NO se fundan en una. */
fun optionKeyOf(option: FichaServerOption): String =
    serverOptionKey(
        origin = option.origin,
        source = option.link.source,
        name = option.link.name,
        quality = option.link.quality,
        type = option.link.type.name,
        audioSignature = audioSignatureOf(option.link),
    )

/**
 * Pistas de idioma que algunos proveedores ponen en el nombre del enlace (idioma "si consta"), en orden: «Sub Español»
 * es una subtitulada. [whole] vale también pegado a otra palabra, como «LatinoHD». [short] solo como palabra suelta:
 * «LAT [Voe]» dice latino; «Latitude» y «cuevana.lat» no dicen nada. Los reproductores compartidos usan LAT, ESP y SUB,
 * y ellos mismos dicen que ESP es el castellano.
 */
private class LanguageClue(val label: String, whole: String, short: String? = null, labels: String? = short) {
    private val pegado = Regex(whole)
    private val suelto = palabra(whole, short)
    private val rotulo = palabra(whole, labels)
    private fun palabra(vararg formas: String?) =
        Regex("""(?<![\p{L}.])(?:${formas.filterNotNull().joinToString("|")})(?!\p{L})""")

    fun isIn(text: String, loose: Boolean) = (loose && pegado.containsMatchIn(text)) || suelto.containsMatchIn(text)

    /** En una página suelta «es», «vos» o «cast» son palabras cualquiera, no un idioma. */
    fun isInLabel(text: String) = rotulo.containsMatchIn(text)
}

private val LANGUAGE_CLUES = listOf(
    LanguageClue("Castellano", "castellano|españa", "cast?|esp|es[-_]es", "cas|esp|es[-_]es"),
    LanguageClue("Latino", "latino", "lat|latam|mx|es[-_](?:mx|la|419)"),
    LanguageClue("Subtitulado", "subtitulad[oa]s?", "subs?|vose?|jap|kor", "subs?|vose|jap|kor"),
    LanguageClue("Español", "español|espanol", "es", null),
    LanguageClue("Dual", "dual"),
    LanguageClue("Inglés", "english|inglés|ingles", "eng|ing", "eng"),
)

/** El idioma que dice un texto, o null. [loose]: también vale pegado a otra palabra. */
internal fun languageOf(text: String, loose: Boolean): String? {
    val t = text.lowercase()
    return LANGUAGE_CLUES.firstOrNull { it.isIn(t, loose) }?.label
}

/**
 * Todos los idiomas que nombra una etiqueta corta de una página: «Latino, Castellano» son dos; «Español Latino»,
 * «Español Subtitulado» y «Dual Latino» son uno.
 */
internal fun languagesIn(text: String): Set<String> {
    val t = text.lowercase()
    val all = LANGUAGE_CLUES.filter { it.isInLabel(t) }.mapTo(LinkedHashSet()) { it.label }
    if (all.any { it == "Latino" || it == "Castellano" || it == "Subtitulado" }) all -= "Español"
    if ("Subtitulado" in all) all -= "Inglés"
    if ("Latino" in all) all -= "Dual"
    return all
}

/**
 * Devuelve el idioma del enlace SI el proveedor lo nombra (no lo inventa); si no, null.
 * Primero el nombre del enlace: el de la fuente puede decir «latino» solo porque así se llama el sitio.
 */
fun languageHint(link: ExtractorLink): String? =
    languageOf(link.name, loose = true) ?: languageOf(link.source, loose = false)

/**
 * Etiqueta de una opción de servidor en la ficha (TV y móvil usan la MISMA, encargo §7): muestra en
 * campos distintos el proveedor, el servidor, la calidad y el audio, y el idioma si consta.
 *  - Calidad real cuando se conoce (1080p, 720p...).
 *  - "Auto" cuando es adaptativa (HLS/DASH): el reproductor escoge el bitrate.
 *  - "Por verificar" cuando el proveedor no declara calidad y no es adaptativa.
 */
fun fichaServerLabel(option: FichaServerOption): String {
    val link = option.link
    val name = link.name.ifBlank { link.source }.ifBlank { "Servidor" }
    val adaptive = link.type == ExtractorLinkType.M3U8 || link.type == ExtractorLinkType.DASH
    val q = link.quality
    val qualityText = when {
        adaptive && (q <= 0 || q == Qualities.Unknown.value) -> "Auto"
        q <= 0 || q == Qualities.Unknown.value -> "Por verificar"
        else -> Qualities.getStringByInt(q)
    }
    val audio = if (link.audioTracks.isNotEmpty()) " · ${link.audioTracks.size} audios" else ""
    val lang = languageHint(link)?.let { " · $it" } ?: ""
    return "${option.origin} · $name · $qualityText$audio$lang"
}

/** El año de un resultado de búsqueda vive solo en algunos subtipos. */
fun yearOfSearchResponse(r: SearchResponse): Int? = when (r) {
    is MovieSearchResponse -> r.year
    is TvSeriesSearchResponse -> r.year
    is AnimeSearchResponse -> r.year
    else -> null
}

/** Clase de tipo para agrupar la misma obra entre proveedores (que pueden rotularla distinto).
 * Mantiene separadas película, serie, anime, documental; así una peli y una serie homónimas no se unen. */
fun workTypeClass(type: TvType?): String = when (type) {
    TvType.Movie, TvType.AnimeMovie, TvType.Torrent, TvType.Video -> "movie"
    TvType.TvSeries, TvType.AsianDrama -> "tv"
    TvType.Anime, TvType.OVA -> "anime"
    TvType.Cartoon -> "cartoon"
    TvType.Documentary -> "documentary"
    TvType.Live -> "live"
    null -> "other"
    else -> type.name
}

/** Identidad de obra de un resultado de búsqueda (título normalizado + año + clase de tipo). */
fun workKeyOfSearch(sr: SearchResponse): String =
    canonicalWorkKey(sr.name, yearOfSearchResponse(sr), workTypeClass(sr.type))

/** ¿Es un directo (TV en vivo)? Se excluye del catálogo de películas/series/documentales. */
fun isLiveSearchResponse(sr: SearchResponse): Boolean = sr.type == TvType.Live

/**
 * Catálogo unificado de Inicio y Buscar (encargo §5/§9). Única fuente de verdad que usan las DOS
 * rutas: intercala los resultados de varios proveedores (round-robin, para subir arriba las
 * coincidencias) y deja UNA sola carátula por obra, conservando el PRIMER proveedor que la trajo.
 * Excluye los directos aunque un proveedor los mezcle con películas/series. La ficha luego reúne los
 * servidores de todos los orígenes que tengan la obra, así que "conservar el primero" no pierde
 * orígenes. Lógica pura: la prueba de Mac la ejerce tal cual, sin reimplementarla.
 */
fun dedupSearchByWork(
    perProvider: List<List<SearchResponse>>,
    excludeLive: Boolean = true,
): List<SearchResponse> {
    val seen = HashSet<String>()
    val out = ArrayList<SearchResponse>()
    var index = 0
    while (true) {
        var added = 0
        for (sub in perProvider) {
            if (sub.size > index) {
                added++
                val sr = sub[index]
                if (excludeLive && isLiveSearchResponse(sr)) continue
                if (seen.add(workKeyOfSearch(sr))) out.add(sr)
            }
        }
        if (added == 0) break
        index++
    }
    return out
}

/**
 * Elige el episodio que corresponde a (season, episode) entre proveedores que pueden numerar distinto.
 * Primero coincidencia de capítulo con temporada compatible (igual o nula en cualquiera de los dos);
 * si no, solo por número de capítulo; si tampoco, no empareja. Con episode nulo (o película) devuelve
 * el primero. Así una serie empareja el MISMO capítulo aunque el otro proveedor agrupe las temporadas.
 */
fun pickEpisode(episodes: List<Episode>, season: Int?, episode: Int?): Episode? {
    if (episodes.isEmpty()) return null
    if (episode == null) return episodes.first()
    episodes.firstOrNull {
        it.episode == episode && (season == null || it.season == null || it.season == season)
    }?.let { return it }
    return episodes.firstOrNull { it.episode == episode }
}

/**
 * Busca en [api] la MISMA obra (por clave canónica título+año+tipo) y devuelve el "data" de loadLinks
 * de la coincidencia, o null si ese proveedor no la tiene. Película: su dataUrl. Serie/anime: el data
 * del episodio que empareja (season, episode). Así el multi-origen ya no se limita a películas (§3).
 */
suspend fun findWorkData(
    api: MainAPI,
    title: String,
    year: Int?,
    type: TvType,
    season: Int? = null,
    episode: Int? = null,
): String? {
    val wantKey = canonicalWorkKey(title, year, workTypeClass(type))
    val results = try {
        api.search(title)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    } ?: return null
    // Encargo §4: un proveedor MIXTO (p. ej. que da películas Y canales en vivo) puede devolver una
    // entrada de TV en directo con el mismo nombre que la película. Se descartan los directos ANTES de
    // emparejar: una obra de películas/series nunca se resuelve contra un canal en vivo.
    val match = results.filterNot { isLiveSearchResponse(it) }.firstOrNull {
        canonicalWorkKey(it.name, yearOfSearchResponse(it), workTypeClass(it.type ?: type)) == wantKey
    } ?: return null
    val loaded = try {
        api.load(match.url)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }
    return when (loaded) {
        is MovieLoadResponse -> loaded.dataUrl
        is TvSeriesLoadResponse -> pickEpisode(loaded.episodes, season, episode)?.data
        is AnimeLoadResponse -> pickEpisode(loaded.episodes.values.flatten(), season, episode)?.data
        // Encargo §4: validar el CONTENIDO al resolverlo. Aunque el emparejamiento por tipo ya evita
        // cruzar una película con un directo, se rechaza explícitamente un enlace directo (Live) de un
        // proveedor mixto: en este fork el ExtractorLink no marca "Live", así que se bloquea por la obra.
        is LiveStreamLoadResponse -> null
        else -> null
    }
}

/** Resultado resumido de una resolución multi-origen (para estados e instrumentación sin datos personales). */
data class MultiOriginSummary(
    val originsTried: List<String>,
    val originsWithOptions: List<String>,
    val originsFailed: List<String>,
)

/**
 * Resuelve los servidores de una obra desde el proveedor primario (el de la ficha) MÁS los [others]
 * que tengan la misma obra, y los fusiona:
 *  - deduplicados por [optionKeyOf] (origen + servidor + calidad + tipo + audio),
 *  - en orden ESTABLE: primero el primario, luego los demás en su orden; nunca se reordena por llegada,
 *  - aislando fallos: si un origen falla o no tiene la obra, los demás siguen,
 *  - como máximo [maxConcurrent] orígenes a la vez (Semaphore).
 * Emite la lista fusionada por [onOptions] cada vez que cambia. No reordena bajo el foco: el orden lo
 * fija el origen, no el momento de respuesta.
 */
suspend fun resolveMultiOriginOptions(
    primaryApiName: String,
    primaryData: String?,
    others: List<MainAPI>,
    title: String,
    year: Int?,
    type: TvType,
    season: Int? = null,
    episode: Int? = null,
    maxConcurrent: Int = 2,
    // Semáforo COMPARTIDO (encargo §4): si el llamador lo pasa, el primario y los demás orígenes
    // compiten por los MISMOS permisos, así el tope de solicitudes a la vez es global (incluye al
    // primario). Si es null, se crea uno propio y la función limita solo a los demás (uso en pruebas).
    gate: Semaphore? = null,
    isActive: () -> Boolean = { true },
    onSubtitle: (SubtitleFile) -> Unit = {},
    onOptions: (List<FichaServerOption>) -> Unit = {},
): MultiOriginSummary = coroutineScope {
    // Orden estable de orígenes: 0 = primario, luego los demás tal como vinieron.
    val originOrder = ArrayList<String>()
    originOrder.add(primaryApiName)
    others.forEach { if (it.name != primaryApiName) originOrder.add(it.name) }

    val lock = Any()
    val perOrigin = HashMap<String, MutableList<FichaServerOption>>()
    val failed = LinkedHashSet<String>()
    val withOptions = LinkedHashSet<String>()

    // Reconstruye la lista fusionada en orden de origen y deduplicada; se llama con el lock tomado.
    fun emitLocked() {
        if (!isActive()) return
        val merged = LinkedHashMap<String, FichaServerOption>()
        for (origin in originOrder) {
            perOrigin[origin]?.forEach { opt ->
                val k = optionKeyOf(opt)
                if (!merged.containsKey(k)) merged[k] = opt
            }
        }
        onOptions(merged.values.toList())
    }

    suspend fun resolveOne(apiName: String, data: String?) {
        if (data == null) {
            synchronized(lock) { failed.add(apiName) }
            return
        }
        val api = getApiFromNameNull(apiName) ?: return
        val ok = try {
            APIRepository(api).loadLinks(
                data,
                isCasting = false,
                subtitleCallback = { if (isActive()) onSubtitle(it) },
                callback = { link ->
                    if (isActive()) {
                        synchronized(lock) {
                            perOrigin.getOrPut(apiName) { ArrayList() }.add(FichaServerOption(apiName, link))
                            withOptions.add(apiName)
                            emitLocked()
                        }
                    }
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (!ok) {
            synchronized(lock) { if (perOrigin[apiName].isNullOrEmpty()) failed.add(apiName) }
        }
    }

    // Primario primero (ya tenemos su data desde la ficha). Si primaryData es null, el primario lo
    // resuelve el llamador por su cuenta (su propio generador, que trae subtítulos y caché) y aquí
    // solo se resuelven los demás orígenes.
    if (primaryData != null) resolveOne(primaryApiName, primaryData)

    // Los demás, en paralelo con tope de concurrencia, cada uno buscando la obra en su catálogo.
    // Con gate compartido, el primario (que corre en el llamador) ya ocupa permisos del mismo semáforo.
    val sem = gate ?: Semaphore(maxConcurrent)
    others.filter { it.name != primaryApiName }.map { api ->
        launch {
            sem.withPermit {
                if (!isActive()) return@withPermit
                val data = try {
                    findWorkData(api, title, year, type, season, episode)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                resolveOne(api.name, data)
            }
        }
    }.forEach { it.join() }

    synchronized(lock) { emitLocked() }
    MultiOriginSummary(
        originsTried = originOrder,
        originsWithOptions = originOrder.filter { withOptions.contains(it) },
        originsFailed = failed.toList(),
    )
}
