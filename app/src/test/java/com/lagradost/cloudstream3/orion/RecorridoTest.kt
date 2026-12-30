package com.lagradost.cloudstream3.orion

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class RecorridoTest {
    /** Hunde la tecla [ms] milisegundos como la repite Android: a los 400 ms y después cada 50. */
    private fun hunde(p: Paso, ms: Long, sentido: Int = 1): Long {
        var va = p.toca(sentido, 1_000L, false)
        var t = 400L
        while (t <= ms) {
            va += p.toca(sentido, 1_000L + t, true)
            t += 50L
        }
        return va
    }

    @Test
    fun `un toque son diez segundos, para los dos lados`() {
        val p = Paso()
        assertEquals(10_000L, p.toca(1, 0L, false))
        assertEquals(10_000L, p.toca(1, 400L, false))
        assertEquals(-10_000L, p.toca(-1, 800L, false))
        // Tocar rápido con el dedo sigue siendo de a diez.
        assertEquals(-10_000L, p.toca(-1, 950L, false))
    }

    @Test
    fun `dejar hundida la tecla acelera de a poco`() {
        val medio = hunde(Paso(), 1_000L)
        val tres = hunde(Paso(), 3_000L)
        val seis = hunde(Paso(), 6_000L)
        val doce = hunde(Paso(), 12_000L)
        assertTrue("$medio", medio in 30_000L..60_000L)
        assertTrue("$tres", tres in 150_000L..320_000L)
        assertTrue("$seis", seis in 700_000L..1_200_000L)
        // Una película de dos horas se cruza en menos de quince segundos.
        assertTrue("$doce", doce > 3_600_000L)
    }

    @Test
    fun `un control que repite toques sueltos no se dispara`() {
        val p = Paso()
        var va = 0L
        for (i in 0 until 10) va += p.toca(1, i * 108L, false)
        assertTrue("$va", va in 40_000L..60_000L)
    }

    @Test
    fun `cambiar de lado empieza otra vez despacio`() {
        val p = Paso()
        hunde(p, 9_000L)
        assertEquals(-10_000L, p.toca(-1, 10_100L, false))
    }

    @Test
    fun `el salto se dice con palabras`() {
        assertEquals("+10 s", LineaTiempo.salto(10_000L))
        assertEquals("−1 min 20 s", LineaTiempo.salto(-80_000L))
        assertEquals("+1 h 5 min", LineaTiempo.salto(3_905_000L))
        assertEquals("", LineaTiempo.salto(0L))
    }

    @Test
    fun `a que horas termina`() {
        val b = TimeZone.getTimeZone("America/Bogota")
        val ocho = 1_798_594_200_000L // 29 dic 2026, 8:30 p. m. en Bogotá
        assertEquals("9:30 p. m.", LineaTiempo.hora(3_600_000L, ocho, b))
        assertEquals("12:15 a. m.", LineaTiempo.hora(13_500_000L, ocho, b))
    }
}

class DetallesTest {
    private val avatar = Obra(
        tipo = "movie", id = 83533, titulo = "Avatar: Fuego y ceniza", original = "Avatar: Fire and Ash",
        fecha = "2025-12-17", nota = 7.34, votos = 2345, idioma = "en", completa = true, servicio = "Disney+"
    )

    private val respuesta = """{"tagline":"El mundo de Pandora cambiará para siempre.","budget":350000000,"revenue":1485999890,
        "production_countries":[{"iso_3166_1":"US"}],
        "credits":{"cast":[{"id":1,"name":"Sam Worthington","character":"Jake (voice)","profile_path":"/a.jpg"},
          {"id":2,"name":"James Cameron","character":"Self (uncredited)"},{"id":1,"name":"Sam Worthington","character":"Otro"}],
          "crew":[{"name":"James Cameron","job":"Director"},{"name":"Rick Jaffa","job":"Screenplay"},
          {"name":"James Cameron","job":"Screenplay"},{"name":"Simon Franglen","job":"Original Music Composer"}]},
        "release_dates":{"results":[{"iso_3166_1":"US","release_dates":[{"certification":"PG-13"}]},
          {"iso_3166_1":"CO","release_dates":[{"certification":""}]},{"iso_3166_1":"ES","release_dates":[{"certification":"12"}]}]}}"""

    private fun parte(id: Int, fecha: String) = Obra(tipo = "movie", id = id, titulo = "Parte $id", fecha = fecha)

    @Test
    fun `la pelicula queda contada en espanol`() {
        val d = Detalles.de(avatar, JSONObject(respuesta), emptyList(), emptyList())
        val m = d.datos.toMap()
        assertEquals("James Cameron", m["Dirección"])
        assertEquals("Rick Jaffa, James Cameron", m["Guion"])
        assertEquals("17 de diciembre de 2025", m["Estreno"])
        assertEquals("Desde 12 años", m["Edad"])
        assertEquals("7,3 de 10, con 2.345 votos", m["Nota"])
        assertEquals("350 millones de dólares", m["Costó"])
        assertEquals("1.486 millones de dólares", m["Recogió en cines"])
        assertEquals("Inglés", m["Idioma original"])
        assertEquals("Disney+", m["En Colombia está en"])
        assertEquals(2, d.gente.size)
        assertEquals("Jake (voz)", d.gente[0].papel)
        assertEquals("En persona", d.gente[1].papel)
    }

    @Test
    fun `la saga va por fecha y no se repite en las parecidas`() {
        val partes = listOf(parte(3, "2025-12-17"), parte(1, "2009-12-16"), parte(2, "2022-12-14"), parte(9, ""))
        val d = Detalles.de(avatar, JSONObject(respuesta), partes, listOf(parte(2, "2022-12-14"), parte(77, "2020-01-01"), avatar))
        assertEquals(listOf(1, 2, 3), d.saga.map { it.id })
        assertEquals(listOf(77), d.parecidas.map { it.id })
        // Una sola película no es saga.
        assertTrue(Detalles.de(avatar, JSONObject(respuesta), listOf(parte(3, "2025-12-17")), emptyList()).saga.isEmpty())
    }

    @Test
    fun `la serie dice si sigue`() {
        val o = Obra(tipo = "tv", id = 1, titulo = "Serie", original = "Serie", fecha = "2026-12-01")
        fun de(j: String) = Detalles.de(o, JSONObject(j), emptyList(), emptyList()).datos.toMap()
        assertEquals("No, ya terminó", de("""{"status":"Ended","number_of_seasons":1,"number_of_episodes":5}""")["¿Sigue?"])
        val n = de("""{"status":"Returning Series","number_of_seasons":2,"number_of_episodes":12,
            "next_episode_to_air":{"air_date":"2027-01-04","season_number":2,"episode_number":6}}""")
        assertEquals("4 de enero de 2027, temporada 2, episodio 6", n["Próximo episodio"])
        assertEquals("2 temporadas, 12 episodios", n["Tiene"])
        assertNull(n["¿Sigue?"])
    }

    @Test
    fun `la edad se entiende venga del pais que venga`() {
        assertEquals("Desde 16 años", Detalles.edad("16", "ES"))
        assertEquals("Desde 15 años", Detalles.edad("B-15", "MX"))
        assertEquals("Desde 18 años", Detalles.edad("TV-MA", "US"))
        assertEquals("Para todos", Detalles.edad("TP", "CO"))
        assertEquals("Desde 12 años", Detalles.edad("B", "MX"))
        assertNull(Detalles.edad("NR", "US"))
    }

    @Test
    fun `los subtitulos y los doblajes quedan en espanol`() {
        assertEquals("Español latino", Idiomas.nombreDeSubtitulo("es-419", "Spanish"))
        assertEquals("Español", Idiomas.nombreDeSubtitulo("es", "Spanish"))
        assertEquals("Inglés", Idiomas.nombreDeSubtitulo("en", "English"))
        assertEquals("Forzados", Idiomas.nombreDeSubtitulo(null, "forzados"))
    }
}
