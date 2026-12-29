package com.lagradost.cloudstream3.orion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import org.json.JSONObject
import org.junit.Test

/** Que cada título diga lo que es, y que lo nuevo diga desde cuándo. */
class ClasesTest {
    private val hoy = "2026-12-27"

    private fun peli(vararg g: Int, minutos: Int = 100, titulo: String = "Una", idioma: String = "en") =
        Obra("movie", 1, titulo, generoIds = g.toList(), minutos = minutos, idioma = idioma)

    private fun serie(vararg g: Int, forma: String = "Scripted", episodios: Int = 8, acabada: Boolean = false, idioma: String = "en") =
        Obra("tv", 2, "Otra", generoIds = g.toList(), forma = forma, episodios = episodios, acabada = acabada, idioma = idioma)

    @Test
    fun loQueLaGuiaGuardaComoSerieYNoLoEs() {
        assertEquals("Serie", serie(18).clase)
        assertEquals("Miniserie", serie(18, forma = "Miniseries").clase)
        assertEquals("Programa", serie(35, forma = "Talk Show").clase)
        assertEquals("Programa", serie(forma = "Reality").clase)
        assertEquals("Programa", serie(10764, forma = "").clase)
        assertEquals("Noticias", serie(10763, forma = "News").clase)
        assertEquals("Docuserie", serie(99, forma = "Documentary").clase)
        assertEquals("Docuserie", serie(99, forma = "Miniseries").clase)
        assertEquals("Novela", serie(10766, 18).clase)
        assertEquals("Especial", serie(18, episodios = 1, acabada = true).clase)
        // Apenas ha salido el primero: sigue siendo una serie.
        assertEquals("Serie", serie(18, episodios = 1).clase)
        assertEquals("Anime", serie(16, 10759, idioma = "ja").clase)
        assertEquals("Serie", serie(16, 35).clase)
    }

    @Test
    fun loQueLaGuiaGuardaComoPeliculaYNoLoEs() {
        assertEquals("Película", peli(28).clase)
        assertEquals("Documental", peli(99, 36).clase)
        assertEquals("Concierto", peli(10402).clase)
        // Un musical tiene más géneros.
        assertEquals("Película", peli(10402, 18).clase)
        assertEquals("Evento", peli(28, titulo = "WWE Survivor Series: WarGames 2026").clase)
        assertEquals("Película", peli(18, titulo = "Ufceda").clase)
        assertEquals("Corto", peli(16, minutos = 12).clase)
        assertEquals("Película", peli(16, minutos = 0).clase)
        assertEquals("Anime", peli(16, idioma = "ja").clase)
    }

    @Test
    fun unaFichaGuardadaAntesTambienDiceQueEs() {
        val vieja = Obra("tv", 3, "Secreto", generos = listOf("telerrealidad"))
        assertEquals("Programa", vieja.clase)
        assertEquals(emptyList<String>(), vieja.temas)
        assertEquals(listOf("drama"), Obra("tv", 3, "X", generos = listOf("drama", "documental")).temas)
    }

    @Test
    fun lasFechasSeDicenComoHablaLaGente() {
        assertEquals("Hoy", Frases.hace("2026-12-27", hoy))
        assertEquals("Ayer", Frases.hace("2026-12-26", hoy))
        assertEquals("Hace 3 días", Frases.hace("2026-12-24", hoy))
        assertEquals("Hace 6 días", Frases.hace("2026-12-21", hoy))
        assertEquals("18 dic", Frases.hace("2026-12-18", hoy))
        assertEquals("", Frases.hace("", hoy))
        assertEquals("el 2 de enero", Frases.haceLargo("2026-01-02", hoy))
        assertEquals("Oct 2026", Frases.mesAnio("2026-10-05"))
        assertEquals(31, Frases.diasEntre("2026-12-27", "2027-01-27"))
        assertNull(Frases.diasEntre("2026", hoy))
    }

    @Test
    fun loNuevoSeDiceUnaVezYSoloSiLoEs() {
        val p = peli(28).copy(fecha = "2026-11-02", sala = "2026-11-02")
        assertEquals("Salió hace 3 días", p.copy(casa = "2026-12-24").novedad(hoy))
        assertEquals("Salió el 17 de noviembre", p.copy(casa = "2026-11-17").novedad(hoy))
        assertEquals("Todavía en cines", p.novedad(hoy))
        assertEquals("Todavía en cines", p.copy(casa = "2027-01-10").novedad(hoy))
        assertNull(p.copy(sala = "2025-10-02").novedad(hoy))
        assertNull(p.copy(casa = "2026-05-01").novedad(hoy))

        val s = serie(18).copy(fecha = "2020-01-01", ultimoT = 3, ultimoE = 8, ultimoDia = "2026-12-26", estrenoT = "2026-11-01")
        assertEquals("Episodio nuevo ayer", s.novedad(hoy))
        assertEquals("Temporada 3 nueva", s.copy(estrenoT = "2026-12-20").novedad(hoy))
        assertEquals("Estreno hace 4 días", s.copy(fecha = "2026-12-23", ultimoT = 1, estrenoT = "2026-12-23").novedad(hoy))
        assertNull(s.copy(ultimoDia = "2026-11-26").novedad(hoy))
    }

    @Test
    fun loDeDebajoDeCadaCaratula() {
        val s = serie(18).copy(ultimoT = 2, ultimoE = 8, ultimoDia = "2026-12-26", estrenoT = "2026-11-01")
        assertEquals("T2 E8, ayer", Guia.pie("nuevo-episodios", s, hoy))
        assertEquals("Temporada 2", Guia.pie("nuevo-episodios", s.copy(estrenoT = "2026-12-20"), hoy))
        assertEquals("Hace 2 días", Guia.pie("nuevo-cine", peli(28).copy(casa = "2026-12-25"), hoy))
        assertEquals("Programa", Guia.pie("netflix-series", serie(forma = "Reality"), hoy))
        assertEquals("", Guia.pie("netflix-series", serie(18), hoy))
        assertEquals("Miniserie", Guia.pie("hoy", serie(forma = "Miniseries"), hoy))
    }

    @Test
    fun laPeliculaEsNuevaDesdeQueSePuedeVerEnCasa() {
        // Estuvo en cines en octubre, volvió a cines en diciembre y en España salió a alquiler antes que en México.
        val j = JSONObject(
            """{"results":[
            {"iso_3166_1":"MX","release_dates":[{"type":3,"release_date":"2026-10-02T00:00:00.000Z"},{"type":4,"release_date":"2026-12-20T00:00:00.000Z"}]},
            {"iso_3166_1":"ES","release_dates":[{"type":1,"release_date":"2026-09-01T00:00:00.000Z"},{"type":3,"release_date":"2026-10-09T00:00:00.000Z"},{"type":4,"release_date":"2026-12-18T00:00:00.000Z"}]},
            {"iso_3166_1":"US","release_dates":[{"type":3,"release_date":"2026-12-25T00:00:00.000Z"}]}]}"""
        )
        assertEquals("2026-10-02" to "2026-12-18", Guia.estrenos(j))
        assertEquals("" to "", Guia.estrenos(null))
    }

    @Test
    fun deUnaSerieSeSabeSuUltimoEpisodio() {
        val o = Guia.conSerie(
            Obra("tv", 9, "Serie"), JSONObject(
                """{"type":"Scripted","status":"Returning Series","number_of_seasons":3,"number_of_episodes":24,
                "last_episode_to_air":{"season_number":3,"episode_number":2,"air_date":"2026-12-26"},
                "seasons":[{"season_number":0,"air_date":"2019-01-01"},{"season_number":3,"air_date":"2026-12-19"}]}"""
            )
        )
        assertEquals("Serie", o.clase)
        assertEquals("Temporada 3 nueva", o.novedad(hoy))
        assertFalse(o.acabada)
        // Lo que se guarda en el equipo vuelve igual.
        assertEquals(o, Obra.de(JSONObject(o.json().toString())))
    }

    @Test
    fun elMismoNombreEscritoUnPocoDistinto() {
        fun casi(a: String, b: String) = Frases.casi(Frases.normal(a), Frases.normal(b))
        assertTrue(casi("Avatar: Aang, El último Maestro Aire", "Avatar Aang: El último maestro del aire"))
        assertFalse(casi("Avatar: Fuego y ceniza", "Avatar Aang: El último maestro del aire"))
        assertFalse(casi("El rey león", "El rey león 2"))
        assertFalse(casi("Carrie", "Carrie 2"))
        assertFalse(casi("La casa de papel: Corea", "La casa de papel: Berlín"))
    }

    @Test
    fun loQueYaEstaPuestoNoSeRepiteCuandoSigueLaGuia() {
        val u = Union()
        val o = peli(28).copy(fecha = "2026-10-02")
        u.agrega(o)
        assertNull(u.agrega(o.copy(titulo = "Una, en español")))
    }

    @Test
    fun unaDetrasDeOtraSinPerderNinguna() = kotlinx.coroutines.runBlocking {
        fun de(vararg ids: Int) = object : Fuente {
            private val l = ArrayDeque(ids.toList().chunked(2))
            override val fin get() = l.isEmpty()
            override suspend fun mas() = l.removeFirst().map { peli(28).copy(id = it, titulo = "T$it", fecha = "20$it-01-01") }
        }

        val u = Union()
        val f = EnFila(listOf(de(11, 12, 13), de(14, 11, 15, 13)))
        val salen = ArrayList<Int>()
        while (!f.fin) f.mas().forEach { o -> if (u.agrega(o) != null) salen += o.id }
        assertEquals(listOf(11, 12, 13, 14, 15), salen)
        val sinTrece = EnFila(listOf(de(13, 14))) { it.id != 13 }
        assertEquals(listOf(14), sinTrece.mas().map { it.id })
        assertTrue(sinTrece.fin)
    }

    @Test
    fun laDeUnSitioQueSeConfirmoNoSaleDosVeces() {
        val u = Union()
        val api = object : MainAPI() {
            override var name = "Sitio"
        }
        val deSitio = u.agrega(api.newMovieSearchResponse("El camino largo", "http://x/1", TvType.TvSeries, false))!!
        // Con la pantalla quieta la guía dijo cuál era; después esa misma llega por la guía.
        val o = peli(28).copy(titulo = "El camino largo", fecha = "2015-03-01")
        deSitio.obra = o
        assertNull(u.agrega(o))
        // Otra que se llama igual sigue saliendo.
        assertTrue(u.agrega(o.copy(id = 77, fecha = "1980-01-01")) != null)
    }

    @Test
    fun sinFechaDeSalidaNoSeAseguraQueSigaEnCines() {
        val p = peli(28).copy(sala = "2026-12-01")
        assertTrue(p.enCines(hoy))
        assertFalse(p.copy(sala = "2026-07-01").enCines(hoy))
        assertFalse(p.copy(servicio = "Netflix").enCines(hoy))
        assertTrue(p.copy(sala = "2026-08-01", casa = "2027-01-05").enCines(hoy))
    }
}
