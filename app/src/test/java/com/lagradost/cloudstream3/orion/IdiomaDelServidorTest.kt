package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.ui.result.FichaServerOption
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** En «Dónde verla» cada servidor dice su idioma y cómo se llama, como lo escriba el sitio. */
class IdiomaDelServidorTest {
    private fun fila(nombre: String, fuente: String = nombre, sitio: String = "SoloLatino"): String = runBlocking {
        val o = FichaServerOption(sitio, newExtractorLink(fuente, nombre, "https://x.test/v", ExtractorLinkType.M3U8))
        "${Sitios.idioma(o)} | ${Sitios.servidor(o)}"
    }

    @Test
    fun `las abreviaturas del sitio se leen como idioma y el servidor sale de los corchetes`() {
        assertEquals("Latino | Voe", fila("LAT [Voe]"))
        assertEquals("Castellano | Voe", fila("ESP [Voe]"))
        assertEquals("Subtitulada | Filemoon", fila("SUB [Filemoon]"))
        assertEquals("Latino | StreamWish", fila("StreamWish_LAT_1080p"))
        assertEquals("Castellano | Doodstream", fila("Doodstream CAST"))
    }

    @Test
    fun `lo que no dice idioma queda sin dato`() {
        assertEquals("Idioma sin dato | Latitude", fila("Latitude"))
        assertEquals("Idioma sin dato | Voe", fila("Voe", fuente = "SoloLatino"))
        assertEquals("Idioma sin dato", fila("cuevana.lat").substringBefore(" |"))
    }

    @Test
    fun `una subtitulada al español no se anuncia como doblada`() {
        assertEquals("Subtitulada | Voe", fila("Voe Sub Español"))
        assertEquals("Subtitulada | Voe", fila("Voe Subtitulado Español"))
    }

    @Test
    fun `los nombres completos se siguen leyendo igual`() {
        assertEquals("Latino | Voe", fila("Voe Latino"))
        assertEquals("Castellano | Voe", fila("Voe Castellano 720p"))
        assertEquals("Dos idiomas | Voe", fila("Voe Dual"))
    }
}
