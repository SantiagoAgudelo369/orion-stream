package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Que Explorar llegue al último título, con una guía de mentira que pone los mismos topes que la de verdad. */
class CatalogoCompletoTest {
    private class T(
        val id: Int, val fecha: String, val idioma: String, val generos: Set<String>, val minutos: Int, val fama: Double,
        val pais: String? = null
    )

    /** 500 páginas por pregunta y, ordenado por fecha, lo que no tiene fecha queda de último. */
    private fun guia(todos: List<T>, falla: Int = 0): suspend (String, String?, Int, List<Pair<String, String>>) -> Guia.Hojeada {
        val veces = AtomicInteger()
        return { _, _, pagina, f ->
            if (falla > 0 && veces.incrementAndGet() % falla == 0) throw IOException("sin red")
            assertTrue("pidió la página $pagina", pagina in 1..Corriente.TOPE)
            val q = f.toMap()
            assertEquals("un filtro repetido se pierde: $f", f.size, q.size)
            fun rango(v: String, de: String?, a: String?) = (de == null || v >= de) && (a == null || v <= a)
            val desde = q["primary_release_date.gte"]
            val hasta = q["primary_release_date.lte"]
            val van = todos.filter { t ->
                (desde == null && hasta == null || t.fecha.isNotEmpty() && rango(t.fecha, desde, hasta)) &&
                    (q["with_original_language"]?.let { it == t.idioma } ?: true) &&
                    (q["with_genres"]?.let { it in t.generos } ?: true) &&
                    (q["without_genres"]?.split(",")?.none { it in t.generos } ?: true) &&
                    (q["with_origin_country"]?.let { it == t.pais } ?: true) &&
                    (q["with_runtime.gte"]?.let { t.minutos >= it.toInt() } ?: true) &&
                    (q["with_runtime.lte"]?.let { t.minutos <= it.toInt() } ?: true)
            }.let { l ->
                when (q["sort_by"]) {
                    "primary_release_date.desc" ->
                        l.sortedWith(compareBy<T> { it.fecha.isEmpty() }.thenByDescending { it.fecha }.thenBy { it.id })
                    "popularity.asc" -> l.sortedBy { it.fama }
                    "title.asc" -> l.sortedBy { it.id }
                    "title.desc" -> l.sortedByDescending { it.id }
                    else -> l.sortedByDescending { it.fama }
                }
            }
            Guia.Hojeada(
                van.drop((pagina - 1) * POR_PAGINA).take(POR_PAGINA).map { Obra("movie", it.id, "Título ${it.id}", fecha = it.fecha) },
                (van.size + POR_PAGINA - 1) / POR_PAGINA
            )
        }
    }

    private fun titulos(cuantos: Int, sinFecha: Int): List<T> {
        val r = Random(7)
        val generos = listOf("18", "35", "27", "28", "99", "16")
        return List(cuantos) { i ->
            // La mitad cae en un solo año, para obligar a partirlo.
            val anio = if (i % 2 == 0) 2019 else 1888 + r.nextInt(140)
            T(
                i + 1, if (i < sinFecha) "" else "%04d-%02d-%02d".format(anio, 1 + r.nextInt(12), 1 + r.nextInt(28)),
                listOf("es", "es", "es", "en", "ko", "xx")[r.nextInt(6)],
                List(r.nextInt(3)) { generos[r.nextInt(generos.size)] }.toSet(),
                listOf(0, 0, 12, 45, 80, 110)[r.nextInt(6)], r.nextDouble()
            )
        }.shuffled(r)
    }

    private fun recorre(f: Fuente): List<Obra> = runBlocking {
        val l = ArrayList<Obra>()
        var fallas = 0
        var vueltas = 0
        while (!f.fin) {
            check(++vueltas < 20_000) { "no termina" }
            try {
                l += f.mas()
            } catch (e: IOException) {
                check(++fallas < 5_000)
            }
        }
        l
    }

    @Test
    fun llegaHastaElUltimoTituloConFechaOSinElla() {
        val todos = titulos(6000, 900)
        val vistos = recorre(Corriente("movie", listOf("sort_by" to "popularity.desc"), pide = guia(todos)))
        assertEquals(todos.map { it.id }.toSet(), vistos.map { it.id }.toSet())
        assertTrue("los que no tienen fecha van de últimos", vistos.last().fecha.isEmpty())
    }

    @Test
    fun siSeCaeLaRedAMitadNoSePierdeNinguno() {
        val todos = titulos(4000, 600)
        val vistos = recorre(Corriente("movie", listOf("sort_by" to "popularity.desc"), pide = guia(todos, falla = 9)))
        assertEquals(todos.map { it.id }.toSet(), vistos.map { it.id }.toSet())
    }

    @Test
    fun sinFechaTraeSoloLosQueNoTienenYEmpiezaEnEspanol() {
        val todos = titulos(6000, 900)
        val vistos = recorre(SinFecha("movie", listOf("include_video" to "true"), guia(todos)))
        assertEquals(todos.filter { it.fecha.isEmpty() }.map { it.id }.toSet(), vistos.map { it.id }.toSet())
        assertEquals("es", todos.first { it.id == vistos.first().id }.idioma)
    }

    /** Lo que medimos en la guía de verdad: cine en inglés, sin género y con cero minutos pasa de 500 páginas. */
    @Test
    fun loQueNiPartidoCabeTambienSale() {
        val r = Random(3)
        val paises = listOf("US", "GB", "CO", "IN", "FR")
        val todos = List(4200) { i ->
            T(
                i + 1, if (i % 3 == 0) "" else "20%02d-05-%02d".format(r.nextInt(27), 1 + r.nextInt(28)), "en", emptySet(), 0,
                r.nextDouble(), if (i % 21 == 0) null else paises[r.nextInt(paises.size)]
            )
        }
        val vistos = recorre(SinFecha("movie", pide = guia(todos))).map { it.id }.toSet()
        val faltan = todos.filter { it.fecha.isEmpty() && it.id !in vistos }
        assertEquals("los que dicen de qué país son salen todos", emptyList<Int>(), faltan.filter { it.pais != null }.map { it.id })
        assertTrue("de los que no dicen el país faltan ${faltan.size}", faltan.size < 60)
        assertTrue(vistos.none { id -> todos.first { it.id == id }.fecha.isNotEmpty() })
    }

    @Test
    fun siFallaLoDeSeriesNoSePierdeLoDeCine() = runBlocking {
        val cine = titulos(1500, 100)
        val otras = titulos(1200, 80).map { T(it.id + 10_000, it.fecha, it.idioma, it.generos, it.minutos, it.fama) }
        val c = Catalogo(listOf(
            Corriente("movie", listOf("sort_by" to "popularity.desc"), pide = guia(cine, falla = 7)),
            Corriente("movie", listOf("sort_by" to "popularity.desc"), pide = guia(otras, falla = 5))
        ))
        val ambito = CoroutineScope(Dispatchers.Default)
        withTimeout(60_000) {
            while (!c.fin) {
                c.mas(ambito)
                while (c.cargando) delay(1)
            }
        }
        assertEquals((cine + otras).map { "o:movie-${it.id}" }.toSet(), c.tarjetas.map { it.clave }.toSet())
        assertEquals(cine.size + otras.size, c.tarjetas.size)
    }

    @Test
    fun loQueCabeEnUnaSolaPreguntaNoSeParte() {
        val todos = titulos(300, 40)
        val vistos = recorre(Corriente("movie", listOf("sort_by" to "popularity.desc"), pide = guia(todos)))
        assertEquals(300, vistos.size)
        assertEquals(todos.sortedByDescending { it.fama }.map { it.id }, vistos.map { it.id })
    }

    // ── Los sitios ─────────────────────────────────────────────────────────────────────────────
    private class Sitio(override var name: String, secciones: Int) : MainAPI() {
        override var mainUrl = "https://$name.invalid"
        override val hasMainPage = true
        override val mainPage = List(secciones) { MainPageData("Sección $it", "$it") }
        fun carta(nombre: String, url: String, anio: Int? = null, tipo: TvType = TvType.Movie): SearchResponse =
            newMovieSearchResponse(nombre, "$mainUrl/$url", tipo) { this.year = anio }
    }

    @Test
    fun recorreTodasLasSeccionesAunqueUnSitioFalleUnaVez() = runBlocking {
        val a = Sitio("uno", 3)
        val b = Sitio("dos", 1)
        val fallo = AtomicInteger()
        val r = Rastreo(aLaVez = 2, lee = { api, seccion, pagina ->
            if (api === b && fallo.getAndIncrement() == 0) null
            else Rastreo.Pagina(
                if (pagina > 4) emptyList()
                else List(5) { (api as Sitio).carta("Obra $seccion $pagina $it", "$seccion-$pagina-$it") }, pagina < 4
            )
        }) { listOf(a, b) }
        val todas = ArrayList<SearchResponse>()
        while (true) todas += r.despuesDe(todas.size).ifEmpty { break }
        assertEquals((3 + 1) * 4 * 5, todas.size)
        assertEquals(todas.size, todas.map { it.apiName + it.url }.toSet().size)
    }

    @Test
    fun siSeVaElInternetLosSitiosSiguenCuandoVuelve() = runBlocking {
        val a = Sitio("uno", 3)
        var red = true
        val r = Rastreo(aLaVez = 2, lee = { api, seccion, pagina ->
            if (!red) null
            else Rastreo.Pagina(List(5) { (api as Sitio).carta("Obra $seccion $pagina $it", "$seccion-$pagina-$it") }, pagina < 4)
        }, hayRed = { red }) { listOf(a) }
        val todas = ArrayList<SearchResponse>()
        todas += r.despuesDe(0)
        red = false
        repeat(5) { assertTrue(r.despuesDe(todas.size).isEmpty()) }
        assertTrue("se fue el internet, el sitio no se acabó", r.pendiente)
        red = true
        while (true) todas += r.despuesDe(todas.size).ifEmpty { break }
        assertEquals(3 * 4 * 5, todas.size)
        assertTrue(!r.pendiente)
    }

    @Test
    fun alSitioCaidoSeLeVuelveAPreguntarSiLaPersonaVuelveAEntrar() = runBlocking {
        val a = Sitio("uno", 1)
        var sirve = false
        val r = Rastreo(lee = { api, _, _ ->
            if (sirve) Rastreo.Pagina(listOf((api as Sitio).carta("Obra", "a")), false) else null
        }, hayRed = { true }) { listOf(a) }
        assertTrue(r.despuesDe(0).isEmpty())
        assertTrue("caído, pero hay internet", !r.pendiente)
        sirve = true
        assertTrue(r.despuesDe(0).isEmpty())
        r.otraVez()
        assertEquals(1, r.despuesDe(0).size)
    }

    @Test
    fun dosPeliculasQueSeLlamanIgualNoSePierden() {
        val s = Sitio("uno", 1)
        val u = Union()
        assertNotNull(u.agrega(s.carta("El rey león", "a")))
        assertNull("la primera se da por la del sitio", u.agrega(Obra("movie", 1, "El rey león", fecha = "1994-06-15")))
        assertNotNull("la otra también tiene que salir", u.agrega(Obra("movie", 2, "El rey león", fecha = "2019-07-12")))
    }

    @Test
    fun unaObraEsUnaSolaCaratulaYDosDistintasSonDos() {
        val s = Sitio("uno", 1)
        val u = Union()
        assertNotNull(u.agrega(Obra("movie", 19995, "Avatar", fecha = "2009-12-18")))
        assertNull("la misma del sitio no repite carátula", u.agrega(s.carta("Ver Avatar (2009) online", "a")))
        assertNotNull("la del 2004 es otra", u.agrega(s.carta("Avatar (2004)", "b")))
        assertNull("la misma página no entra dos veces", u.agrega(s.carta("Avatar (2004)", "b")))
        assertNotNull(u.agrega(Obra("tv", 246, "Avatar: la leyenda de Aang", fecha = "2005-02-21")))
        assertNull(u.agrega(Obra("tv", 246, "Avatar: la leyenda de Aang", fecha = "2005-02-21")))
    }

    private companion object {
        const val POR_PAGINA = 2
    }
}
