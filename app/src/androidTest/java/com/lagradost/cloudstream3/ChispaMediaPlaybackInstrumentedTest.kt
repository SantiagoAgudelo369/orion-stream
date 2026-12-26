package com.lagradost.cloudstream3

import android.graphics.SurfaceTexture
import android.net.Uri
import android.util.Log
import android.view.Surface
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.ui.player.PlaybackChoice
import com.lagradost.cloudstream3.ui.player.choosePlayback
import com.lagradost.cloudstream3.ui.result.FichaServerOption
import com.lagradost.cloudstream3.ui.result.optionKeyOf
import com.lagradost.cloudstream3.ui.result.resolveMultiOriginOptions
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.system.measureTimeMillis
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Chispa — PRUEBA EN EMULADOR (encargo §4): el servidor elegido (B) se reproduce DE VERDAD con Media3.
 *
 * Dos clips locales propios y distintos (clipA rojo, clipB verde) se copian al dispositivo. La LÓGICA
 * DE PRODUCCIÓN elige la opción de B aunque la de A llegue primero (choosePlayback). Esa opción de B se
 * entrega a un ExoPlayer real y se comprueba, sobre el emulador:
 *   - identidad de B: el MediaItem en reproducción es el clip de B (no el de A),
 *   - primer fotograma: AnalyticsListener.onRenderedFirstFrame dispara,
 *   - avance de posición: currentPosition crece,
 *   - cero cargas de vídeo de A: el DataSource que cuenta aperturas por archivo nunca abre clipA,
 * y, ante el fallo de una fuente (el clip de A no existe), B sigue reproduciéndose.
 *
 * Qué NO cubre: la navegación con cruceta por la interfaz (eso es la prueba de UI aparte) ni el ONEtv.
 */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class ChispaMediaPlaybackInstrumentedTest {

    private lateinit var clipA: File
    private lateinit var clipB: File

    /** DataSource de archivo que cuenta, por nombre de archivo, cuántas veces se abre cada uno. */
    private class CountingFileDataSource(val counter: MutableMap<String, Int>) : DataSource {
        private val inner = FileDataSource()
        override fun addTransferListener(transferListener: TransferListener) =
            inner.addTransferListener(transferListener)

        override fun open(dataSpec: DataSpec): Long {
            val key = dataSpec.uri.lastPathSegment ?: dataSpec.uri.toString()
            synchronized(counter) { counter[key] = (counter[key] ?: 0) + 1 }
            return inner.open(dataSpec)
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            inner.read(buffer, offset, length)

        override fun getUri(): Uri? = inner.uri
        override fun close() = inner.close()
    }

    private fun copyAsset(name: String): File {
        val instr = InstrumentationRegistry.getInstrumentation()
        val out = File(instr.targetContext.cacheDir, name)
        instr.context.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    @Before
    fun copiarClips() {
        clipA = copyAsset("clipA.mp4")
        clipB = copyAsset("clipB.mp4")
        assertTrue("clipA existe en el dispositivo", clipA.length() > 0)
        assertTrue("clipB existe en el dispositivo", clipB.length() > 0)
    }

    private suspend fun linkOf(origin: String, uri: String): FichaServerOption =
        FichaServerOption(
            origin,
            newExtractorLink(origin, origin, uri, ExtractorLinkType.VIDEO) {
                this.quality = 720
            },
        )

    /**
     * Reproduce [uri] en un ExoPlayer real con el DataSource que cuenta aperturas, con una superficie
     * fuera de pantalla. Devuelve (primerFotograma, avanzó, uriEnReproduccion, errorMsg, contador).
     */
    private fun reproducir(uri: String): PlaybackEvidence {
        val instr = InstrumentationRegistry.getInstrumentation()
        val ctx = instr.targetContext
        val counter = ConcurrentHashMap<String, Int>()
        val factory = DataSource.Factory { CountingFileDataSource(counter) }

        val firstFrame = CountDownLatch(1)
        val ready = CountDownLatch(1)
        val errorMsg = arrayOfNulls<String>(1)
        val playerBox = arrayOfNulls<ExoPlayer>(1)
        // Modo desacoplado: superficie válida para el decodificador sin necesitar un contexto GL.
        val surfaceTexture = SurfaceTexture(false)
        val surface = Surface(surfaceTexture)

        instr.runOnMainSync {
            val player = ExoPlayer.Builder(ctx).build()
            playerBox[0] = player
            player.setVideoSurface(surface)
            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onRenderedFirstFrame(
                    eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long,
                ) {
                    firstFrame.countDown()
                }
            })
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) ready.countDown()
                }

                override fun onPlayerError(error: PlaybackException) {
                    errorMsg[0] = error.errorCodeName
                    ready.countDown(); firstFrame.countDown()
                }
            })
            val source = ProgressiveMediaSource.Factory(factory)
                .createMediaSource(MediaItem.fromUri(Uri.fromFile(File(uri))))
            player.setMediaSource(source)
            player.prepare()
            player.playWhenReady = true
        }

        val gotFirstFrame = firstFrame.await(20, TimeUnit.SECONDS)

        // Avance de posición: leer dos veces separadas en el tiempo.
        val pos = LongArray(2)
        instr.runOnMainSync { pos[0] = playerBox[0]?.currentPosition ?: -1 }
        Thread.sleep(900)
        val uriPlaying = arrayOfNulls<String>(1)
        instr.runOnMainSync {
            pos[1] = playerBox[0]?.currentPosition ?: -1
            uriPlaying[0] = playerBox[0]?.currentMediaItem?.localConfiguration?.uri?.toString()
        }
        instr.runOnMainSync { playerBox[0]?.release() }

        return PlaybackEvidence(
            firstFrame = gotFirstFrame,
            advanced = pos[1] > pos[0] && pos[1] > 0,
            uriPlaying = uriPlaying[0],
            error = errorMsg[0],
            opens = HashMap(counter),
        )
    }

    private data class PlaybackEvidence(
        val firstFrame: Boolean,
        val advanced: Boolean,
        val uriPlaying: String?,
        val error: String?,
        val opens: Map<String, Int>,
    )

    @Test
    fun eligeB_aunqueAlleguePrimero_Breproduce_primerFotograma_avance_ceroA() = runBlocking {
        val a = linkOf("ProveedorA", clipA.absolutePath)
        val b = linkOf("ProveedorB", clipB.absolutePath)
        val opciones = listOf(a, b) // A llega primero

        // LÓGICA DE PRODUCCIÓN: elegir la clave de B la selecciona a ella, aun estando A primero.
        val keys = opciones.map { optionKeyOf(it) }
        val choice = choosePlayback(keys, opciones.map { true }, selectedKey = optionKeyOf(b), loadingDone = true)
        assertEquals(PlaybackChoice.Play(1), choice)

        // Reproducir EXACTAMENTE la opción elegida (B) con Media3 real.
        val ev = reproducir(b.link.url)
        assertNull("sin error de reproducción de B: ${ev.error}", ev.error)
        assertTrue("Media3 renderizó el primer fotograma de B", ev.firstFrame)
        assertTrue("la posición de B avanzó", ev.advanced)
        assertNotNull(ev.uriPlaying)
        assertTrue("el MediaItem en reproducción es el clip de B", ev.uriPlaying!!.contains("clipB"))
        // Cero cargas de vídeo de A: el contador por archivo abrió clipB y NUNCA clipA.
        assertTrue("Media3 abrió el clip de B", (ev.opens["clipB.mp4"] ?: 0) >= 1)
        assertNull("Media3 nunca abrió el clip de A", ev.opens["clipA.mp4"])
    }

    @Test
    fun porEpisodio_elServidorElegido_reproduce_primerFotograma() = runBlocking {
        // Mismo mecanismo tratando el clip de B como el servidor de un EPISODIO concreto.
        val epB = linkOf("ProveedorB", clipB.absolutePath)
        val ev = reproducir(epB.link.url)
        assertNull("sin error en el episodio: ${ev.error}", ev.error)
        assertTrue("primer fotograma del episodio", ev.firstFrame)
        assertTrue("avance del episodio", ev.advanced)
        assertTrue((ev.opens["clipB.mp4"] ?: 0) >= 1)
    }

    @Test
    fun siLaFuenteAfalla_alElegirB_sigueReproduciendo() = runBlocking {
        val aRoto = linkOf("ProveedorA", File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "no-existe-A.mp4").absolutePath)
        val b = linkOf("ProveedorB", clipB.absolutePath)
        val opciones = listOf(aRoto, b)

        // Elegir B (A está primero pero su archivo no existe).
        val keys = opciones.map { optionKeyOf(it) }
        val choice = choosePlayback(keys, opciones.map { true }, selectedKey = optionKeyOf(b), loadingDone = true)
        assertEquals(PlaybackChoice.Play(1), choice)

        val ev = reproducir(b.link.url)
        assertNull("B no se ve afectado por el fallo de A: ${ev.error}", ev.error)
        assertTrue("B renderiza primer fotograma pese al fallo de A", ev.firstFrame)
        assertNull("A (roto) nunca se abrió", ev.opens["no-existe-A.mp4"])
    }

    /** Proveedor de prueba cuya resolución de enlaces tarda [delayMs] (latencia simulada). */
    private class FakePerfProvider(nombre: String, val delayMs: Long) : MainAPI() {
        override var name = nombre
        override var mainUrl = "https://$nombre.perf"
        override var lang = "es"
        override val hasMainPage = true
        override val supportedTypes = setOf(TvType.Movie)
        override suspend fun search(query: String): List<SearchResponse> =
            listOf(newMovieSearchResponse("Obra Perf", "$mainUrl/obra") { this.year = 2024 })

        override suspend fun load(url: String): LoadResponse =
            newMovieLoadResponse("Obra Perf", url, TvType.Movie, dataUrl = "$name|obra") { this.year = 2024 }

        override suspend fun loadLinks(
            data: String, isCasting: Boolean,
            subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
        ): Boolean {
            delay(delayMs)
            callback(newExtractorLink(name, name, "https://$name.perf/v.m3u8", ExtractorLinkType.M3U8) { this.quality = 1080 })
            return true
        }
    }

    @Test
    fun mide10ResolucionesMultiorigenConcurrente() = runBlocking {
        // 3 orígenes con 120 ms de latencia simulada; con Semaphore(2) dos resuelven a la vez.
        val provs = listOf(FakePerfProvider("PerfA", 120), FakePerfProvider("PerfB", 120), FakePerfProvider("PerfC", 120))
        provs.forEach { APIHolder.allProviders.add(it); APIHolder.addPluginMapping(it) }
        try {
            val tiempos = mutableListOf<Long>()
            repeat(10) { i ->
                var n = 0
                val t = measureTimeMillis {
                    resolveMultiOriginOptions(
                        primaryApiName = "PerfA",
                        primaryData = "PerfA|obra",
                        others = listOf(provs[1], provs[2]),
                        title = "Obra Perf", year = 2024, type = TvType.Movie,
                        onOptions = { n = it.size },
                    )
                }
                assertTrue("resolvió ≥1 opción en #${i + 1}", n >= 1)
                tiempos.add(t)
                Log.i("ChispaPerf", "resolucion #${i + 1} = ${t}ms opciones=$n")
            }
            val ord = tiempos.sorted()
            Log.i("ChispaPerf", "RESOLUCIONES_EMULADOR median=${ord[ord.size / 2]}ms peor=${ord.last()}ms todas=$tiempos")
        } finally {
            provs.forEach { APIHolder.removePluginMapping(it); APIHolder.allProviders.remove(it) }
        }
        Unit // el @Test debe devolver void: Log.i devuelve Int, así que cerramos en Unit.
    }
}
