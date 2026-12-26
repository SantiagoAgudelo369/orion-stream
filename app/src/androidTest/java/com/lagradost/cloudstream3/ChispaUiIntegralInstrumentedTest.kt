package com.lagradost.cloudstream3

import android.content.Intent
import android.graphics.Bitmap
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import androidx.media3.common.util.UnstableApi
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.fragment.NavHostFragment
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.result.FichaServerOption
import com.lagradost.cloudstream3.ui.settings.Globals.updateTv
import com.lagradost.cloudstream3.ui.setup.HAS_DONE_SETUP_KEY
import com.lagradost.cloudstream3.utils.AppContextUtils.loadResult
import com.lagradost.cloudstream3.utils.DOWNLOAD_HEADER_CACHE
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import com.lagradost.cloudstream3.utils.newExtractorLink
import androidx.preference.PreferenceManager
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Chispa — PRUEBA INTEGRAL EN EMULADOR (encargo §2 y §3). Maneja la APP DE VERDAD: su actividad, su
 * catálogo (proveedores A y B inyectados SOLO en androidTest, con pósteres y clips locales propios y
 * distinguibles), sus adaptadores, su resolución y su reproductor.
 *
 * La elección de servidor se hace SOLO con la CRUCETA y OK (eventos de tecla reales), por IDENTIDAD de
 * la fila (proveedor+servidor+calidad), NUNCA con performClick, requestFocus ni scroll programático:
 * así la prueba acredita el mando a distancia, no un atajo. Se exige A en índice 0 y B en índice 1.
 *
 * La reproducción se comprueba sobre el REPRODUCTOR REAL de la app:
 *  - el servidor HTTP local CUENTA las solicitudes por clip, así "cero del otro proveedor" se mide por
 *    red (clipA = 0 solicitudes), no solo por la URL final;
 *  - se engancha onRenderedFirstFrame del reproductor de producción (primer fotograma real), más el
 *    avance de la posición;
 *  - las capturas son de ESTA ejecución (no se rota ni se reutiliza foto de otra corrida).
 *
 * No se pasa manualmente ningún enlace a un reproductor de prueba: la reproducción sale del OK real
 * sobre la fila del panel de la app. Qué NO cubre: el ONEtv (dormido por orden del Señor) y fuentes
 * reales. El bloqueo de directos de proveedor mixto y el aislamiento de fuentes sin vídeo/con login se
 * prueban aparte, en JVM (ChispaMultiOriginProviderTest), que es más rápido y determinista.
 */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class ChispaUiIntegralInstrumentedTest {

    private val instr get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = instr.targetContext
    private lateinit var shotsDir: File

    private fun <T> onMainGet(block: () -> T): T {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return block()
        val box = arrayOfNulls<Any?>(1)
        instr.runOnMainSync { box[0] = block() }
        @Suppress("UNCHECKED_CAST")
        return box[0] as T
    }

    private fun onMain(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) block()
        else instr.runOnMainSync(block)
    }

    private fun waitUntil(timeoutMs: Long = 20000, stepMs: Long = 150, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (onMainGet(cond)) return true
            Thread.sleep(stepMs)
        }
        return onMainGet(cond)
    }

    /** Guarda una captura de ESTA ejecución y devuelve sus bytes PNG (para comparar que dos capturas
     * sean realmente distintas, sin rotarlas ni reutilizarlas). */
    private fun shot(name: String): ByteArray? {
        return try {
            instr.waitForIdleSync()
            val bmp = instr.uiAutomation.takeScreenshot() ?: return null
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            bmp.recycle()
            val bytes = baos.toByteArray()
            File(shotsDir, "$name.png").outputStream().use { it.write(bytes) }
            bytes
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Como shot(), pero GUARDA la propia captura que ya salió horizontal (ancho>alto). Elimina la
     * carrera entre "esperar el giro" y "disparar": la foto que se guarda ES la que cumple la condición.
     * Se usa al volver del reproductor (tv-5), donde la ficha se recrea y puede pasar por un cuadro
     * vertical durante la animación de giro.
     */
    private fun shotLandscape(name: String): ByteArray? {
        var ultima: Bitmap? = null
        val limite = android.os.SystemClock.uptimeMillis() + 12000
        while (android.os.SystemClock.uptimeMillis() < limite) {
            instr.waitForIdleSync()
            val bmp = try { instr.uiAutomation.takeScreenshot() } catch (_: Throwable) { null }
            if (bmp != null) {
                ultima?.recycle()
                ultima = bmp
                if (bmp.width > bmp.height) break
            }
            Thread.sleep(300)
        }
        val bmp = ultima ?: return null
        return try {
            val baos = java.io.ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos)
            bmp.recycle()
            val bytes = baos.toByteArray()
            File(shotsDir, "$name.png").outputStream().use { it.write(bytes) }
            bytes
        } catch (_: Throwable) {
            null
        }
    }

    /** CRUCETA: inyecta una pulsación de tecla REAL (no es un click ni un requestFocus). */
    private fun dpad(code: Int) {
        instr.sendKeyDownUpSync(code)
        instr.waitForIdleSync()
    }

    // ---- Catálogo de prueba ----------------------------------------------------------------------

    private class UiMovieProvider(
        nombre: String,
        private val row: String,
        private val works: List<Triple<String, Int, String>>, // título, año, slug
        private val posters: Map<String, String>,
        private val serverName: String,
        private val clipUrl: String,
        private val quality: Int,
        private val failSlug: String? = null, // si el slug empieza por esto, loadLinks lanza (fuente caída)
    ) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.chispa"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Movie)

        private fun sr(title: String, year: Int, slug: String) =
            newMovieSearchResponse(title, "$mainUrl/$slug") {
                this.year = year
                this.posterUrl = posters[slug]?.let { "file://$it" }
            }

        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
            newHomePageResponse(row, works.map { sr(it.first, it.second, it.third) }, false)

        override suspend fun search(query: String): List<SearchResponse> =
            works.filter { it.first.contains(query, true) || query.contains(it.first, true) }
                .map { sr(it.first, it.second, it.third) }

        override suspend fun load(url: String): LoadResponse? {
            val slug = url.substringAfterLast("/")
            val w = works.firstOrNull { it.third == slug } ?: return null
            return newMovieLoadResponse(w.first, url, TvType.Movie, dataUrl = "$name|$slug") {
                this.year = w.second
                this.posterUrl = posters[slug]?.let { "file://$it" }
            }
        }

        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            val slug = data.substringAfterLast("|")
            if (failSlug != null && slug.startsWith(failSlug)) {
                throw RuntimeException("fuente $name caída (prueba)")
            }
            callback(newExtractorLink(serverName, serverName, clipUrl, ExtractorLinkType.VIDEO) {
                this.quality = this@UiMovieProvider.quality
            })
            return true
        }
    }

    // Serie con 4 medios DISTINTOS (clip propio por temporada, episodio y especial) y retardos por
    // episodio, para demostrar que el medio reproducido cambia y que una respuesta tardía del capítulo
    // anterior se descarta (§3).
    private class UiSeriesProvider(
        nombre: String,
        private val poster: String,
        private val clips: Map<String, String>,   // slug (s1e1...) -> clip URL
        private val delays: Map<String, Long> = emptyMap(),
    ) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.chispa"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.TvSeries)
        private fun sr() = newTvSeriesSearchResponse("La Serie Larga", "$mainUrl/serie", TvType.TvSeries) {
            this.year = 2021; this.posterUrl = "file://$poster"
        }

        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
            newHomePageResponse("Series", listOf(sr()), false)

        override suspend fun search(query: String): List<SearchResponse> =
            if ("La Serie Larga".contains(query, true) || query.contains("Serie", true)) listOf(sr()) else emptyList()

        override suspend fun load(url: String): LoadResponse {
            // Cuatro episodios con IDENTIDAD DE MEDIO distinta (clip propio) por capítulo, incluyendo uno
            // de "otra temporada" y un "especial". Van en una sola lista (una temporada) para que los
            // cuatro se vean sin depender del selector de temporada; la distinción temporada/episodio/
            // especial vive en la identidad del medio (epS1E1, epS1E2, epS2E1, epS0E1) y en el nombre.
            val eps = listOf(
                newEpisode("$name|s1e1", { this.season = 1; this.episode = 1; this.name = "Capítulo 1" }, false),
                newEpisode("$name|s1e2", { this.season = 1; this.episode = 2; this.name = "Capítulo 2" }, false),
                newEpisode("$name|s2e1", { this.season = 1; this.episode = 3; this.name = "T2 Capítulo 1" }, false),
                newEpisode("$name|s0e1", { this.season = 1; this.episode = 4; this.name = "Especial" }, false),
            )
            return newTvSeriesLoadResponse("La Serie Larga", url, TvType.TvSeries, eps) {
                this.year = 2021; this.posterUrl = "file://$poster"
            }
        }

        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            val slug = data.substringAfterLast("|")
            delays[slug]?.let { if (it > 0) delay(it) }
            val url = clips[slug] ?: clips.values.first()
            callback(newExtractorLink("SerieHD", "SerieHD ${slug.uppercase()}", url, ExtractorLinkType.VIDEO) {
                this.quality = 720
            })
            return true
        }
    }

    private class UiDocProvider(
        nombre: String, private val poster: String, private val clipUrl: String,
    ) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.chispa"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Documentary)
        private fun sr() = newMovieSearchResponse("El Documental", "$mainUrl/doc", TvType.Documentary) {
            this.year = 2022; this.posterUrl = "file://$poster"
        }

        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
            newHomePageResponse("Documentales", listOf(sr()), false)

        override suspend fun search(query: String): List<SearchResponse> =
            if ("El Documental".contains(query, true)) listOf(sr()) else emptyList()

        override suspend fun load(url: String): LoadResponse =
            newMovieLoadResponse("El Documental", url, TvType.Documentary, dataUrl = "$name|doc") {
                this.year = 2022; this.posterUrl = "file://$poster"
            }

        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            callback(newExtractorLink("DocHD", "DocHD", clipUrl, ExtractorLinkType.VIDEO) { this.quality = 1080 })
            return true
        }
    }

    private val registrados = ArrayList<MainAPI>()
    private lateinit var provSerie: UiSeriesProvider
    private lateinit var provDoc: UiDocProvider
    private lateinit var media: LocalMediaServer
    private lateinit var urlClipA: String
    private lateinit var urlClipB: String
    private lateinit var pComp: String
    private lateinit var pExA: String
    private lateinit var pExB: String

    private fun copyAsset(name: String, outName: String = name): File {
        val out = File(ctx.cacheDir, outName)
        instr.context.assets.open(name).use { input -> out.outputStream().use { input.copyTo(it) } }
        return out
    }

    /**
     * Servidor HTTP local (127.0.0.1) con Range y CONTEO de solicitudes por ruta. El reproductor real
     * (CS3IPlayer) resuelve los ExtractorLink de vídeo por Cronet (HTTP, no entiende file://); servidos
     * por http local, el reproductor REAL los carga de verdad. El conteo permite afirmar "cero del otro
     * proveedor" por red (0 solicitudes), no solo por la URL.
     */
    private class LocalMediaServer(private val files: Map<String, File>) {
        private var server: ServerSocket? = null
        @Volatile private var running = true
        var port = 0; private set
        private val counts = ConcurrentHashMap<String, AtomicInteger>()

        // Empareja por subcadena: la clave contada es la ruta completa ("clipB.mp4", "epS1E1.mp4") y la
        // prueba consulta por nombre corto ("clipB", "epS1E1").
        fun requestCount(name: String): Int =
            counts.entries.filter { it.key.contains(name) }.sumOf { it.value.get() }
        fun resetCounts() = counts.clear()

        fun start() {
            val s = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
            server = s; port = s.localPort
            Thread {
                while (running) {
                    val sock = try { s.accept() } catch (_: Throwable) { break }
                    Thread { runCatching { handle(sock) } }.apply { isDaemon = true }.start()
                }
            }.apply { isDaemon = true }.start()
        }

        fun stop() { running = false; runCatching { server?.close() } }

        private fun handle(sock: Socket) = sock.use {
            val inp = it.getInputStream().bufferedReader()
            val reqLine = inp.readLine() ?: return
            val path = reqLine.split(" ").getOrNull(1)?.trimStart('/') ?: return
            counts.getOrPut(path) { AtomicInteger(0) }.incrementAndGet()
            var rangeStart = 0L; var rangeEnd = -1L; var hasRange = false
            while (true) {
                val line = inp.readLine()
                if (line.isNullOrEmpty()) break
                if (line.startsWith("Range:", true)) {
                    hasRange = true
                    val r = line.substringAfter("bytes=").trim()
                    rangeStart = r.substringBefore("-").toLongOrNull() ?: 0L
                    rangeEnd = r.substringAfter("-").toLongOrNull() ?: -1L
                }
            }
            val out = it.getOutputStream()
            val file = files[path]
            if (file == null || !file.exists()) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush(); return
            }
            val len = file.length()
            val end = if (rangeEnd in 0 until len) rangeEnd else len - 1
            val start = if (rangeStart in 0..end) rangeStart else 0L
            val count = end - start + 1
            val header = StringBuilder()
            if (hasRange) {
                header.append("HTTP/1.1 206 Partial Content\r\n")
                header.append("Content-Range: bytes $start-$end/$len\r\n")
            } else header.append("HTTP/1.1 200 OK\r\n")
            header.append("Accept-Ranges: bytes\r\n")
            header.append("Content-Type: video/mp4\r\n")
            header.append("Content-Length: $count\r\n")
            header.append("Connection: close\r\n\r\n")
            out.write(header.toString().toByteArray())
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(start)
                val buf = ByteArray(64 * 1024)
                var remaining = count
                while (remaining > 0) {
                    val read = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (read <= 0) break
                    out.write(buf, 0, read); remaining -= read
                }
            }
            out.flush()
        }
    }

    @Before
    fun preparar() {
        shotsDir = File(ctx.filesDir, "chispa-capturas").apply { mkdirs() }
        val fA = copyAsset("clipA.mp4")
        val fB = copyAsset("clipB.mp4")
        // Rutas DISTINTAS por obra/episodio (identidad de medio distinta), sobre dos ficheros reales.
        media = LocalMediaServer(
            mapOf(
                "clipA.mp4" to fA, "clipB.mp4" to fB,
                "epS1E1.mp4" to fA, "epS1E2.mp4" to fB, "epS2E1.mp4" to fA, "epS0E1.mp4" to fB,
                "doc.mp4" to fA,
            )
        ).also { it.start() }
        urlClipA = "http://127.0.0.1:${media.port}/clipA.mp4"
        urlClipB = "http://127.0.0.1:${media.port}/clipB.mp4"
        pComp = copyAsset("poster_compartida.png").absolutePath
        pExA = copyAsset("poster_exA.png").absolutePath
        pExB = copyAsset("poster_exB.png").absolutePath
        val pSerie = copyAsset("poster_serie.png").absolutePath
        val pDoc = copyAsset("poster_doc.png").absolutePath

        // Perfil de prueba EN ESPAÑOL (encargo §1): así un usuario con español ve TODO en español,
        // incluidos los botones y filtros del propio programa (sus textos ya están en values-b+es).
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putString(ctx.getString(R.string.locale_key), "es").commit()

        setKey(HAS_DONE_SETUP_KEY, true)
        setKey(
            com.lagradost.cloudstream3.plugins.PLUGINS_KEY,
            arrayOf(
                com.lagradost.cloudstream3.plugins.PluginData(
                    internalName = "chispa-ui-test", url = null, isOnline = false, filePath = "", version = 1
                )
            )
        )
        DataStoreHelper.currentHomePage = "None"

        // "Continuar viendo" con progreso + "Mi lista": se siembran para que el Inicio de TV las muestre
        // pobladas en la captura (son funciones estándar del programa; acá se demuestran con datos de
        // prueba y pósteres locales). Protegido: si algo no encaja, el Inicio sigue saliendo igual.
        runCatching { sembrarContinuarViendoYMiLista() }

        provSerie = UiSeriesProvider(
            "ProvSerie", pSerie,
            clips = mapOf(
                "s1e1" to "http://127.0.0.1:${media.port}/epS1E1.mp4",
                "s1e2" to "http://127.0.0.1:${media.port}/epS1E2.mp4",
                "s2e1" to "http://127.0.0.1:${media.port}/epS2E1.mp4",
                "s0e1" to "http://127.0.0.1:${media.port}/epS0E1.mp4",
            ),
            // El capítulo de la 2.ª temporada responde tarde: sirve para probar que, si se cambia de
            // episodio antes de que llegue, su respuesta vieja se descarta (no reproduce el anterior).
            delays = mapOf("s2e1" to 2500L),
        )
        provDoc = UiDocProvider("ProvDoc", pDoc, "http://127.0.0.1:${media.port}/doc.mp4")
        registrar(provSerie); registrar(provDoc)
    }

    private fun sembrarContinuarViendoYMiLista() {
        // Continuar viendo (con progreso): el Inicio lee el caché de encabezados + la posición guardada.
        val idResume = 900001
        setKey(
            DOWNLOAD_HEADER_CACHE, idResume.toString(),
            DownloadObjects.DownloadHeaderCached(
                apiName = "ProvA", url = "https://ProvA.chispa/comp", type = TvType.Movie,
                name = "Película Compartida", poster = "file://$pComp",
                cacheTime = System.currentTimeMillis(), id = idResume,
            )
        )
        DataStoreHelper.setLastWatched(idResume, idResume, null, null)
        DataStoreHelper.setViewPos(idResume, 420_000L, 1_200_000L) // ~35% de progreso
        // Mi lista (marcada como "viendo", el filtro por defecto del Inicio en TV).
        val idLista = 900002
        DataStoreHelper.setResultWatchState(idLista, WatchType.WATCHING.internalId)
        DataStoreHelper.setBookmarkedData(
            idLista,
            DataStoreHelper.BookmarkedData(
                bookmarkedTime = System.currentTimeMillis(), id = idLista,
                latestUpdatedTime = System.currentTimeMillis(), name = "Solo A",
                url = "https://ProvA.chispa/exa", apiName = "ProvA", type = TvType.Movie,
                posterUrl = "file://$pExA", year = 2020,
            )
        )
    }

    private fun registrar(api: MainAPI) {
        APIHolder.allProviders.add(api); APIHolder.addPluginMapping(api); registrados.add(api)
    }

    /** Siembra las dos pelis A y B (A tiene "Solo A", B tiene "Solo B", ambas la "Película Compartida").
     * [aPrimario]=true registra A antes que B (A es el primario de la ficha, índice 0). failSharedA hace
     * caer A al resolver la obra compartida (para probar aislamiento del fallo). */
    private fun sembrarPeliculas(aPrimario: Boolean, failSharedA: Boolean = false) {
        val provA = UiMovieProvider(
            "ProvA", "Películas",
            listOf(Triple("Película Compartida", 2023, "comp"), Triple("Solo A", 2020, "exa")),
            mapOf("comp" to pComp, "exa" to pExA), "ServidorA", urlClipA, 1080,
            failSlug = if (failSharedA) "comp" else null,
        )
        val provB = UiMovieProvider(
            "ProvB", "Películas",
            listOf(Triple("Película Compartida", 2023, "comp"), Triple("Solo B", 2019, "exb")),
            mapOf("comp" to pComp, "exb" to pExB), "ServidorB", urlClipB, 480,
        )
        if (aPrimario) { registrar(provA); registrar(provB) } else { registrar(provB); registrar(provA) }
    }

    @After
    fun limpiar() {
        runCatching { media.stop() }
        registrados.forEach { APIHolder.removePluginMapping(it); APIHolder.allProviders.remove(it) }
        registrados.clear()
        // Purga de seguridad: ningún proveedor de prueba debe quedar registrado para la siguiente prueba
        // (el proceso de la app es el mismo entre pruebas y APIHolder es estático).
        runCatching {
            APIHolder.allProviders.filter { it.name.startsWith("Prov") }.toList().forEach {
                APIHolder.removePluginMapping(it); APIHolder.allProviders.remove(it)
            }
        }
    }

    private fun forzarLayout(tv: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(ctx).edit()
            .putInt(ctx.getString(R.string.app_layout_key), if (tv) 1 else 0).commit()
        onMain { ctx.updateTv() }
    }

    private fun navController(act: androidx.fragment.app.FragmentActivity) =
        (act.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment).navController

    private fun buscarYContar(act: androidx.fragment.app.FragmentActivity, query: String): Int {
        onMain { navController(act).navigate(R.id.navigation_search) }
        waitUntil { act.findViewById<EditText?>(R.id.main_search) != null }
        onMain {
            when (val v = act.findViewById<View>(R.id.main_search)) {
                is androidx.appcompat.widget.SearchView -> v.setQuery(query, true)
                is EditText -> v.setText(query)
                else -> {}
            }
        }
        val grid = { act.findViewById<RecyclerView?>(R.id.search_autofit_results) }
        waitUntil(timeoutMs = 15000) { (grid()?.adapter?.itemCount ?: 0) > 0 }
        return onMainGet { grid()?.adapter?.itemCount ?: 0 }
    }

    private fun abrirResultadoCero(act: androidx.fragment.app.FragmentActivity) {
        onMain {
            val grid = act.findViewById<RecyclerView>(R.id.search_autofit_results)
            grid.findViewHolderForAdapterPosition(0)?.itemView?.performClick()
        }
    }

    /**
     * Abre la ficha del proveedor EXACTO (apiName+url), igual que hace la app al abrir un resultado, pero
     * de forma DETERMINISTA: así el primario de la ficha es el que la prueba exige (p. ej. A en índice 0),
     * sin depender del orden no determinista con que el buscador fusiona la carátula compartida.
     */
    private fun abrirFichaDirecta(act: androidx.fragment.app.FragmentActivity, apiName: String, url: String, name: String) {
        onMain { act.loadResult(url, apiName, name) }
        instr.waitForIdleSync()
    }

    private fun ensureEpisodesVisible(act: androidx.fragment.app.FragmentActivity) {
        // En TV los episodios pueden estar plegados tras un botón "ver episodios".
        val boton = act.findViewById<View?>(R.id.result_episodes_show_button)
        if (boton != null && onMainGet { boton.isShown }) {
            onMain { boton.performClick() }
            instr.waitForIdleSync(); Thread.sleep(300)
        }
    }

    private fun serversList(act: androidx.fragment.app.FragmentActivity): RecyclerView? =
        act.findViewById(R.id.result_servers_list)

    private fun clickEpisode(act: androidx.fragment.app.FragmentActivity, pos: Int): Boolean {
        ensureEpisodesVisible(act)
        // Esperar a que el episodio en esa posición exista en la lista (se cargó la ficha de la serie).
        waitUntil(timeoutMs = 20000) {
            (act.findViewById<RecyclerView?>(R.id.result_episodes)?.adapter?.itemCount ?: 0) > pos
        }
        repeat(25) {
            onMain {
                val rv = act.findViewById<RecyclerView?>(R.id.result_episodes)
                rv?.scrollToPosition(pos)
            }
            instr.waitForIdleSync(); Thread.sleep(200)
            val ok = onMainGet {
                val rv = act.findViewById<RecyclerView?>(R.id.result_episodes) ?: return@onMainGet false
                val view = rv.findViewHolderForAdapterPosition(pos)?.itemView
                    ?: rv.layoutManager?.findViewByPosition(pos)
                    ?: return@onMainGet false
                view.performClick(); true
            }
            if (ok) return true
        }
        return false
    }

    private fun landscape(act: androidx.fragment.app.FragmentActivity) {
        onMain { act.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        // Esperar a que la PANTALLA FÍSICA quede horizontal antes de seguir o capturar. El reproductor
        // pudo girar el dispositivo y la animación de giro tarda; una captura tomada durante el giro sale
        // de lado o en marco vertical (defecto de tv-5 en corridas previas). Se toman capturas de prueba
        // y solo se sigue cuando el buffer real es más ancho que alto, que es justo la condición de que la
        // foto definitiva salga derecha.
        val limite = android.os.SystemClock.uptimeMillis() + 10000
        while (android.os.SystemClock.uptimeMillis() < limite) {
            instr.waitForIdleSync()
            val bmp = try { instr.uiAutomation.takeScreenshot() } catch (_: Throwable) { null }
            if (bmp != null) {
                val horizontal = bmp.width > bmp.height
                bmp.recycle()
                if (horizontal) break
            }
            Thread.sleep(300)
        }
        Thread.sleep(400)
        instr.waitForIdleSync()
    }

    // El panel de servidores (TV y móvil) usa SelectAdaptor sobre result_servers_list; sus ítems son
    // Pair<UiText?, FichaServerOption> y la lista viva se expone como immutableCurrentList (NoStateAdapter).
    // Su orden es el del resolver (primario primero), así que el índice i del RecyclerView == opción i.
    @Suppress("UNCHECKED_CAST")
    private fun serverOptions(act: androidx.fragment.app.FragmentActivity): List<FichaServerOption> =
        onMainGet {
            val rv = serversList(act) ?: return@onMainGet emptyList()
            val adapter = rv.adapter ?: return@onMainGet emptyList()
            val items = try {
                val m = adapter.javaClass.methods.firstOrNull { it.name == "getImmutableCurrentList" }
                (m?.invoke(adapter) as? List<*>)
            } catch (_: Throwable) { null }
            items?.mapNotNull { (it as? Pair<*, *>)?.second as? FichaServerOption } ?: emptyList()
        }

    private fun focusedServerIndex(act: androidx.fragment.app.FragmentActivity): Int = onMainGet {
        val rv = serversList(act) ?: return@onMainGet -1
        val focused = act.currentFocus
        for (i in 0 until (rv.adapter?.itemCount ?: 0)) {
            val vh = rv.findViewHolderForAdapterPosition(i) ?: continue
            if (vh.itemView.hasFocus()) return@onMainGet i
            if (focused != null && (vh.itemView == focused || isAncestor(vh.itemView, focused))) return@onMainGet i
        }
        -1
    }

    private fun opcionEnfocada(act: androidx.fragment.app.FragmentActivity): FichaServerOption? {
        val i = focusedServerIndex(act)
        return if (i < 0) null else serverOptions(act).getOrNull(i)
    }

    private fun isAncestor(parent: View, child: View): Boolean {
        var p: Any? = child
        while (p is View) { if (p == parent) return true; p = p.parent }
        return false
    }

    /**
     * Mueve el foco (SOLO con cruceta) hasta la fila cuyo proveedor es [wantOrigin], verificando por
     * IDENTIDAD en cada paso. El panel es una lista vertical: se entra con ABAJO desde el botón
     * Reproducir y se baja/sube hasta la fila objetivo. NO usa performClick/requestFocus/scroll.
     */
    private fun enfocarFilaPorIdentidad(act: androidx.fragment.app.FragmentActivity, wantOrigin: String, maxSteps: Int = 16): Boolean {
        var i = 0
        while (focusedServerIndex(act) < 0 && i++ < maxSteps) dpad(KeyEvent.KEYCODE_DPAD_DOWN)
        i = 0
        while (i++ < maxSteps) {
            if (opcionEnfocada(act)?.origin == wantOrigin) return true
            val cur = focusedServerIndex(act)
            val target = serverOptions(act).indexOfFirst { it.origin == wantOrigin }
            if (target < 0) return false
            val before = cur
            when {
                cur < 0 -> dpad(KeyEvent.KEYCODE_DPAD_DOWN)
                cur < target -> dpad(KeyEvent.KEYCODE_DPAD_DOWN)
                else -> dpad(KeyEvent.KEYCODE_DPAD_UP)
            }
            if (focusedServerIndex(act) == before && before >= 0) instr.waitForIdleSync()
        }
        return opcionEnfocada(act)?.origin == wantOrigin
    }

    private fun lanzarAppFlujoReal(): MainActivity {
        val monitor = instr.addMonitor(MainActivity::class.java.name, null, false)
        val intent = Intent(Intent.ACTION_MAIN).apply {
            setClassName(ctx, "com.lagradost.cloudstream3.ui.account.AccountSelectActivity2")
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
        onMain { ctx.startActivity(intent) }
        val main = monitor.waitForActivityWithTimeout(60000) as? MainActivity
            ?: error("no se abrió MainActivity por el flujo real de launcher")
        instr.removeMonitor(monitor)
        return main
    }

    // ---- Lectores del reproductor real + enganche de primer fotograma ----------------------------

    private fun enReproductor(act: androidx.fragment.app.FragmentActivity): Boolean = playerFragment(act) != null

    private fun playerFragment(act: androidx.fragment.app.FragmentActivity): GeneratorPlayer? {
        val host = act.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) ?: return null
        return host.childFragmentManager.fragments.lastOrNull { it is GeneratorPlayer } as? GeneratorPlayer
    }

    private fun waitUntilPlayer(act: androidx.fragment.app.FragmentActivity): Any? {
        waitUntil(timeoutMs = 15000) { onMainGet { playerFragment(act)?.player } != null }
        return onMainGet { playerFragment(act)?.player }
    }

    private fun playerPosition(player: Any): Long =
        (player.javaClass.methods.firstOrNull { it.name == "getPosition" }?.invoke(player) as? Long) ?: -1L

    private fun playerDuration(player: Any): Long =
        (player.javaClass.methods.firstOrNull { it.name == "getDuration" }?.invoke(player) as? Long) ?: -1L

    private fun videoTrackPresent(player: Any): Boolean = try {
        val tracks = player.javaClass.methods.first { it.name == "getVideoTracks" }.invoke(player)
        val cur = tracks.javaClass.methods.first { it.name == "getCurrentVideoTrack" }.invoke(tracks)
        cur != null
    } catch (_: Throwable) {
        (playerPosition(player) >= 0)
    }

    private fun playerCurrentLinkUrl(player: Any): String? = try {
        val f = player.javaClass.getDeclaredField("currentLink").apply { isAccessible = true }
        val link = f.get(player)
        link?.javaClass?.methods?.first { it.name == "getUrl" }?.invoke(link) as? String
    } catch (_: Throwable) {
        null
    }

    /** Engancha onRenderedFirstFrame del ExoPlayer de producción (primer fotograma REAL). Se engancha
     * en cuanto el reproductor existe, ANTES de que pinte, para no perderse el evento. */
    private fun engancharPrimerFotograma(player: Any): AtomicBoolean {
        val flag = AtomicBoolean(false)
        onMain {
            try {
                val f = player.javaClass.getDeclaredField("exoPlayer").apply { isAccessible = true }
                val exo = f.get(player) as? androidx.media3.common.Player ?: return@onMain
                exo.addListener(object : androidx.media3.common.Player.Listener {
                    override fun onRenderedFirstFrame() { flag.set(true) }
                })
                if ((exo.videoSize.width) > 0) flag.set(true)
            } catch (_: Throwable) {
            }
        }
        return flag
    }

    /**
     * Reproduce la fila [wantOrigin] eligiéndola SOLO con cruceta+OK (por identidad), y comprueba sobre
     * el reproductor REAL: el medio que recibe es [wantClip], NUNCA [otherClip] (por URL y por CONTEO de
     * solicitudes del otro = 0). Con [rigor] exige además primer fotograma real y avance de posición.
     * Devuelve el reproductor para comprobaciones extra (foco al volver).
     */
    private fun elegirConCrucetaYReproducir(
        act: androidx.fragment.app.FragmentActivity,
        wantOrigin: String, wantClip: String, otherClip: String, rigor: Boolean,
    ): Any {
        assertTrue("la cruceta deja el foco en la fila de $wantOrigin (por identidad)",
            enfocarFilaPorIdentidad(act, wantOrigin))
        val antes = opcionEnfocada(act)
        assertTrue("foco en $wantOrigin ANTES de OK (identidad=${antes?.origin})", antes?.origin == wantOrigin)
        media.resetCounts()
        dpad(KeyEvent.KEYCODE_DPAD_CENTER)

        val abrio = waitUntil(timeoutMs = 20000) { enReproductor(act) }
        assertTrue("se abrió el reproductor real de la app", abrio)
        val player = waitUntilPlayer(act)
        assertTrue("el reproductor expone su motor", player != null)
        val primerFotograma = engancharPrimerFotograma(player!!)

        waitUntil(timeoutMs = 25000) {
            val u = onMainGet { playerCurrentLinkUrl(player) } ?: ""
            u.contains(wantClip)
        }
        val url = onMainGet { playerCurrentLinkUrl(player) } ?: ""
        assertTrue("el reproductor real reproduce $wantClip: $url", url.contains(wantClip))
        assertFalse("el reproductor real NUNCA recibió $otherClip: $url", url.contains(otherClip))

        if (rigor) {
            val arranco = waitUntil(timeoutMs = 25000) {
                onMainGet { playerDuration(player) > 0 }
            }
            val dur = onMainGet { playerDuration(player) }
            val pos0 = onMainGet { playerPosition(player) }
            val ff = waitUntil(timeoutMs = 20000) { primerFotograma.get() }
            Thread.sleep(1500)
            val pos1 = onMainGet { playerPosition(player) }
            val pista = onMainGet { videoTrackPresent(player) }
            android.util.Log.i("ChispaIntegral",
                "reproducir $wantOrigin: arranco=$arranco primerFotograma=$ff pista=$pista dur=$dur pos=$pos0->$pos1")
            assertTrue("el reproductor real parseó el medio (duración=$dur ms)", dur > 0)
            assertTrue("la posición avanzó ($pos0 -> $pos1 ms)", pos1 > pos0)
            assertTrue("el reproductor real renderizó el PRIMER FOTOGRAMA (onRenderedFirstFrame)", ff)
        }
        // Solicitudes reales por red: al clip elegido se le pidió; al otro, CERO.
        val nWant = media.requestCount(wantClip)
        val nOther = media.requestCount(otherClip)
        android.util.Log.i("ChispaIntegral", "solicitudes: $wantClip=$nWant $otherClip=$nOther")
        assertTrue("se solicitó por red el clip elegido ($wantClip=$nWant)", nWant >= 1)
        assertEquals("CERO solicitudes del otro proveedor ($otherClip)", 0, nOther)
        return player
    }

    // ================================ PRUEBAS ================================

    @Test
    fun tv_inicioPoblado_espanol_caratulas_unaSolaPorObra() {
        forzarLayout(true)
        sembrarPeliculas(aPrimario = true)
        val act = lanzarAppFlujoReal()
        try {
            landscape(act)
            // Un usuario con español ve el programa en español (textos propios del programa, no solo los
            // míos): la actividad resuelve los recursos a español.
            assertEquals("el perfil de prueba está en español (Buscar)", "Buscar", act.getString(R.string.title_search))
            assertEquals("categorías en español (Películas)", "Películas", act.getString(R.string.movies))
            assertEquals("categorías en español (Documentales)", "Documentales", act.getString(R.string.documentaries))

            val vm = onMainGet {
                ViewModelProvider(act)[com.lagradost.cloudstream3.ui.home.HomeViewModel::class.java]
            }
            fun filasModelo(): Int = onMainGet {
                (vm.page.value as? com.lagradost.cloudstream3.mvvm.Resource.Success)?.value?.size ?: 0
            }
            // El catálogo combinado del Inicio carga filas Y se dibujan carátulas (pósteres locales).
            val pobló = waitUntil(timeoutMs = 120000) {
                filasModelo() >= 3 && contarImagenes(act.findViewById(android.R.id.content)) >= 3
            }
            val filasData = filasModelo()
            val caratulas = onMainGet { contarImagenes(act.findViewById(android.R.id.content)) }
            android.util.Log.i("ChispaIntegral", "tv-inicio: filas=$filasData caratulas=$caratulas poblo=$pobló")
            val tv1 = shot("tv-1-inicio")
            assertTrue("el Inicio en TV se pobló y dibujó carátulas (filas=$filasData, carátulas=$caratulas)",
                filasData >= 3 && caratulas >= 3)

            // Navegar con la cruceta: DERECHA entra del riel lateral al contenido (enfoca el destacado) y
            // ABAJO baja por las filas de carátulas, que quedan enfocadas (foco visible con cruceta). La
            // segunda captura DEBE ser distinta de la primera (antes salían idénticas byte a byte).
            dpad(KeyEvent.KEYCODE_DPAD_RIGHT)
            Thread.sleep(300)
            repeat(3) { dpad(KeyEvent.KEYCODE_DPAD_DOWN); Thread.sleep(250) }
            Thread.sleep(500)
            val tv1b = shot("tv-1b-inicio-filas")
            assertTrue("tv-1 y tv-1b deben ser capturas DISTINTAS (navegación real por filas)",
                tv1 != null && tv1b != null && !tv1.contentEquals(tv1b))

            // Buscar reúne las fuentes en UNA sola carátula por obra (A y B comparten la obra).
            val n = buscarYContar(act, "Compartida")
            shot("tv-2-buscar-una-caratula")
            assertEquals("Buscar muestra UNA sola carátula de la obra compartida", 1, n)
            // Las obras EXCLUSIVAS de cada proveedor siguen accesibles (no las borra la deduplicación).
            assertEquals("la exclusiva de A sigue accesible", 1, buscarYContar(act, "Solo A"))
            assertEquals("la exclusiva de B sigue accesible", 1, buscarYContar(act, "Solo B"))
        } finally {
            onMain { act.finish() }
        }
    }

    @Test
    fun tv_ficha_cruceta_eligeB_reproduceB_ceroA_focoAlVolver() {
        forzarLayout(true)
        sembrarPeliculas(aPrimario = true)
        val act = lanzarAppFlujoReal()
        try {
            landscape(act)
            // Ficha del proveedor A como primario (determinista): A índice 0, B índice 1.
            abrirFichaDirecta(act, "ProvA", "https://ProvA.chispa/comp", "Película Compartida")

            // La ficha reúne A (primario, 1080p) + B (otro origen, 480p). Orden ESTABLE: A índice 0, B 1.
            val hayPanel = waitUntil(timeoutMs = 25000) { (serversList(act)?.adapter?.itemCount ?: 0) >= 2 }
            assertTrue("el panel reúne A y B", hayPanel)
            val opts = serverOptions(act)
            assertTrue("A en índice 0 (1080p): ${opts.map { it.origin }}",
                opts.getOrNull(0)?.origin == "ProvA" && opts[0].link.quality == 1080)
            assertTrue("B en índice 1 (480p): ${opts.map { it.origin }}",
                opts.getOrNull(1)?.origin == "ProvB" && opts[1].link.quality == 480)
            // Bajar con la cruceta para que las filas de servidores (A y B) queden a la vista en la captura.
            dpad(KeyEvent.KEYCODE_DPAD_DOWN)
            waitUntil(timeoutMs = 8000) { focusedServerIndex(act) >= 0 }
            Thread.sleep(700)
            shot("tv-3-ficha-panel-A-y-B")

            // Se elige B (2.ª opción, menor prioridad) SOLO con cruceta + OK, por identidad. Reproductor
            // real: reproduce B (primer fotograma + avance) y CERO solicitudes de A.
            val player = elegirConCrucetaYReproducir(
                act, wantOrigin = "ProvB", wantClip = "clipB", otherClip = "clipA", rigor = true
            )
            shot("tv-4-reproduciendo-B")

            // Atrás: volver a la ficha. El foco regresa a la fila de B (por identidad, no por índice).
            onMain { act.onBackPressedDispatcher.onBackPressed() }
            val volvio = waitUntil(timeoutMs = 15000) { !enReproductor(act) && (serversList(act)?.adapter?.itemCount ?: 0) >= 2 }
            assertTrue("se volvió a la ficha", volvio)
            val focoVuelveB = waitUntil(timeoutMs = 8000) { opcionEnfocada(act)?.origin == "ProvB" }
            val idDespues = opcionEnfocada(act)
            android.util.Log.i("ChispaIntegral", "regreso: foco=${idDespues?.origin} idx=${focusedServerIndex(act)}")
            // Re-forzar horizontal antes de capturar: el reproductor pudo girar; así la foto sale derecha
            // y de ESTA ejecución (no se rota después).
            landscape(act)
            shotLandscape("tv-5-regreso-foco-en-B")
            assertTrue("al volver, el foco está en la fila de B (identidad=${idDespues?.origin})", focoVuelveB)
            assertTrue("el reproductor seguía siendo el de la app", player.javaClass.simpleName.contains("CS3IPlayer"))
        } finally {
            onMain { act.finish() }
        }
    }

    @Test
    fun tv_ficha_control_eligeA_ceroB() {
        forzarLayout(true)
        sembrarPeliculas(aPrimario = true)
        val act = lanzarAppFlujoReal()
        try {
            landscape(act)
            abrirFichaDirecta(act, "ProvA", "https://ProvA.chispa/comp", "Película Compartida")
            waitUntil(timeoutMs = 25000) { (serversList(act)?.adapter?.itemCount ?: 0) >= 2 }
            // CONTROL: elegir A (índice 0). Debe reproducir A y CERO de B. Demuestra que el arnés no está
            // amañado hacia B: elige por identidad lo que se pida.
            elegirConCrucetaYReproducir(act, "ProvA", "clipA", "clipB", rigor = false)
        } finally {
            onMain { act.finish() }
        }
    }

    @Test
    fun tv_ficha_ordenInvertido_B_primario_eligeA() {
        forzarLayout(true)
        sembrarPeliculas(aPrimario = false) // B llega primero (primario), A después
        val act = lanzarAppFlujoReal()
        try {
            landscape(act)
            // B como primario de la ficha (orden invertido): B índice 0, A índice 1.
            abrirFichaDirecta(act, "ProvB", "https://ProvB.chispa/comp", "Película Compartida")
            waitUntil(timeoutMs = 25000) { (serversList(act)?.adapter?.itemCount ?: 0) >= 2 }
            val opts = serverOptions(act)
            // Orden invertido: ahora B es el primario (índice 0) y A el otro origen (índice 1).
            assertTrue("orden invertido: B primero", opts.getOrNull(0)?.origin == "ProvB")
            assertTrue("orden invertido: A después", opts.getOrNull(1)?.origin == "ProvA")
            // Se elige A (ahora en índice 1) por identidad con cruceta: reproduce A, cero B, aun invertido.
            elegirConCrucetaYReproducir(act, "ProvA", "clipA", "clipB", rigor = false)
        } finally {
            onMain { act.finish() }
        }
    }

    @Test
    fun tv_ficha_falloA_aislado_B_reproduce() {
        forzarLayout(true)
        // Obra EXCLUSIVA de esta prueba ("Peli Caida") para que la caché de enlaces de otras pruebas no
        // la sirva. B es el primario (funciona); A es el otro origen y su fuente CAE al resolver. A debe
        // quedar aislado (sin opción rota en el panel) y B reproducible.
        val provAf = UiMovieProvider(
            "ProvAf", "Películas", listOf(Triple("Peli Caida", 2023, "caida")),
            mapOf("caida" to pComp), "ServidorAf", urlClipA, 1080, failSlug = "caida",
        )
        val provBf = UiMovieProvider(
            "ProvBf", "Películas", listOf(Triple("Peli Caida", 2023, "caida")),
            mapOf("caida" to pComp), "ServidorBf", urlClipB, 480,
        )
        registrar(provBf); registrar(provAf)
        val act = lanzarAppFlujoReal()
        try {
            landscape(act)
            // B primario (funciona); A es el otro origen y su loadLinks de "caida" LANZA.
            abrirFichaDirecta(act, "ProvBf", "https://ProvBf.chispa/caida", "Peli Caida")
            val hayB = waitUntil(timeoutMs = 25000) { serverOptions(act).any { it.origin == "ProvBf" } }
            assertTrue("B resuelve aunque A falle", hayB)
            // Dar tiempo a que A (el otro) intente y falle; su fallo no debe meter una opción.
            Thread.sleep(1500)
            val opts = serverOptions(act)
            assertFalse("A quedó aislado (su fallo no mete una opción rota): ${opts.map { it.origin }}",
                opts.any { it.origin == "ProvAf" })
            // Y B es reproducible (funcional), cero de A.
            elegirConCrucetaYReproducir(act, "ProvBf", "clipB", "clipA", rigor = false)
        } finally {
            onMain { act.finish() }
        }
    }

    @Test
    fun movil_inicio_buscar_ficha() {
        forzarLayout(false)
        sembrarPeliculas(aPrimario = true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var act: androidx.fragment.app.FragmentActivity
            scenario.onActivity { act = it }
            waitUntil(timeoutMs = 120000) { contarImagenes(act.findViewById(android.R.id.content)) >= 3 }
            shot("movil-1-inicio-poblado")
            assertEquals(1, buscarYContar(act, "Compartida"))
            shot("movil-2-buscar")
            abrirResultadoCero(act)
            val hayPanel = waitUntil(timeoutMs = 25000) { (serversList(act)?.adapter?.itemCount ?: 0) >= 2 }
            shot("movil-3-ficha-panel")
            assertTrue("la ficha móvil muestra el panel de servidores A y B", hayPanel)
        }
    }

    @Test
    fun movil_serie_episodios_distintos_y_tardio_descartado() {
        forzarLayout(false)
        sembrarPeliculas(aPrimario = true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var act: androidx.fragment.app.FragmentActivity
            scenario.onActivity { act = it }
            abrirFichaDirecta(act, "ProvSerie", "https://ProvSerie.chispa/serie", "La Serie Larga")
            ensureEpisodesVisible(act)
            val eps = { act.findViewById<RecyclerView?>(R.id.result_episodes) }
            val hayEps = waitUntil(timeoutMs = 25000) { (eps()?.adapter?.itemCount ?: 0) >= 4 }
            assertTrue("la serie lista sus 4 episodios (capítulos, T2 y especial)", hayEps)

            // Episodio 1 (rápido): su panel trae su propio medio (epS1E1). Se espera a que la PRIMERA
            // opción visible sea ya la de este episodio y se deja componer el frame antes de capturar.
            assertTrue("se tocó el capítulo 1", clickEpisode(act, 0))
            waitUntil(timeoutMs = 25000) { serverOptions(act).firstOrNull()?.link?.url?.contains("epS1E1") == true }
            val urlEp1 = serverOptions(act).firstOrNull()?.link?.url ?: ""
            Thread.sleep(800)
            shot("movil-serie-ep1-panel")
            assertTrue("el capítulo 1 trae su medio propio (epS1E1): $urlEp1", urlEp1.contains("epS1E1"))

            // Episodio 2 (rápido): su panel trae OTRO medio (epS1E2), distinto del capítulo 1.
            assertTrue("se tocó el capítulo 2", clickEpisode(act, 1))
            waitUntil(timeoutMs = 25000) { serverOptions(act).firstOrNull()?.link?.url?.contains("epS1E2") == true }
            val urlEp2 = serverOptions(act).firstOrNull()?.link?.url ?: ""
            Thread.sleep(800)
            shot("movil-serie-ep2-panel")
            assertTrue("el capítulo 2 cambia el medio (epS1E2, distinto de ep1): $urlEp2",
                urlEp2.contains("epS1E2") && urlEp2 != urlEp1)
            assertTrue("las capturas de ep1 y ep2 deben diferir (panel por episodio)",
                run {
                    val a = File(shotsDir, "movil-serie-ep1-panel.png").readBytes()
                    val b = File(shotsDir, "movil-serie-ep2-panel.png").readBytes()
                    !a.contentEquals(b)
                })

            // Respuesta tardía descartada (§3): tocar el capítulo de la T2 (responde a los 2,5 s) y, antes
            // de que llegue, tocar el Especial (rápido). El panel debe quedar con el Especial; cuando por
            // fin llegue la respuesta vieja de la T2, NO debe pisar al Especial.
            assertTrue("se tocó la T2 (lenta)", clickEpisode(act, 2))
            Thread.sleep(300)
            assertTrue("se tocó el Especial (rápido)", clickEpisode(act, 3))
            waitUntil(timeoutMs = 25000) { serverOptions(act).any { it.link.url.contains("epS0E1") } }
            val urlEsp = serverOptions(act).firstOrNull()?.link?.url ?: ""
            assertTrue("el panel quedó en el Especial (epS0E1): $urlEsp", urlEsp.contains("epS0E1"))
            // Esperar a que venza el retardo de la T2 y comprobar que su respuesta vieja se descartó.
            Thread.sleep(3000)
            val urlFinal = serverOptions(act).firstOrNull()?.link?.url ?: ""
            assertTrue("la respuesta tardía de la T2 se descartó (sigue el Especial): $urlFinal",
                urlFinal.contains("epS0E1") && !urlFinal.contains("epS2E1"))
        }
    }

    @Test
    fun tv_serie_panelPorEpisodio_mediosDistintos() {
        forzarLayout(true)
        sembrarPeliculas(aPrimario = true)
        val act = lanzarAppFlujoReal()
        try {
            landscape(act)
            abrirFichaDirecta(act, "ProvSerie", "https://ProvSerie.chispa/serie", "La Serie Larga")
            ensureEpisodesVisible(act)
            val eps = { act.findViewById<RecyclerView?>(R.id.result_episodes) }
            assertTrue("la serie lista episodios en TV", waitUntil(timeoutMs = 25000) { (eps()?.adapter?.itemCount ?: 0) >= 2 })
            // Panel POR episodio en TV: el capítulo 1 trae su medio; el 2 cambia a OTRO medio.
            assertTrue("se tocó el capítulo 1 (TV)", clickEpisode(act, 0))
            assertTrue(waitUntil(timeoutMs = 25000) { serverOptions(act).firstOrNull()?.link?.url?.contains("epS1E1") == true })
            val u1 = serverOptions(act).firstOrNull()?.link?.url ?: ""
            Thread.sleep(800)
            shot("tv-6-serie-ep1-panel")
            assertTrue("capítulo 1 en TV trae epS1E1: $u1", u1.contains("epS1E1"))
            assertTrue("se tocó el capítulo 2 (TV)", clickEpisode(act, 1))
            assertTrue(waitUntil(timeoutMs = 25000) { serverOptions(act).firstOrNull()?.link?.url?.contains("epS1E2") == true })
            val u2 = serverOptions(act).firstOrNull()?.link?.url ?: ""
            Thread.sleep(800)
            shot("tv-7-serie-ep2-panel")
            assertTrue("capítulo 2 en TV cambia el medio (epS1E2 ≠ ep1): $u2", u2.contains("epS1E2") && u2 != u1)
            assertTrue("las capturas de ep1 y ep2 en TV deben diferir",
                run {
                    val a = File(shotsDir, "tv-6-serie-ep1-panel.png").readBytes()
                    val b = File(shotsDir, "tv-7-serie-ep2-panel.png").readBytes()
                    !a.contentEquals(b)
                })
        } finally {
            onMain { act.finish() }
        }
    }

    @Test
    fun movil_documental_reproduce() {
        forzarLayout(false)
        sembrarPeliculas(aPrimario = true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var act: androidx.fragment.app.FragmentActivity
            scenario.onActivity { act = it }
            abrirFichaDirecta(act, "ProvDoc", "https://ProvDoc.chispa/doc", "El Documental")
            val hayPanel = waitUntil(timeoutMs = 25000) { (serversList(act)?.adapter?.itemCount ?: 0) >= 1 }
            assertTrue("el documental muestra su panel de servidores", hayPanel)
            shot("movil-documental-panel")
            val opt = serverOptions(act).firstOrNull()
            assertTrue("el documental trae su medio (doc.mp4): ${opt?.link?.url}",
                opt?.link?.url?.contains("doc.mp4") == true)
        }
    }

    // --- utilidades de árbol de vistas ---

    private fun contarImagenes(root: View?): Int {
        root ?: return 0
        var n = 0
        fun walk(v: View) {
            if (v is android.widget.ImageView && v.drawable != null && v.width > 40 && v.height > 40) n++
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return n
    }

    private fun maxRecyclerItems(root: View?): Int {
        root ?: return 0
        var mx = 0
        fun walk(v: View) {
            if (v is RecyclerView) mx = maxOf(mx, v.adapter?.itemCount ?: 0)
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return mx
    }
}
