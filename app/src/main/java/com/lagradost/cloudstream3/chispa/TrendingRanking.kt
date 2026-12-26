package com.lagradost.cloudstream3.chispa

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.result.normalizeWorkTitle
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.ui.result.yearOfSearchResponse
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Chispa — ranking de PORTADA para el Inicio (encargo 25-dic, punto 2 "Tendencias reales").
 *
 * Reemplaza el azar (`shuffled()`) por un orden real y verificable:
 *   - TMDB `/trending/all/day` = tendencias GLOBALES de hoy, en el ORDEN ORIGINAL de la respuesta
 *     (no se reordena por popularity; se excluyen personas).
 *   - Se cruza con las obras del catálogo por título (local u original) + tipo + año CUANDO CONSTEN.
 *   - La etiqueta "Tendencias de hoy  ·  TMDB global" solo se usa si hay coincidencias REALES con el catálogo.
 *   - Si no coincide ninguna obra (o TMDB no responde), "Destacados" con orden DETERMINISTA del catálogo.
 * SIEMPRE excluye anime del destacado (el anime sigue en su categoría y en Buscar).
 *
 * `ordenar` es PURA (sin red ni Android) para poder probarla en JVM.
 */
object TrendingRanking {
    // Misma key pública que ya usa SearchSuggestionApi para sugerencias.
    private const val TMDB_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
    private const val TRENDING_URL = "https://api.themoviedb.org/3/trending/all/day"

    enum class Fuente { GLOBAL, ESTABLE }

    data class Resultado(
        val items: List<SearchResponse>,
        val fuente: Fuente,
        val fecha: String,
        /** Cuántas obras del catálogo coincidieron de verdad con el trending (van primeras). */
        val coincidencias: Int,
    )

    /** Una entrada del trending de TMDB ya normalizada para cruzar. */
    data class Entrada(val titulos: Set<String>, val clase: String?, val anio: Int?)

    /** Tipos que NO van en el destacado ni en las primeras filas (punto 1). */
    fun esAnime(t: TvType?): Boolean =
        t == TvType.Anime || t == TvType.AnimeMovie || t == TvType.OVA

    fun etiqueta(f: Fuente): String = when (f) {
        Fuente.GLOBAL -> "Tendencias de hoy  ·  TMDB global"
        Fuente.ESTABLE -> "Destacados"
    }

    @Serializable
    data class TmdbResp(
        @JsonProperty("results") @SerialName("results") val results: List<TmdbItem>?,
    )

    @Serializable
    data class TmdbItem(
        @JsonProperty("media_type") @SerialName("media_type") val mediaType: String?,
        @JsonProperty("title") @SerialName("title") val title: String?,
        @JsonProperty("name") @SerialName("name") val name: String?,
        @JsonProperty("original_title") @SerialName("original_title") val originalTitle: String?,
        @JsonProperty("original_name") @SerialName("original_name") val originalName: String?,
        @JsonProperty("release_date") @SerialName("release_date") val releaseDate: String?,
        @JsonProperty("first_air_date") @SerialName("first_air_date") val firstAirDate: String?,
    )

    private fun anioDe(fecha: String?): Int? =
        fecha?.take(4)?.toIntOrNull()?.takeIf { it in 1870..2100 }

    /** TMDB media_type -> clase de workTypeClass; null si no se puede afirmar el tipo. */
    private fun claseDe(mediaType: String?): String? = when (mediaType) {
        "movie" -> "movie"
        "tv" -> "tv"
        else -> null
    }

    /**
     * Trae `/trending/all/day` EN SU ORDEN ORIGINAL, sin personas. null si TMDB no da nada usable.
     */
    private suspend fun traerTrending(): List<Entrada>? = try {
        val results = app.get(
            TRENDING_URL,
            params = mapOf("api_key" to TMDB_KEY, "language" to "es-ES"),
            cacheTime = 90
        ).parsed<TmdbResp>().results.orEmpty()

        val entradas = results
            .filter { item ->
                val released = item.releaseDate ?: item.firstAirDate
                item.mediaType in listOf("tv","movie") && !released.isNullOrBlank() &&
                    released.length == 10 && released <= OrbitGuide.day()
            }
            .map { item ->
                val titulos = listOfNotNull(item.title, item.name, item.originalTitle, item.originalName)
                    .map { normalizeWorkTitle(it) }
                    .filter { it.isNotBlank() }
                    .toSet()
                Entrada(
                    titulos = titulos,
                    clase = claseDe(item.mediaType),
                    anio = anioDe(item.releaseDate ?: item.firstAirDate),
                )
            }
            .filter { it.titulos.isNotEmpty() }

        entradas.ifEmpty { null }
    } catch (e: Exception) {
        logError(e)
        null
    }

    /** ¿El tipo de la obra del catálogo es compatible con la clase del trending? "cuando conste". */
    private fun tipoCompatible(claseTrending: String?, claseObra: String): Boolean {
        if (claseTrending == null) return true          // el trending no afirma el tipo
        if (claseObra == "other") return true           // la obra no afirma el tipo
        return when (claseTrending) {
            "movie" -> claseObra == "movie" || claseObra == "documentary" || claseObra == "cartoon"
            "tv" -> claseObra == "tv" || claseObra == "cartoon"
            else -> true
        }
    }

    /** ¿Los años son compatibles? Si alguno no consta, se acepta; si constan, deben coincidir. */
    private fun anioCompatible(anioTrending: Int?, anioObra: Int?): Boolean {
        if (anioTrending == null || anioObra == null) return true
        return anioTrending == anioObra
    }

    /** Para dejar UNA sola tarjeta por entrada de TMDB: se prefiere la obra que trae carátula. */
    private fun tieneCaratula(sr: SearchResponse): Boolean = !sr.posterUrl.isNullOrBlank()

    /**
     * PURA y testeable. Devuelve el catálogo (sin anime) ordenado con las coincidencias del trending
     * primero (en el ORDEN del trending) y el resto en su orden original, más cuántas coincidieron.
     * Sin trending (null/vacío) -> catálogo sin anime en su orden original, 0 coincidencias.
     */
    fun ordenar(catalogo: List<SearchResponse>, trending: List<Entrada>?): Pair<List<SearchResponse>, Int> {
        val sinAnime = catalogo.filter { !esAnime(it.type) }
        if (trending.isNullOrEmpty()) return sinAnime to 0
        val homonyms = sinAnime.groupBy { normalizeWorkTitle(it.name) to workTypeClass(it.type) }
            .mapValues { (_, rows) -> rows.mapNotNull { yearOfSearchResponse(it) }.distinct().size }

        fun rangoDe(sr: SearchResponse): Int? {
            val titulo = normalizeWorkTitle(sr.name)
            if (titulo.isBlank()) return null
            val claseObra = workTypeClass(sr.type)
            val anioObra = yearOfSearchResponse(sr)
            if (anioObra == null && (homonyms[titulo to claseObra] ?: 0) > 1) return null
            trending.forEachIndexed { i, e ->
                if (e.titulos.contains(titulo) &&
                    tipoCompatible(e.clase, claseObra) &&
                    anioCompatible(e.anio, anioObra)
                ) return i
            }
            return null
        }

        val conRango = sinAnime.withIndex().map { (idx, sr) -> Triple(sr, rangoDe(sr), idx) }
        // UNA sola tarjeta por entrada de TMDB (arreglo 25-dic): varias obras del catálogo cruzan con la
        // MISMA entrada del trending (el mismo título en es/en, p. ej. "Avengers: Doomsday" y
        // "Vengadores: Doomsday", o la misma peli en dos proveedores). Se agrupa por esa entrada y se deja
        // una, preferible con carátula. Tipo y año ya se respetaron en rangoDe(). No se pierden fuentes: la
        // ficha reúne los proveedores por su cuenta y no se toca.
        val coinciden = conRango.filter { it.second != null }
            .groupBy { it.second!! }                 // por índice de la entrada del trending
            .entries
            .sortedBy { it.key }                     // en el ORDEN original del trending
            .map { (_, grupo) ->
                grupo.minWithOrNull(
                    compareByDescending<Triple<SearchResponse, Int?, Int>> { tieneCaratula(it.first) }
                        .thenBy { it.third }         // a igualdad, la de menor índice del catálogo
                )!!.first
            }
        val resto = conRango.filter { it.second == null }.map { it.first } // orden original estable
        return (coinciden + resto) to coinciden.size
    }

    internal fun catalogParams() = mapOf("language" to "es-MX","api_key" to TMDB_KEY)

    fun fechaHoy(): String =
        try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        } catch (_: Exception) {
            ""
        }

    /**
     * Trae el trending de TMDB por adelantado, para lanzarlo EN PARALELO con la carga de proveedores
     * (así el ranking no agrega espera al final). Nunca lanza: ante cualquier fallo o demora, null.
     */
    suspend fun prefetch(): List<Entrada>? = try {
        withTimeoutOrNull(5_000L) { traerTrending() }
    } catch (e: Exception) {
        logError(e)
        null
    }

    /**
     * Arma el Resultado a partir de un trending ya traído (o null). PURA: sin red. La usa Inicio para
     * rankear el catálogo apenas tiene el primer grupo útil, con el trending que prefetch ya resolvió.
     */
    fun armar(catalogo: List<SearchResponse>, trending: List<Entrada>?, fecha: String): Resultado {
        val (orden, coincidencias) = ordenar(catalogo, trending)
        val fuente = if (coincidencias >= 1) Fuente.GLOBAL else Fuente.ESTABLE
        return Resultado(orden, fuente, fecha, coincidencias)
    }

    /** Rankea el catálogo. Nunca lanza: ante cualquier fallo cae al orden estable sin anime. */
    suspend fun rankear(catalogo: List<SearchResponse>): Resultado {
        val hoy = fechaHoy()
        val trending = try {
            withTimeoutOrNull(5_000L) { traerTrending() }
        } catch (e: Exception) {
            logError(e)
            null
        }
        val (orden, coincidencias) = ordenar(catalogo, trending)
        val fuente = if (coincidencias >= 1) Fuente.GLOBAL else Fuente.ESTABLE
        return Resultado(orden, fuente, hoy, coincidencias)
    }
}
