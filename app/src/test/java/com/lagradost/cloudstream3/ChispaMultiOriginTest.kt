package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.ui.player.PlaybackChoice
import com.lagradost.cloudstream3.ui.player.choosePlayback
import com.lagradost.cloudstream3.ui.result.FichaServerOption
import com.lagradost.cloudstream3.ui.result.fichaServerLabel
import com.lagradost.cloudstream3.ui.result.findWorkData
import com.lagradost.cloudstream3.ui.result.optionKeyOf
import com.lagradost.cloudstream3.ui.result.resolveMultiOriginOptions
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Chispa — PRUEBA CONTROLADA de la carátula única multi-proveedor (encargo §5/§6/§11), sin red ni
 * dispositivo: dos proveedores de prueba A y B inyectados EN EL LÍMITE DEL CATÁLOGO (APIHolder).
 * A y B comparten una película y cada uno tiene una exclusiva. Se comprueba que la ficha reúne las
 * opciones de A y B diferenciadas, que si A falla B no se oculta, que dos opciones del mismo servidor
 * y calidad pero distinto origen NO colisionan, y que elegir la opción de B (aun invirtiendo el orden)
 * la selecciona a ella.
 *
 * NOTA (encargo): esto verifica la LÓGICA DE SELECCIÓN y la FUSIÓN, no el primer fotograma ni el avance
 * real en Media3 (eso solo se valida en el dispositivo).
 */
class ChispaMultiOriginTest {

    private data class FakeServer(
        val source: String, val name: String, val url: String, val quality: Int,
        val type: ExtractorLinkType = ExtractorLinkType.M3U8,
    )

    private data class FakeWork(
        val title: String, val year: Int, val slug: String, val servers: List<FakeServer>,
    )

    private class FakeProvider(
        nombre: String,
        private val catalogo: List<FakeWork>,
        var failLinks: Boolean = false,
    ) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.test"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Movie)

        override suspend fun search(query: String): List<SearchResponse> =
            catalogo.filter {
                it.title.contains(query, ignoreCase = true) || query.contains(it.title, ignoreCase = true)
            }.map { w -> newMovieSearchResponse(w.title, "$mainUrl/${w.slug}") { this.year = w.year } }

        override suspend fun load(url: String): LoadResponse? {
            val slug = url.substringAfterLast("/")
            val w = catalogo.firstOrNull { it.slug == slug } ?: return null
            return newMovieLoadResponse(w.title, url, TvType.Movie, dataUrl = "$name|${w.slug}") {
                this.year = w.year
            }
        }

        override suspend fun loadLinks(
            data: String,
            isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit,
            callback: (ExtractorLink) -> Unit,
        ): Boolean {
            if (failLinks) throw RuntimeException("servidor del proveedor caído")
            val slug = data.substringAfterLast("|")
            val w = catalogo.firstOrNull { it.slug == slug } ?: return false
            w.servers.forEach { s ->
                callback(newExtractorLink(s.source, s.name, s.url, s.type) { this.quality = s.quality })
            }
            return true
        }
    }

    // A y B comparten "Película Compartida" (2023) con servidores distintos; cada uno su exclusiva.
    private val compartidaA = FakeWork(
        "Película Compartida", 2023, "comp-a",
        listOf(
            FakeServer("ServidorA", "ServidorA", "https://a.test/hd.m3u8", 1080),
            FakeServer("Voe", "Voe", "https://voe.test/aaa.m3u8", 1080), // mismo servidor/calidad que en B
        ),
    )
    private val compartidaB = FakeWork(
        "Película Compartida", 2023, "comp-b",
        listOf(
            FakeServer("Voe", "Voe", "https://voe.test/bbb.m3u8", 1080), // mismo nombre/host/calidad que en A
            FakeServer("ServidorB", "ServidorB", "https://b.test/sd.m3u8", 480), // menor prioridad
        ),
    )
    private lateinit var provA: FakeProvider
    private lateinit var provB: FakeProvider

    @Before
    fun registrar() {
        provA = FakeProvider("ProveedorA", listOf(compartidaA, FakeWork("Exclusiva A", 2021, "exa", listOf(
            FakeServer("ServidorA", "ServidorA", "https://a.test/exa.m3u8", 720)))))
        provB = FakeProvider("ProveedorB", listOf(compartidaB, FakeWork("Exclusiva B", 2022, "exb", listOf(
            FakeServer("ServidorB", "ServidorB", "https://b.test/exb.m3u8", 720)))))
        // Inyectar en el catálogo global (lo que hace BasePlugin.registerMainAPI, sin el Log de Android).
        APIHolder.allProviders.add(provA); APIHolder.addPluginMapping(provA)
        APIHolder.allProviders.add(provB); APIHolder.addPluginMapping(provB)
    }

    @After
    fun limpiar() {
        APIHolder.removePluginMapping(provA); APIHolder.allProviders.remove(provA)
        APIHolder.removePluginMapping(provB); APIHolder.allProviders.remove(provB)
    }

    private fun resolver(primary: FakeProvider, primaryData: String, others: List<MainAPI>, afterFailA: Boolean = false): List<FichaServerOption> =
        runBlocking {
            if (afterFailA) primary.failLinks = true
            var last: List<FichaServerOption> = emptyList()
            resolveMultiOriginOptions(
                primaryApiName = primary.name,
                primaryData = primaryData,
                others = others,
                title = "Película Compartida",
                year = 2023,
                type = TvType.Movie,
                onOptions = { last = it },
            )
            last
        }

    @Test
    fun `la ficha reune opciones de A y B, con exclusivas aparte`() {
        val opciones = resolver(provA, "ProveedorA|comp-a", listOf(provB))
        // A aporta ServidorA y Voe; B aporta Voe (otro origen) y ServidorB → 4 opciones diferenciadas.
        assertEquals(4, opciones.size)
        assertTrue(opciones.any { it.origin == "ProveedorA" && it.link.name == "ServidorA" })
        assertTrue(opciones.any { it.origin == "ProveedorB" && it.link.name == "ServidorB" })
        // Orden estable: primero las de A (primario), luego las de B.
        assertEquals("ProveedorA", opciones.first().origin)
        assertEquals("ProveedorB", opciones.last().origin)
    }

    @Test
    fun `dos opciones mismo servidor y calidad pero distinto origen NO colisionan`() {
        val opciones = resolver(provA, "ProveedorA|comp-a", listOf(provB))
        val voe = opciones.filter { it.link.name == "Voe" && it.link.quality == 1080 }
        assertEquals("el mismo servidor Voe 1080 desde A y desde B son dos opciones", 2, voe.size)
        assertEquals("sus claves son distintas", 2, voe.map { optionKeyOf(it) }.toSet().size)
    }

    @Test
    fun `si el primario A falla, las opciones de B siguen apareciendo`() {
        val opciones = resolver(provA, "ProveedorA|comp-a", listOf(provB), afterFailA = true)
        assertTrue("B debe seguir", opciones.any { it.origin == "ProveedorB" })
        assertFalse("A no aportó nada", opciones.any { it.origin == "ProveedorA" })
    }

    @Test
    fun `elegir el servidor de B de menor prioridad lo selecciona, aun invirtiendo el orden`() {
        val opciones = resolver(provA, "ProveedorA|comp-a", listOf(provB))
        val bLow = opciones.first { it.origin == "ProveedorB" && it.link.name == "ServidorB" }
        val claveElegida = optionKeyOf(bLow)

        val keys = opciones.map { optionKeyOf(it) }
        val usable = opciones.map { true }
        val choice = choosePlayback(keys, usable, selectedKey = claveElegida, loadingDone = true)
        assertEquals(PlaybackChoice.Play(opciones.indexOf(bLow)), choice)

        // Invertir el orden de llegada NO cambia la elección: se encuentra por clave.
        val keysInv = keys.reversed()
        val choiceInv = choosePlayback(keysInv, usable, selectedKey = claveElegida, loadingDone = true)
        assertEquals(PlaybackChoice.Play(keysInv.indexOf(claveElegida)), choiceInv)
    }

    // Proveedor de prueba de SERIE: su load devuelve una serie con 3 episodios (2 temporadas).
    private class FakeSeriesProvider(nombre: String) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.test"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.TvSeries)

        override suspend fun search(query: String): List<SearchResponse> =
            if ("La Serie".contains(query, true) || query.contains("La Serie", true))
                listOf(newTvSeriesSearchResponse("La Serie", "$mainUrl/serie", TvType.TvSeries) { this.year = 2020 })
            else emptyList()

        override suspend fun load(url: String): LoadResponse {
            val eps = listOf(
                newEpisode("$name|s1e1", { this.season = 1; this.episode = 1 }, false),
                newEpisode("$name|s1e2", { this.season = 1; this.episode = 2 }, false),
                newEpisode("$name|s2e1", { this.season = 2; this.episode = 1 }, false),
            )
            return newTvSeriesLoadResponse("La Serie", url, TvType.TvSeries, eps) { this.year = 2020 }
        }

        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean = false
    }

    @Test
    fun `findWorkData de serie empareja temporada y episodio (ya no solo peliculas)`() = runBlocking {
        val prov = FakeSeriesProvider("SerieProv")
        assertEquals("SerieProv|s1e2", findWorkData(prov, "La Serie", 2020, TvType.TvSeries, season = 1, episode = 2))
        assertEquals("SerieProv|s2e1", findWorkData(prov, "La Serie", 2020, TvType.TvSeries, season = 2, episode = 1))
    }

    // Proveedor que mide cuántos loadLinks corren A LA VEZ (para el tope global del semáforo, §4).
    private class FakeGateProvider(
        nombre: String,
        private val live: AtomicInteger,
        private val peak: AtomicInteger,
        private val delayMs: Long = 150,
    ) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.gate"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Movie)
        override suspend fun search(query: String): List<SearchResponse> =
            listOf(newMovieSearchResponse("Obra Gate", "$mainUrl/obra") { this.year = 2024 })
        override suspend fun load(url: String): LoadResponse =
            newMovieLoadResponse("Obra Gate", url, TvType.Movie, dataUrl = "$name|obra") { this.year = 2024 }
        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            val now = live.incrementAndGet()
            synchronized(peak) { if (now > peak.get()) peak.set(now) }
            try {
                delay(delayMs)
                callback(newExtractorLink(name, name, "https://$name.gate/v.m3u8", ExtractorLinkType.M3U8) { this.quality = 1080 })
            } finally {
                live.decrementAndGet()
            }
            return true
        }
    }

    @Test
    fun `el tope global de 2 solicitudes incluye al primario (semaforo compartido, §4)`() = runBlocking {
        val live = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val primary = FakeGateProvider("GatePrimary", live, peak)
        val others = listOf(
            FakeGateProvider("GateB", live, peak),
            FakeGateProvider("GateC", live, peak),
            FakeGateProvider("GateD", live, peak),
        )
        (listOf(primary) + others).forEach { APIHolder.allProviders.add(it); APIHolder.addPluginMapping(it) }
        try {
            // Mismo patrón que resolveFichaServers: UN semáforo (2) compartido por el primario (su
            // propio generador) y por los demás orígenes. Con 4 proveedores, nunca corren 3 a la vez.
            val gate = Semaphore(2)
            coroutineScope {
                launch { gate.withPermit { primary.loadLinks("GatePrimary|obra", false, {}, {}) } }
                launch {
                    resolveMultiOriginOptions(
                        primaryApiName = "GatePrimary",
                        primaryData = null,
                        others = others,
                        title = "Obra Gate", year = 2024, type = TvType.Movie,
                        gate = gate,
                    )
                }
            }
            assertTrue("nunca más de 2 a la vez incluyendo el primario: pico=${peak.get()}", peak.get() <= 2)
            assertEquals("de verdad 2 resuelven a la vez (no quedó serializado)", 2, peak.get())
        } finally {
            (listOf(primary) + others).forEach { APIHolder.removePluginMapping(it); APIHolder.allProviders.remove(it) }
        }
        Unit
    }

    @Test
    fun `la etiqueta del servidor muestra calidad real, Auto, Por verificar e idioma si consta`() = runBlocking {
        suspend fun opt(name: String, q: Int, type: ExtractorLinkType) =
            FichaServerOption("ProveedorA", newExtractorLink("src", name, "https://x.test/v", type) { this.quality = q })
        assertTrue("adaptativa sin calidad → Auto",
            fichaServerLabel(opt("Voe", Qualities.Unknown.value, ExtractorLinkType.M3U8)).contains("Auto"))
        assertTrue("no adaptativa sin calidad → Por verificar",
            fichaServerLabel(opt("Voe", Qualities.Unknown.value, ExtractorLinkType.VIDEO)).contains("Por verificar"))
        assertTrue("calidad conocida → resolución",
            fichaServerLabel(opt("Voe", 1080, ExtractorLinkType.VIDEO)).contains("1080"))
        assertTrue("idioma si el proveedor lo nombra",
            fichaServerLabel(opt("Voe Latino", 720, ExtractorLinkType.VIDEO)).contains("Latino"))
        assertTrue("el proveedor (origen) va en la etiqueta",
            fichaServerLabel(opt("Voe", 720, ExtractorLinkType.VIDEO)).contains("ProveedorA"))
    }

    // ===== §4 · Bloqueo de Live de proveedor mixto + aislamiento de fuentes con login / sin vídeo =====

    // Proveedor MIXTO: sirve películas Y canales en vivo. Para "Película Compartida" ofrece a la vez un
    // canal Live (enlace directo de directo) y la película. Un ExtractorLink resuelto de un Live es un
    // M3U8 que por su tipo no se distingue de una película; por eso el bloqueo se hace por TIPO DE OBRA
    // al resolver (findWorkData descarta las coincidencias Live), no por el enlace.
    private class FakeMixedProvider(nombre: String) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.test"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Movie, TvType.Live)

        override suspend fun search(query: String): List<SearchResponse> {
            if (!"Película Compartida".contains(query, true) && !query.contains("Compartida", true)) return emptyList()
            return listOf(
                // El canal EN VIVO homónimo (mismo título/año): es lo que NO debe entrar a la ficha.
                newLiveSearchResponse("Película Compartida", "$mainUrl/live-comp", TvType.Live),
                // La película de verdad del mismo proveedor mixto: esta SÍ puede entrar.
                newMovieSearchResponse("Película Compartida", "$mainUrl/comp") { this.year = 2023 },
            )
        }

        override suspend fun load(url: String): LoadResponse {
            return if (url.endsWith("/live-comp")) {
                newLiveStreamLoadResponse("Película Compartida", url, dataUrl = "$name|LIVE") { this.year = 2023 }
            } else {
                newMovieLoadResponse("Película Compartida", url, TvType.Movie, dataUrl = "$name|comp") { this.year = 2023 }
            }
        }

        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            if (data.endsWith("|LIVE")) {
                // Enlace directo de directo: si llegara a resolverse, saldría acá. La prueba exige que NO.
                callback(newExtractorLink("MixtoLive", "MixtoLive", "https://$name.test/directo.m3u8", ExtractorLinkType.M3U8) { this.quality = 1080 })
            } else {
                callback(newExtractorLink("MixtoVOD", "MixtoVOD", "https://$name.test/pelicula.m3u8", ExtractorLinkType.M3U8) { this.quality = 1080 })
            }
            return true
        }
    }

    // Fuente que exige LOGIN: al resolver lanza (muro de sesión). Debe quedar aislada.
    private class FakeLoginProvider(nombre: String) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.test"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Movie)
        override suspend fun search(query: String): List<SearchResponse> =
            if ("Película Compartida".contains(query, true) || query.contains("Compartida", true))
                listOf(newMovieSearchResponse("Película Compartida", "$mainUrl/comp") { this.year = 2023 }) else emptyList()
        override suspend fun load(url: String): LoadResponse =
            newMovieLoadResponse("Película Compartida", url, TvType.Movie, dataUrl = "$name|comp") { this.year = 2023 }
        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean = throw RuntimeException("$name requiere iniciar sesión (403)")
    }

    // Fuente SIN VÍDEO: resuelve la obra pero no entrega ningún enlace reproducible. Debe quedar aislada.
    private class FakeNoVideoProvider(nombre: String) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.test"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Movie)
        override suspend fun search(query: String): List<SearchResponse> =
            if ("Película Compartida".contains(query, true) || query.contains("Compartida", true))
                listOf(newMovieSearchResponse("Película Compartida", "$mainUrl/comp") { this.year = 2023 }) else emptyList()
        override suspend fun load(url: String): LoadResponse =
            newMovieLoadResponse("Película Compartida", url, TvType.Movie, dataUrl = "$name|comp") { this.year = 2023 }
        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean = false // no hay vídeo
    }

    // El resolver busca cada origen por NOMBRE en el catálogo global (getApiFromNameNull), así que un
    // proveedor extra tiene que estar registrado para que loadLinks se ejecute de verdad.
    private inline fun <T> conRegistrado(api: MainAPI, block: () -> T): T {
        APIHolder.allProviders.add(api); APIHolder.addPluginMapping(api)
        try {
            return block()
        } finally {
            APIHolder.removePluginMapping(api); APIHolder.allProviders.remove(api)
        }
    }

    @Test
    fun `el canal Live de un proveedor mixto NO entra a la ficha de la pelicula`() {
        val mixto = FakeMixedProvider("ProveedorMixto")
        conRegistrado(mixto) {
            val opciones = resolver(provA, "ProveedorA|comp-a", listOf(provB, mixto))
            // La película del proveedor mixto SÍ aporta su opción (es una obra de vídeo válida).
            assertTrue("el proveedor mixto aporta su PELÍCULA",
                opciones.any { it.origin == "ProveedorMixto" && it.link.url.contains("pelicula.m3u8") })
            // El canal EN VIVO homónimo NUNCA entra: ninguna opción apunta al enlace de directo.
            assertFalse("ningún enlace de directo entró a la ficha",
                opciones.any { it.link.url.contains("directo.m3u8") })
            // A y B siguen intactos.
            assertTrue(opciones.any { it.origin == "ProveedorA" })
            assertTrue(opciones.any { it.origin == "ProveedorB" })
        }
    }

    @Test
    fun `una fuente con login queda aislada y A y B siguen apareciendo`() {
        val login = FakeLoginProvider("ProveedorLogin")
        conRegistrado(login) {
            val opciones = resolver(provA, "ProveedorA|comp-a", listOf(provB, login))
            // loadLinks de la fuente con login LANZA; su fallo queda aislado (no mete opciones rotas).
            assertFalse("la fuente con login no mete opciones rotas",
                opciones.any { it.origin == "ProveedorLogin" })
            assertTrue("A sigue", opciones.any { it.origin == "ProveedorA" })
            assertTrue("B sigue", opciones.any { it.origin == "ProveedorB" })
        }
    }

    @Test
    fun `una fuente sin video queda aislada y A y B siguen apareciendo`() {
        val sinVideo = FakeNoVideoProvider("ProveedorSinVideo")
        conRegistrado(sinVideo) {
            val opciones = resolver(provA, "ProveedorA|comp-a", listOf(provB, sinVideo))
            // loadLinks devuelve false (sin enlaces): no aporta opciones y los demás siguen.
            assertFalse("la fuente sin vídeo no aporta opciones",
                opciones.any { it.origin == "ProveedorSinVideo" })
            assertTrue("A sigue", opciones.any { it.origin == "ProveedorA" })
            assertTrue("B sigue", opciones.any { it.origin == "ProveedorB" })
        }
    }
}
