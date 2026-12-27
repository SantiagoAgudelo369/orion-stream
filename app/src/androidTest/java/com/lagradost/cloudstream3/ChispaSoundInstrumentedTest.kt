package com.lagradost.cloudstream3

import android.Manifest
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.navigation.fragment.NavHostFragment
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.ui.player.ExtractorUri
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.NoVideoGenerator
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.ui.setup.HAS_DONE_SETUP_KEY
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Orión: el sonido, en la app de verdad (su actividad, su reproductor y su red) sobre el emulador.
 *
 * Caso real del 27-dic-2026: una película abría con imagen y sin sonido porque la app
 * partía la lista de Voe y ponía sola la parte que solo trae imagen. Los videos los sirve un
 * servidor local; "mudo.mp4" no trae pista de sonido y "master.m3u8" lleva el sonido en una lista
 * aparte, igual que Voe.
 */
@RunWith(AndroidJUnit4::class)
@UnstableApi
class ChispaSoundInstrumentedTest {

    private val instr get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var server: AssetServer
    private val videoId = 990_127

    /** Entrega los archivos de assets/sonido por su nombre, sin importar la carpeta de la dirección. */
    private inner class AssetServer {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val requests = CopyOnWriteArrayList<String>()

        init {
            thread { while (true) socket.accept().let { client -> thread { runCatching { serve(client) } } } }
        }

        private fun thread(block: () -> Unit) =
            Thread { runCatching(block) }.apply { isDaemon = true }.start()

        fun url(path: String) = "http://127.0.0.1:${socket.localPort}/$path"
        fun stop() = socket.close()

        private fun serve(client: Socket) = client.use {
            val input = it.getInputStream().bufferedReader()
            val path = input.readLine().split(" ")[1].trimStart('/')
            val range = generateSequence { input.readLine()?.takeIf(String::isNotEmpty) }.toList()
                .firstOrNull { line -> line.startsWith("Range:", true) }?.substringAfter("bytes=")?.trim()
            requests += path
            if ("lento" in path) Thread.sleep(2_500)

            val out = it.getOutputStream()
            val name = path.substringBefore('?').substringAfterLast('/').substringAfterLast('~')
            val bytes = runCatching { instr.context.assets.open("sonido/$name").readBytes() }.getOrNull()
            if (bytes == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            val from = range?.substringBefore('-')?.toIntOrNull() ?: 0
            val to = minOf(range?.substringAfter('-')?.toIntOrNull() ?: bytes.lastIndex, bytes.lastIndex)
            val status = if (range == null) "200 OK" else "206 Partial Content"
            out.write(
                ("HTTP/1.1 $status\r\nAccept-Ranges: bytes\r\nContent-Range: bytes $from-$to/${bytes.size}\r\n" +
                        "Content-Length: ${to - from + 1}\r\nConnection: close\r\n\r\n").toByteArray()
            )
            out.write(bytes, from, to - from + 1)
            out.flush()
        }
    }

    private inner class Links(
        override val canSkipLoading: Boolean = false,
        private val block: suspend (callback: (ExtractorLink) -> Unit) -> Unit,
    ) : NoVideoGenerator(videoId) {
        override suspend fun generateLinks(
            clearCache: Boolean,
            sourceTypes: Set<ExtractorLinkType>,
            callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
            subtitleCallback: (SubtitleData) -> Unit,
            offset: Int,
            isCasting: Boolean,
        ): Boolean {
            block { callback(it to null) }
            return true
        }
    }

    private suspend fun link(name: String, path: String, quality: Int) =
        newExtractorLink(name, name, server.url(path), ExtractorLinkType.VIDEO) { this.quality = quality }

    @Before
    fun prepare() {
        server = AssetServer()
        setKey(HAS_DONE_SETUP_KEY, true)
        // En un emulador nuevo la app pide el permiso de archivos al abrir, y ese aviso la deja tapada
        listOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE).forEach {
            runCatching { instr.uiAutomation.grantRuntimePermission(instr.targetContext.packageName, it) }
        }
    }

    @After
    fun clean() {
        recording = false
        server.stop()
        setFloatingWindow(true)
    }

    private fun setFloatingWindow(enabled: Boolean) {
        PreferenceManager.getDefaultSharedPreferences(instr.targetContext).edit()
            .putBoolean(instr.targetContext.getString(R.string.pip_enabled_key), enabled).commit()
    }

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instr.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun waitFor(what: String, timeoutMs: Long = 20_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (onMain(condition)) return
            Thread.sleep(40)
        }
        throw AssertionError("no pasó en ${timeoutMs / 1000} s: $what. Fuentes: $played, pedidos: ${server.requests}")
    }

    /** Fuentes que el reproductor fue poniendo, en orden y sin repetir la misma dos veces seguidas. */
    private val played = CopyOnWriteArrayList<String>()
    @Volatile
    private var recording = true

    private inner class Screen(
        private val activity: FragmentActivity,
        val scenario: ActivityScenario<MainActivity>,
    ) {
        private val fragment: GeneratorPlayer?
            get() = activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment)
                ?.childFragmentManager?.fragments?.lastOrNull { it is GeneratorPlayer } as? GeneratorPlayer

        private fun <T> field(target: Any?, name: String): T? {
            var type: Class<*>? = target?.javaClass
            while (type != null) {
                type.declaredFields.firstOrNull { it.name == name }?.let {
                    it.isAccessible = true
                    @Suppress("UNCHECKED_CAST")
                    return it.get(target) as? T
                }
                type = type.superclass
            }
            return null
        }

        val source: String? get() = sourceOf(fragment)

        private fun sourceOf(player: GeneratorPlayer?) =
            field<Pair<ExtractorLink?, *>>(player, "currentSelectedLink")?.first?.name

        /** Una fuente muda se cambia en unas 30 milésimas, así que se anota desde un hilo aparte. */
        private fun record(player: GeneratorPlayer) = Thread {
            while (recording) {
                sourceOf(player)?.let { if (played.lastOrNull() != it) played += it }
                Thread.sleep(1)
            }
        }.apply { isDaemon = true }.start()

        val exo: ExoPlayer? get() = field(fragment?.player, "exoPlayer")

        fun open(links: Links) = onMain {
            (activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as NavHostFragment)
                .navController.navigate(R.id.global_to_navigation_player, GeneratorPlayer.newInstance(links, 0))
            activity.supportFragmentManager.findFragmentById(R.id.nav_host_fragment)!!
                .childFragmentManager.executePendingTransactions()
            record(fragment!!)
        }

        /** Lo mismo que hace el cuadro de fuentes al confirmar otra. */
        fun pick(name: String) = onMain {
            val fragment = fragment!!
            val links = field<Any>(fragment, "viewModel")!!.let { model ->
                val state = model.javaClass.methods.first { it.name == "getState" }.invoke(model)!!
                @Suppress("UNCHECKED_CAST")
                state.javaClass.methods.first { it.name == "getLinks" }.invoke(state) as Collection<Pair<ExtractorLink?, *>>
            }
            GeneratorPlayer::class.java.declaredMethods.first { it.name == "loadPickedLink" }
                .apply { isAccessible = true }
                .invoke(fragment, links.first { it.first?.name == name })
        }

        fun skipLoading() {
            fun button() = activity.findViewById<android.view.View>(R.id.overlay_loading_skip_button)
            waitFor("aparece el botón de saltar la carga") { button()?.isShown == true }
            onMain { button().performClick() }
        }

        /** La fuente [name] está puesta y avanzando, con o sin sonido. */
        fun waitPlaying(name: String, sound: Boolean) = waitFor("suena '$name' (sonido=$sound)") {
            val player = exo
            source == name && player != null && player.isPlaying && player.currentPosition > 0 &&
                    player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO) &&
                    player.currentTracks.isTypeSelected(C.TRACK_TYPE_AUDIO) == sound &&
                    // El sonido se decodificó y salió, no solo existe la pista
                    (!sound || (player.audioDecoderCounters?.renderedOutputBufferCount ?: 0) > 5)
        }

        /** Nadie cambia de fuente en los próximos [ms]. */
        fun assertStays(name: String, ms: Long = 3_000) {
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) {
                assertEquals("se queda en '$name'", name, onMain { source })
                Thread.sleep(40)
            }
        }
    }

    private fun play(startMs: Long = 0, links: Links, test: Screen.() -> Unit) {
        // La app no guarda el minuto de los videos de menos de 30 s, así que aquí dice que dura 40
        DataStoreHelper.setViewPos(videoId, startMs, 40_000)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var screen: Screen
            scenario.onActivity { screen = Screen(it, scenario) }
            screen.open(links)
            screen.test()
        }
    }

    /** La causa del fallo: la app partía esta lista y ponía la parte que solo trae imagen. */
    @Test
    fun listaConElSonidoAparte_suena() {
        val offered = CopyOnWriteArrayList<ExtractorLink>()
        play(links = Links { callback ->
            M3u8Helper.generateM3u8("Voe", server.url("a/master.m3u8"), server.url("")).forEach {
                offered += it
                callback(it)
            }
        }) {
            waitPlaying("Voe", sound = true)
            assertStays("Voe")
        }
        assertEquals("una sola fuente, la lista completa", listOf("master.m3u8"), offered.map { it.url.substringAfterLast('/') })
        assertEquals("conserva la calidad de la parte que reemplaza", 90, offered.single().quality)
        assertTrue("pidió el sonido", server.requests.any { it.endsWith("v1.ts") })
    }

    @Test
    fun fuenteMuda_cambiaSolaALaQueSuena_enElMismoMinuto() = play(startMs = 8_000, links = Links { callback ->
        callback(link("Muda", "a/mudo.mp4", 1080))
        callback(link("Suena", "b/sonoro.mp4", 720))
    }) {
        waitPlaying("Suena", sound = true)
        val position = onMain { exo!!.currentPosition }
        assertTrue("sigue en el minuto guardado y no desde cero: $position", position in 7_000..14_000)
        assertStays("Suena")
        assertEquals(listOf("Muda", "Suena"), played.toList())
    }

    /** Como en la película: la que sigue en la lista es la subtitulada, otro video y otro idioma. */
    @Test
    fun fuenteMuda_prefiereElMismoVideo() = play(links = Links { callback ->
        callback(link("Castellano", "hls2/7kqzt2vbn4wd_,n,.urlset/mudo.mp4", 1080))
        callback(link("Subtitulada", "download/9hwmr5cxp8lt_n~sonoro.mp4", 720))
        callback(link("Castellano MP4", "download/7kqzt2vbn4wd_n~sonoro.mp4", 480))
    }) {
        waitPlaying("Castellano MP4", sound = true)
        assertEquals(listOf("Castellano", "Castellano MP4"), played.toList())
        assertFalse("nunca abrió la subtitulada", server.requests.any { "9hwmr5cxp8lt" in it })
    }

    /** Una película muda de verdad no puede quedarse saltando ni terminar en la peor fuente. */
    @Test
    fun siNadaSuena_vuelveALaPrimera_yNoDaVueltas() = play(links = Links { callback ->
        callback(link("Muda 1", "a/mudo.mp4", 1080))
        callback(link("Muda 2", "b/mudo.mp4", 720))
        callback(link("Muda 3", "c/mudo.mp4", 480))
    }) {
        waitFor("probó las tres y volvió") { played.size == 4 }
        waitPlaying("Muda 1", sound = false)
        assertStays("Muda 1", ms = 5_000)
        assertEquals(listOf("Muda 1", "Muda 2", "Muda 3", "Muda 1"), played.toList())

        // Elegir otra a mano se respeta
        pick("Muda 2")
        waitPlaying("Muda 2", sound = false)
        assertStays("Muda 2")
    }

    /** Se salta la carga con una sola fuente, muda. La que suena llega después. */
    @Test
    fun siLaQueSuenaLlegaDespues_cambiaCuandoLlega() = play(links = Links(canSkipLoading = true) { callback ->
        delay(700)
        callback(link("Muda", "a/mudo.mp4", 1080))
        delay(6_000)
        callback(link("Suena", "b/sonoro.mp4", 480))
        delay(1_500)
    }) {
        skipLoading()
        waitPlaying("Muda", sound = false)
        waitPlaying("Suena", sound = true)
        assertStays("Suena")
        assertEquals(listOf("Muda", "Suena"), played.toList())
    }

    /** Si él vuelve a poner la muda mientras siguen llegando fuentes, se la deja. */
    @Test
    fun siElijoLaMuda_lasQueLleganDespuesNoMeLaQuitan() = play(links = Links(canSkipLoading = true) { callback ->
        delay(700)
        callback(link("Muda", "a/mudo.mp4", 1080))
        callback(link("Suena", "b/sonoro.mp4", 480))
        delay(6_000)
        callback(link("Tardía", "c/sonoro.mp4", 720))
    }) {
        skipLoading()
        waitPlaying("Suena", sound = true)
        pick("Muda")
        waitPlaying("Muda", sound = false)
        assertStays("Muda", ms = 7_000)
    }

    /** La del mismo video suele ser la buena, pero si está caída hay que probar las que se saltó. */
    @Test
    fun siLaDelMismoVideoEstaCaida_pruebaLasOtras() = play(links = Links { callback ->
        callback(link("Muda", "hls2/7kqzt2vbn4wd_n~mudo.mp4", 1080))
        callback(link("Otra", "b/sonoro.mp4", 720))
        callback(link("Mismo video, caída", "download/7kqzt2vbn4wd_n~no-existe.mp4", 480))
    }) {
        waitPlaying("Otra", sound = true)
        assertStays("Otra")
        assertEquals(listOf("Muda", "Mismo video, caída", "Otra"), played.toList())
    }

    /** Volver a mano a la fuente muda se respeta: no se la quita otra vez. */
    @Test
    fun elegirAManoLaMuda_seRespeta() = play(links = Links { callback ->
        callback(link("Muda", "a/mudo.mp4", 1080))
        callback(link("Suena", "b/sonoro.mp4", 720))
    }) {
        waitPlaying("Suena", sound = true)
        pick("Muda")
        waitPlaying("Muda", sound = false)
        assertStays("Muda")
    }

    /** Cada fuente caída se intenta una sola vez, aunque la búsqueda haya subido y bajado por la lista. */
    @Test
    fun lasCaidasNoSeRepiten_yTerminaEnLaDelPrincipio() = play(links = Links { callback ->
        callback(link("Castellano", "hls2/7kqzt2vbn4wd_n~mudo.mp4", 1080))
        callback(link("Subtitulada", "hls2/9hwmr5cxp8lt_n~mudo.mp4", 720))
        callback(link("Subtitulada MP4", "download/9hwmr5cxp8lt_n~no-existe.mp4", 480))
        callback(link("Castellano MP4", "download/7kqzt2vbn4wd_n~no-existe.mp4", 360))
    }) {
        val expected = listOf("Castellano", "Castellano MP4", "Subtitulada", "Subtitulada MP4", "Castellano")
        waitFor("probó las cuatro y volvió") { played.size == expected.size }
        waitPlaying("Castellano", sound = false)
        assertStays("Castellano")
        assertEquals(expected, played.toList())
    }

    /** Si él ya salió al inicio del TV, la fuente se cambia pero no se pone a sonar sola. */
    @Test
    fun siSaleDeLaAppDuranteElCambio_noSuenaEnSegundoPlano() = play(links = Links { callback ->
        callback(link("Muda", "lento/mudo.mp4", 1080))
        callback(link("Suena", "b/sonoro.mp4", 720))
    }) {
        // En el celular la app se queda a la vista en la ventanita flotante; aquí se prueba el caso del TV
        setFloatingWindow(false)
        waitFor("empezó a abrir la muda") { source == "Muda" && exo != null }
        scenario.moveToState(Lifecycle.State.CREATED)
        waitFor("cambió a la que suena") { source == "Suena" && exo?.playbackState == Player.STATE_READY }
        Thread.sleep(1_500)
        assertFalse("quedó en pausa", onMain { exo!!.playWhenReady })
        scenario.moveToState(Lifecycle.State.RESUMED)
        onMain { exo!!.play() }
        waitPlaying("Suena", sound = true)
    }
}
