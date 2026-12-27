package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.PlaybackChoice
import com.lagradost.cloudstream3.ui.player.SelectedLinkGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.player.VideoGenerator
import com.lagradost.cloudstream3.ui.player.choosePlayback
import com.lagradost.cloudstream3.ui.player.chooseSourceWithSound
import com.lagradost.cloudstream3.ui.player.linkIdentityKey
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chispa — PRUEBA CONTROLADA del encargo (secciones 8 y 11), sin TV y sin depender de encontrar
 * de casualidad una obra con varios servidores.
 *
 * Caso decisivo: dos servidores distinguibles para la misma obra; A con prioridad ALTA (saldría
 * primero por defecto) y B con prioridad BAJA. El usuario elige deliberadamente B (la segunda fila,
 * la de menor prioridad). Se comprueba, registrando la clave elegida y la cargada, que se reproduce
 * EXACTAMENTE B y CERO de A, que la elección sobrevive aunque la url se re-firme, y que si el
 * elegido aún no llegó el reproductor espera en vez de arrancar A.
 */
class ChispaPlaybackSelectionTest {

    private fun link(source: String, name: String, url: String, quality: Int): ExtractorLink =
        runBlocking {
            newExtractorLink(source, name, url, ExtractorLinkType.M3U8) {
                this.quality = quality
            }
        }

    // --- Identidad estable: la clave NO es la url (que se re-firma) ---

    @Test
    fun `la clave del servidor es estable aunque cambie la url`() {
        val b1 = link("ProvB", "Servidor B", "https://cdn.b/token-AAAA/v.m3u8", 480)
        val b2 = link("ProvB", "Servidor B", "https://cdn.b/token-ZZZZ/v.m3u8", 480) // url re-firmada
        assertEquals("misma opción lógica => misma clave", linkIdentityKey(b1), linkIdentityKey(b2))

        val a = link("ProvA", "Servidor A", "https://cdn.a/v.m3u8", 1080)
        assertNotEquals("servidores distintos => claves distintas", linkIdentityKey(a), linkIdentityKey(b1))
    }

    // --- choosePlayback: se reproduce lo elegido, nunca un sustituto ---

    @Test
    fun `elegir la segunda fila de menor prioridad reproduce esa y no la primera`() {
        val a = link("ProvA", "Servidor A", "https://a/v.m3u8", 1080) // prioridad alta (fila 0)
        val b = link("ProvB", "Servidor B", "https://b/v.m3u8", 480)  // prioridad baja (fila 1)
        val keys = listOf(linkIdentityKey(a), linkIdentityKey(b))

        val choice = choosePlayback(
            keys = keys,
            usable = listOf(true, true),
            selectedKey = linkIdentityKey(b), // el usuario eligió B
            loadingDone = true,
        )
        assertEquals(PlaybackChoice.Play(1), choice) // reproduce la fila 1 (B), NO la 0 (A)
    }

    @Test
    fun `el elegido se encuentra por clave sin importar el orden de llegada`() {
        val a = link("ProvA", "Servidor A", "https://a/v.m3u8", 1080)
        val b = link("ProvB", "Servidor B", "https://b/v.m3u8", 480)
        // A llega primero
        assertEquals(
            PlaybackChoice.Play(0),
            choosePlayback(listOf(linkIdentityKey(a), linkIdentityKey(b)), listOf(true, true), linkIdentityKey(a), true)
        )
        // Orden invertido: B llega primero; elegir A sigue dando A
        assertEquals(
            PlaybackChoice.Play(1),
            choosePlayback(listOf(linkIdentityKey(b), linkIdentityKey(a)), listOf(true, true), linkIdentityKey(a), true)
        )
    }

    @Test
    fun `si el elegido no llego y la carga sigue, espera y no arranca otro`() {
        val a = link("ProvA", "Servidor A", "https://a/v.m3u8", 1080)
        val b = link("ProvB", "Servidor B", "https://b/v.m3u8", 480)
        val choice = choosePlayback(
            keys = listOf(linkIdentityKey(a)), // solo llegó A; B todavía no
            usable = listOf(true),
            selectedKey = linkIdentityKey(b),
            loadingDone = false,
        )
        assertEquals(PlaybackChoice.Wait, choice) // espera; NUNCA Play(0)=A
    }

    @Test
    fun `si la carga termino y el elegido no aparece, no sustituye en silencio`() {
        val a = link("ProvA", "Servidor A", "https://a/v.m3u8", 1080)
        val b = link("ProvB", "Servidor B", "https://b/v.m3u8", 480)
        val choice = choosePlayback(
            keys = listOf(linkIdentityKey(a)),
            usable = listOf(true),
            selectedKey = linkIdentityKey(b),
            loadingDone = true,
        )
        assertEquals(PlaybackChoice.ChosenMissing, choice) // NO Play(0)=A
    }

    @Test
    fun `sin eleccion explicita usa el primer enlace utilizable`() {
        assertEquals(
            PlaybackChoice.Play(1),
            choosePlayback(listOf("x", "y"), listOf(false, true), selectedKey = null, loadingDone = true)
        )
        assertEquals(
            PlaybackChoice.NoLinks,
            choosePlayback(listOf("x"), listOf(false), selectedKey = null, loadingDone = true)
        )
    }

    // --- SelectedLinkGenerator: el servidor elegido siempre está, fresco si el base lo trae ---

    private fun fakeBase(
        episodeIds: List<Int>,
        linksForChosen: List<ExtractorLink>,
    ) = object : VideoGenerator<Int>(episodeIds) {
        override val hasCache = false
        override val canSkipLoading = false
        override fun getId(index: Int): Int = videos[index]
        override suspend fun generateLinks(
            clearCache: Boolean,
            sourceTypes: Set<ExtractorLinkType>,
            callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
            subtitleCallback: (SubtitleData) -> Unit,
            offset: Int,
            isCasting: Boolean
        ): Boolean {
            linksForChosen.forEach { callback(it to null) }
            return true
        }
    }

    @Test
    fun `usa la version fresca del servidor elegido y descarta la vieja`() = runBlocking {
        val a = link("ProvA", "Servidor A", "https://a/v.m3u8", 1080)
        val bFresh = link("ProvB", "Servidor B", "https://b/token-NEW/v.m3u8", 480) // re-resuelto por el base
        val bChosen = link("ProvB", "Servidor B", "https://b/token-OLD/v.m3u8", 480) // url vieja capturada en la ficha

        // El base (para el episodio 7) devuelve A y la versión re-firmada de B.
        val base = fakeBase(episodeIds = listOf(7), linksForChosen = listOf(a, bFresh))
        val gen = SelectedLinkGenerator(base, selectedEpisodeId = 7, forcedLink = bChosen, forcedSubs = emptyList())

        val emitted = mutableListOf<ExtractorLink?>()
        gen.generateLinks(
            clearCache = false,
            sourceTypes = setOf(ExtractorLinkType.M3U8),
            callback = { emitted += it.first },
            subtitleCallback = {},
            offset = 0,
            isCasting = false,
        )

        val bKey = linkIdentityKey(bChosen)
        // 1) El servidor elegido aparece una sola vez...
        assertEquals(1, emitted.count { linkIdentityKey(it) == bKey })
        // 2) ...y es la versión FRESCA (url vigente del base), NUNCA la url vieja capturada.
        assertTrue(emitted.any { it?.url == "https://b/token-NEW/v.m3u8" })
        assertTrue(emitted.none { it?.url == "https://b/token-OLD/v.m3u8" })
        // 3) El resto de servidores (A) sigue presente para el diálogo del reproductor.
        assertTrue(emitted.any { linkIdentityKey(it) == linkIdentityKey(a) })
    }

    @Test
    fun `si el base no devuelve el elegido, inyecta el capturado como respaldo`() = runBlocking {
        val a = link("ProvA", "Servidor A", "https://a/v.m3u8", 1080)
        val bChosen = link("ProvB", "Servidor B", "https://b/token-OLD/v.m3u8", 480)

        // El base (episodio 7) ya NO trae el servidor B, solo A (p. ej. el servidor desapareció).
        val base = fakeBase(episodeIds = listOf(7), linksForChosen = listOf(a))
        val gen = SelectedLinkGenerator(base, selectedEpisodeId = 7, forcedLink = bChosen, forcedSubs = emptyList())

        val emitted = mutableListOf<ExtractorLink?>()
        gen.generateLinks(false, setOf(ExtractorLinkType.M3U8), { emitted += it.first }, {}, 0, false)

        // El elegido NO se pierde: se inyecta el enlace capturado como respaldo, y A sigue presente.
        assertTrue(emitted.any { it?.url == "https://b/token-OLD/v.m3u8" })
        assertTrue(emitted.any { linkIdentityKey(it) == linkIdentityKey(a) })
    }

    @Test
    fun `opcion de OTRO proveedor (modo espejo) reproduce solo esa y CERO del base`() = runBlocking {
        val a = link("ProvA", "Servidor A", "https://a/v.m3u8", 1080)
        val bChosen = link("ProvB", "Servidor B", "https://b/v.m3u8", 480)
        var baseLlamado = 0
        // El base es el proveedor A (el de la ficha). Si se le consultara, emitiría A.
        val base = object : VideoGenerator<Int>(listOf(7)) {
            override val hasCache = false
            override val canSkipLoading = false
            override fun getId(index: Int): Int = videos[index]
            override suspend fun generateLinks(
                clearCache: Boolean,
                sourceTypes: Set<ExtractorLinkType>,
                callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
                subtitleCallback: (SubtitleData) -> Unit,
                offset: Int,
                isCasting: Boolean
            ): Boolean {
                baseLlamado++
                callback(a to null)
                return true
            }
        }
        // mirrorOnly = true: la opción elegida viene de OTRO proveedor (B), no del de la ficha (A).
        val gen = SelectedLinkGenerator(
            base, selectedEpisodeId = 7, forcedLink = bChosen, forcedSubs = emptyList(), mirrorOnly = true
        )
        val emitted = mutableListOf<ExtractorLink?>()
        gen.generateLinks(false, setOf(ExtractorLinkType.M3U8), { emitted += it.first }, {}, 0, false)

        assertEquals("se emite solo el enlace elegido", 1, emitted.size)
        assertEquals(linkIdentityKey(bChosen), linkIdentityKey(emitted.first()))
        assertEquals("CERO cargas del proveedor base A para el episodio elegido", 0, baseLlamado)
        assertTrue("ningún enlace de A", emitted.none { linkIdentityKey(it) == linkIdentityKey(a) })
    }

    @Test
    fun `para otros episodios el generador delega sin forzar nada`() = runBlocking {
        val a = link("ProvA", "Servidor A", "https://a/v.m3u8", 1080)
        val bChosen = link("ProvB", "Servidor B", "https://b/v.m3u8", 480)
        // videos: episodio 7 (elegido) y 9 (otro). El base para CUALQUIER offset devuelve solo A.
        val base = fakeBase(episodeIds = listOf(7, 9), linksForChosen = listOf(a))
        val gen = SelectedLinkGenerator(base, selectedEpisodeId = 7, forcedLink = bChosen, forcedSubs = emptyList())

        val emitted = mutableListOf<ExtractorLink?>()
        gen.generateLinks(false, setOf(ExtractorLinkType.M3U8), { emitted += it.first }, {}, offset = 1, isCasting = false)

        // En el episodio 9 NO se fuerza el elegido: solo lo que da el base.
        assertTrue(emitted.none { linkIdentityKey(it) == linkIdentityKey(bChosen) })
        assertTrue(emitted.any { linkIdentityKey(it) == linkIdentityKey(a) })
    }

    // --- chooseSourceWithSound: la fuente abrió sin sonido, cuál sigue ---

    /** Lista con la forma de una real: castellano (7kq...) y subtitulada (9hw...), lista y mp4. */
    private val voe = listOf(
        "https://cdn-k1m2n3p4q5r6.example.com/engine/hls2/01/00012/7kqzt2vbn4wd_,n,.urlset/index-v1.m3u8?t=a1b2c3d4e5",
        "https://cdn-s7t8u9v1w2x3.example.com/engine/hls2-c/01/00012/9hwmr5cxp8lt_,n,.urlset/index-v1.m3u8?t=a1b2c3d4e5",
        "https://cdn-y4z5a6b7c8d9.example.com/engine/download/01/00012/9hwmr5cxp8lt_n.mp4?t=a1b2c3d4e5",
        "https://cdn-k1m2n3p4q5r6.example.com/engine/download/01/00012/7kqzt2vbn4wd_n.mp4?t=a1b2c3d4e5",
    )

    @Test
    fun `sin sonido prefiere el mismo video y no otro idioma`() {
        val todas = voe.map { true }
        assertEquals("castellano sigue en castellano", 3, chooseSourceWithSound(voe, todas, 0))
        assertEquals("subtitulada sigue en subtitulada", 2, chooseSourceWithSound(voe, todas, 1))
    }

    @Test
    fun `sin sonido y sin el mismo video sigue con la lista y da la vuelta`() {
        val urls = listOf("https://a/v.m3u8", "https://b/v.m3u8", null, "https://d/v.m3u8")
        val todas = urls.map { true }
        assertEquals(1, chooseSourceWithSound(urls, todas, 0))
        assertEquals("al final vuelve al principio", 0, chooseSourceWithSound(urls, todas, 3))
        assertEquals("salta las que no sirven", 3, chooseSourceWithSound(urls, listOf(true, false, false, true), 0))
        assertEquals("el actual ya no está en la lista", 0, chooseSourceWithSound(urls, todas, -1))
    }

    @Test
    fun `sin sonido y sin nada por intentar no elige ninguna`() {
        assertEquals(null, chooseSourceWithSound(listOf("https://a/v.m3u8"), listOf(true), 0))
        assertEquals(null, chooseSourceWithSound(voe, voe.map { false }, 0))
        assertEquals(null, chooseSourceWithSound(emptyList(), emptyList(), -1))
    }
}
