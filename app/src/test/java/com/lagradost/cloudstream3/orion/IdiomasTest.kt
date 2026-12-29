package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.ui.player.AudioTrack
import com.lagradost.cloudstream3.ui.result.FichaServerOption
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** El idioma de cada servidor sale de la página del sitio. Los pedazos de página son los de verdad, del 29-dic-2026. */
class IdiomasTest {
    private fun de(p: Idiomas.Pagina, reproductor: String) =
        Idiomas.claves(reproductor).firstNotNullOfOrNull { p.porClave[it] }

    private fun enlace(nombre: String, url: String, calidad: Int = 0, tipo: ExtractorLinkType = ExtractorLinkType.VIDEO): ExtractorLink =
        runBlocking { newExtractorLink(nombre, nombre, url, tipo) { quality = calidad } }

    @After
    fun limpia() {
        Idiomas.escogido = null
    }

    @Test
    fun `PelisPlusHD escribe la direccion en base 64 y el idioma en el mismo renglon`() {
        val html = """<nav><a href="/x">Latino</a></nav><ul class="tabs-video"><li class="tab-video-item"><div>
            <img src="/cas.png" alt="audio Español Castellano"><div class="tab-item-name"> Español Castellano </div></div><ul>
            <li data-server="aHR0cHM6Ly9udXBsb2FkLm15L2lmcmFtZS8/dXJsPWh0dHBzJTNBJTJGJTJGdm9lLnN4JTJGZSUyRm43ZTZzdGV2c3pmdQ=="><span> Opción 2 · Español Castellano</span></li></ul></li>
            <li class="tab-video-item"><div><div class="tab-item-name"> Subtitulado </div></div><ul>
            <li data-server="aHR0cHM6Ly9udXBsb2FkLm15L2lmcmFtZS8/dXJsPWh0dHBzJTNBJTJGJTJGdm9lLnN4JTJGZSUyRnZtbG9kN3VjdWozaA=="><span> Opción 2 · Subtitulado</span></li></ul></li></ul>"""
        val p = Idiomas.lee(html, "https://pelisplushd1.ws/pelicula/digger/")
        assertEquals("Castellano", de(p, "https://voe.sx/e/n7e6stevszfu"))
        assertEquals("Subtitulado", de(p, "https://voe.sx/e/vmlod7ucuj3h"))
        assertNull(p.unico)
    }

    @Test
    fun `Cinecalidad y Gnula lo mandan en sus datos`() {
        val json = """{"error":false,"data":{"embeds":[{"url":"https:\/\/vimeos.net\/embed-bskcbkf2zfia.html","server":"Online","lang":"latino","quality":"Full HD"},{"url":"https:\/\/videoapp.zip\/e\/movie\/980431","server":"Online","lang":"latino"}],"downloads":[]}}"""
        val p = Idiomas.lee(json, "https://cinecalidad.org/wp-api/v1/player?postId=59941")
        assertEquals("Latino", de(p, "https://vimeos.net/embed-bskcbkf2zfia.html"))
        assertEquals("Latino", de(p, "https://videoapp.zip/e/movie/980431"))
        assertEquals("Latino", p.unico)
    }

    @Test
    fun `FlixCorn pone el idioma en la carpeta que tiene varios servidores`() {
        val html = """<div class="cap-tree"><div class="cap-lang-node"><div class="cap-lang-row"><img src="/assets/img/language/lat.png" alt="Español Latino"><span class="cap-lang-name"> Español Latino </span></div>
            <div class="cap-tree-indent"><div class="cap-server-row"><span class="cap-server-name">Powvideo</span><div><a href="/external/253dc22005" class="cap-btn">LINK DIRECTO</a></div></div></div></div>
            <div class="cap-lang-node"><div class="cap-lang-row"><span class="cap-lang-name"> Español España </span></div>
            <div class="cap-tree-indent"><div class="cap-server-row"><span class="cap-server-name">Voe</span><div><a href="/player/30ff937e8f" class="cap-btn">VER ONLINE</a></div></div></div></div></div>"""
        val p = Idiomas.lee(html, "https://www.flixcorn.net/ver/chernobyl/temporada-1/capitulo-1.html")
        assertEquals("Latino", de(p, "https://www.flixcorn.net/external/253dc22005"))
        assertEquals("Castellano", de(p, "https://www.flixcorn.net/player/30ff937e8f"))
        // El segundo paso no dice idioma: lo hereda del reproductor que se pidió.
        val q = Idiomas.lee("""{"url":"https:\/\/voe.sx\/e\/k3j4h5g6f7d8"}""", "https://www.flixcorn.net/player/30ff937e8f", "Castellano")
        assertEquals("Castellano", de(q, "https://voe.sx/e/k3j4h5g6f7d8"))
    }

    @Test
    fun `Pelispedia y VerPeliculasUltra lo dicen en la pestana que apunta al bloque`() {
        val html = """<ul class="aa-tbs-video"><li><a href="#options-0">OPCIÓN <span>1</span> <span class="server"> -Latino </span></a></li>
            <li><a href="#options-1">OPCIÓN <span>2</span> <span class="server"> -Castellano </span></a></li><li><a href="#options-2"><span class="server"> -VOSE </span></a></li></ul>
            <div id="options-0"><iframe src="https://pelispedia.is/?trembed=0&#038;trid=34377&#038;trtype=1"></iframe></div>
            <div id="options-1"><iframe data-src="https://pelispedia.is/?trembed=1&#038;trid=34377&#038;trtype=1"></iframe></div>
            <div id="options-2"><iframe data-src="https://pelispedia.is/?trembed=2&#038;trid=34377&#038;trtype=1"></iframe></div>"""
        val p = Idiomas.lee(html, "https://pelispedia.is/pelicula/avatar-fuego-y-ceniza/")
        assertEquals("Latino", de(p, "https://pelispedia.is/?trembed=0&trid=34377&trtype=1"))
        assertEquals("Castellano", de(p, "https://pelispedia.is/?trembed=1&trid=34377&trtype=1"))
        assertEquals("Subtitulado", de(p, "https://pelispedia.is/?trembed=2&trid=34377&trtype=1"))

        val u = Idiomas.lee(
            """<ul><li><a href="#ts11"><span>Español</span></a></li><li><a href="#ts21"><span>Latino</span></a></li></ul>
            <div class="tabs-sidebar-block" id="ts11"><div><div class="play-btn-cont" data-src="https://hgcloud.to/e/tz5ehi4grlw1"></div></div></div>
            <div class="tabs-sidebar-block" id="ts21"><div><div class="play-btn-cont" data-src="https://hgcloud.to/e/v6yqazkjon2g"></div></div></div>""",
            "https://verpeliculasultra.com/accion/5202-avatar-fuego-y-ceniza.html"
        )
        // «Español» al lado de «Latino» es el de España.
        assertEquals("Castellano", de(u, "https://hgcloud.to/e/tz5ehi4grlw1"))
        assertEquals("Latino", de(u, "https://hgcloud.to/e/v6yqazkjon2g"))
    }

    @Test
    fun `una descripcion que nombra idiomas no le pone idioma a nadie`() {
        val html = """<p>Disfruta de todos los capítulos en audio latino y subtitulado. ¡Entra a SeriesLan!</p>
            <div><strong>Ver película online</strong> <span>2009, Latino, Castellano, Subtitulado, HD</span><iframe src="https://voe.sx/e/abcd1234efgh"></iframe></div>"""
        assertNull(de(Idiomas.lee(html, "https://sitio.test/pelicula/x"), "https://voe.sx/e/abcd1234efgh"))
    }

    @Test
    fun `el latino va primero aunque tenga menos calidad, y despues manda la calidad`() {
        val cas = enlace("Voe Castellano", "https://a.test/1", 1080)
        val sin = enlace("Voe", "https://a.test/2", 1080)
        val lat7 = enlace("LAT [Voe]", "https://a.test/3", 720)
        val lat10 = enlace("LAT [Filemoon]", "https://a.test/4", 1080)
        val sub = enlace("SUB [Voe]", "https://a.test/5", 2160)
        assertEquals(listOf(lat10, lat7, sin, cas, sub), listOf(sub, cas, sin, lat7, lat10).sortedWith(Servidores.orden))
    }

    @Test
    fun `el que se escoge a mano manda mientras se este en ese reproductor`() {
        val lat = enlace("LAT [Voe]", "https://a.test/3", 720)
        val sub = enlace("SUB [Voe]", "https://a.test/5", 720)
        Idiomas.escogido = "Subtitulado"
        assertEquals(listOf(sub, lat), listOf(lat, sub).sortedWith(Servidores.orden))
    }

    @Test
    fun `dos Voe del mismo sitio en distinto idioma son dos servidores`() {
        val p = Idiomas.lee(
            """<ul><li data-server="https://voe.sx/e/aaaa1111bbbb"><span>Latino</span></li><li data-server="https://voe.sx/e/cccc2222dddd"><span>Castellano</span></li></ul>""",
            "https://sitio.test/p"
        )
        assertEquals("Latino", de(p, "https://voe.sx/e/aaaa1111bbbb"))
        val a = FichaServerOption("Sitio", enlace("Voe", "https://cdn.test/hls/aaaa1111bbbb/master.m3u8", 720))
        val b = FichaServerOption("Sitio", enlace("Voe", "https://cdn.test/hls/cccc2222dddd/master.m3u8", 720))
        assertNotEquals(Servidores.clave(a), Servidores.clave(b))
    }

    private fun pista(id: String, idioma: String?, nombre: String? = null) = AudioTrack(id, nombre, idioma, "audio/mp4a-latm", 2, 0)

    @Test
    fun `si el video trae varios doblajes suena el latino`() {
        val en = pista("1", "en")
        val es = pista("2", "es", "Castellano")
        val lat = pista("3", "es-419")
        assertEquals(lat, Idiomas.mejorPista(listOf(en, es, lat), en))
        assertEquals(lat, Idiomas.mejorPista(listOf(es, lat), es))
        assertNull(Idiomas.mejorPista(listOf(es, lat), lat))
        assertNull(Idiomas.mejorPista(listOf(en, pista("4", "ja")), en))
        assertNull(Idiomas.mejorPista(listOf(es), es))
    }
}
