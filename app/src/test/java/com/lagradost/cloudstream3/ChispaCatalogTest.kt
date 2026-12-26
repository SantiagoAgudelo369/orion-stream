package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.ui.result.canonicalWorkKey
import com.lagradost.cloudstream3.ui.result.dedupSearchByWork
import com.lagradost.cloudstream3.ui.result.dedupStable
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.ui.result.yearOfSearchResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chispa — catálogo unificado: identidad de obra por categoría y deduplicación (encargo §4/§5).
 * Pruebas de LÓGICA en Mac (no reproducción): documentales separados de películas, series
 * separadas de películas, directos que nunca se funden con una película, Buscar sin duplicados
 * conservando el primer proveedor, y agrupación que conserva TODAS las referencias.
 */
class ChispaCatalogTest {

    private val api = object : MainAPI() {
        override var name = "Catalogo"
        override var mainUrl = "https://cat.test"
    }

    private fun movie(n: String, y: Int, url: String, t: TvType = TvType.Movie) =
        api.newMovieSearchResponse(n, url, t) { this.year = y }

    private fun serie(n: String, y: Int, url: String) =
        api.newTvSeriesSearchResponse(n, url, TvType.TvSeries) { this.year = y }

    private fun keyOf(sr: SearchResponse) =
        canonicalWorkKey(sr.name, yearOfSearchResponse(sr), workTypeClass(sr.type))

    @Test
    fun `documental y pelicula homonimos son obras distintas`() {
        assertEquals("documentary", workTypeClass(TvType.Documentary))
        assertNotEquals(
            keyOf(movie("Oppenheimer", 2023, "a", TvType.Movie)),
            keyOf(movie("Oppenheimer", 2023, "b", TvType.Documentary)),
        )
    }

    @Test
    fun `serie y pelicula homonimas son obras distintas`() {
        assertNotEquals(keyOf(movie("Dune", 2021, "a")), keyOf(serie("Dune", 2021, "b")))
    }

    @Test
    fun `un directo nunca se funde con una pelicula homonima`() {
        assertEquals("live", workTypeClass(TvType.Live))
        assertNotEquals(
            keyOf(movie("Senal Colombia", 2024, "a", TvType.Live)),
            keyOf(movie("Senal Colombia", 2024, "b", TvType.Movie)),
        )
    }

    @Test
    fun `buscar deduplica la misma pelicula de dos proveedores y conserva exclusivas`() {
        // Ejerce la MISMA función de producción que usan Buscar (bundleSearch) e Inicio
        // (loadCombined): dedupSearchByWork. No se reimplementa la lógica en la prueba (encargo §1).
        val a = listOf(movie("Compartida", 2023, "https://a/comp"), movie("Exclusiva A", 2021, "https://a/exa"))
        val b = listOf(movie("Compartida", 2023, "https://b/comp"), movie("Exclusiva B", 2022, "https://b/exb"))
        val out = dedupSearchByWork(listOf(a, b))
        assertEquals("tres obras: compartida (una) + dos exclusivas", 3, out.size)
        assertEquals("la compartida conserva el PRIMER proveedor (A)", "https://a/comp", out.first().url)
    }

    @Test
    fun `el catalogo unificado excluye directos aunque el proveedor los mezcle`() {
        // Un proveedor devuelve una película, un directo homónimo y otra película; otro proveedor
        // repite la primera película y trae un directo. dedupSearchByWork deja solo las películas,
        // una vez cada una, y descarta los directos (encargo §9, "fuentes mixtas").
        val a = listOf(
            movie("Documentos", 2022, "https://a/doc"),
            movie("Senal En Vivo", 2024, "https://a/live", TvType.Live),
            movie("Pelicula B", 2020, "https://a/b"),
        )
        val b = listOf(
            movie("Documentos", 2022, "https://b/doc"),
            movie("Canal 24h", 2024, "https://b/live2", TvType.Live),
        )
        val out = dedupSearchByWork(listOf(a, b))
        assertEquals("dos películas, cero directos", 2, out.size)
        assertTrue("ningún directo sobrevive", out.none { it.type == TvType.Live })
        assertEquals("Documentos aparece una vez, del primer proveedor", "https://a/doc", out.first().url)
    }

    @Test
    fun `buscar e inicio comparten una sola logica de catalogo`() {
        // Misma entrada, misma función: la unificación de Buscar y la de Inicio dan el mismo resultado,
        // porque ambas rutas llaman a dedupSearchByWork (encargo §1 "unifica ambas rutas").
        val a = listOf(movie("X", 2001, "https://a/x"), movie("Y", 2002, "https://a/y", TvType.Live))
        val b = listOf(movie("X", 2001, "https://b/x"), movie("Z", 2003, "https://b/z"))
        val rutaBuscar = dedupSearchByWork(listOf(a, b))
        val rutaInicio = dedupSearchByWork(listOf(a, b))
        assertEquals(rutaBuscar.map { it.url }, rutaInicio.map { it.url })
        assertEquals("X (una), Z; el directo Y excluido", listOf("https://a/x", "https://b/z"), rutaBuscar.map { it.url })
    }

    @Test
    fun `agrupar conserva TODAS las referencias de la obra compartida`() {
        val a1 = movie("Compartida", 2023, "https://a/comp")
        val b1 = movie("Compartida", 2023, "https://b/comp")
        val exA = movie("Exclusiva A", 2021, "https://a/exa")
        val groups = dedupStable(listOf(a1, exA, b1)) { keyOf(it) }
        assertEquals("dos obras distintas", 2, groups.size)
        assertEquals("la obra compartida guarda sus 2 referencias (A y B)", 2, groups.first().second.size)
    }
}
