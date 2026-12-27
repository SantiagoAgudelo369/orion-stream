package com.lagradost.cloudstream3.utils

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class M3u8HelperTest {
    private lateinit var server: HttpServer
    private lateinit var host: String
    private val requestedPaths: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val segment = ByteArray(256) { (it or 0x80).toByte() }

    @BeforeTest
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        host = "127.0.0.1:${server.address.port}"
        server.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            requestedPaths += path
            val body = when (path) {
                "/a/b/index.m3u8" -> playlist(key = null).encodeToByteArray()
                "/a/b/encrypted.m3u8" -> playlist(key = "/keys/k.bin").encodeToByteArray()
                "/hls/separate/master.m3u8" -> SEPARATE_SOUND.encodeToByteArray()
                "/hls/muxed/master.m3u8" -> MUXED_SOUND.encodeToByteArray()
                "/hls/mixed/master.m3u8" -> MIXED_SOUND.encodeToByteArray()
                "/hls/dub/master.m3u8" -> DUB_APART.encodeToByteArray()
                "/a/b/seg0.ts", "/root/seg1.ts", "/proto/seg2.ts" -> segment
                "/keys/k.bin" -> ByteArray(16)
                else -> null
            }
            val bytes = body ?: "404 not found".encodeToByteArray()
            exchange.sendResponseHeaders(if (body == null) 404 else 200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    @AfterTest
    fun tearDown() {
        server.stop(0)
    }

    private fun playlist(key: String?): String = buildString {
        appendLine("#EXTM3U")
        appendLine("#EXT-X-TARGETDURATION:10")
        if (key != null) appendLine("#EXT-X-KEY:METHOD=AES-128,URI=\"$key\"")
        appendLine("#EXTINF:10.0,")
        appendLine("seg0.ts")
        appendLine("#EXTINF:10.0,")
        appendLine("/root/seg1.ts")
        appendLine("#EXTINF:10.0,")
        appendLine("//$host/proto/seg2.ts")
        appendLine("#EXT-X-ENDLIST")
    }

    @Test
    fun hslLazyResolvesSegmentUrlsAgainstPlaylistUrl() = runBlocking {
        val data = M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/index.m3u8?token=abc"),
            requireAudio = false,
        )

        assertEquals(
            listOf(
                "http://$host/a/b/seg0.ts",
                "http://$host/root/seg1.ts",
                "http://$host/proto/seg2.ts",
            ),
            data.allTsLinks.map { it.url },
        )
        for (index in 0 until data.size) {
            assertContentEquals(segment, data.resolveLink(index))
        }
    }

    @Test
    fun hslLazyResolvesKeyUrlAgainstPlaylistUrl() = runBlocking {
        M3u8Helper2.hslLazy(
            M3u8Helper.M3u8Stream("http://$host/a/b/encrypted.m3u8"),
            requireAudio = false,
        )

        assertTrue("/keys/k.bin" in requestedPaths, "requested: $requestedPaths")
    }

    private fun split(path: String, returnThis: Boolean = true): List<Pair<String, Int?>> = runBlocking {
        M3u8Helper2.m3u8Generation(M3u8Helper.M3u8Stream("http://$host$path"), returnThis)
            .map { it.streamUrl.removePrefix("http://$host") to it.quality }
    }

    /** A picture only variant must never be offered, no matter if the caller asked for the master or not */
    @Test
    fun soundInItsOwnPlaylistKeepsTheMaster() {
        val expected = listOf("/hls/separate/master.m3u8" to 1080)
        assertEquals(expected, split("/hls/separate/master.m3u8"))
        assertEquals(expected, split("/hls/separate/master.m3u8", returnThis = false))
    }

    /** The quality given by the extension wins over the one in the playlist */
    @Test
    fun soundInItsOwnPlaylistKeepsTheGivenQuality() = runBlocking {
        val url = "http://$host/hls/separate/master.m3u8"
        assertEquals(
            listOf(M3u8Helper.M3u8Stream(url, 480)),
            M3u8Helper2.m3u8Generation(M3u8Helper.M3u8Stream(url, 480)),
        )
    }

    /** Playlists where every variant has its own sound are split like always */
    @Test
    fun soundInsideTheVariantsIsStillSplit() {
        val variants = listOf("/hls/muxed/v720.m3u8" to 720, "/hls/muxed/v1080.m3u8" to 1080)
        assertEquals(variants + ("/hls/muxed/master.m3u8" to null), split("/hls/muxed/master.m3u8"))
        assertEquals(variants, split("/hls/muxed/master.m3u8", returnThis = false))
    }

    @Test
    fun onlyTheVariantsWithoutSoundAreReplaced() {
        val expected = listOf("/hls/mixed/v480.m3u8" to 480, "/hls/mixed/master.m3u8" to 1080)
        assertEquals(expected, split("/hls/mixed/master.m3u8"))
        assertEquals(expected, split("/hls/mixed/master.m3u8", returnThis = false))
    }

    /** The original sound is inside the variants and only the dub has a playlist, so the variants are not silent */
    @Test
    fun variantsWithTheDubApartAreStillSplit() {
        val variants = listOf("/hls/dub/v1080.m3u8" to 1080)
        assertEquals(variants + ("/hls/dub/master.m3u8" to null), split("/hls/dub/master.m3u8"))
        assertEquals(variants, split("/hls/dub/master.m3u8", returnThis = false))
    }

    private companion object {
        /** Same shape as the playlists of Voe: the variants are "index-v1" (picture) and the sound is "index-a1" */
        const val SEPARATE_SOUND = """#EXTM3U
#EXT-X-VERSION:6
#EXT-X-INDEPENDENT-SEGMENTS

#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio0",NAME="Español",LANGUAGE="es",DEFAULT=YES,AUTOSELECT=YES,CHANNELS="2",URI="index-a1.m3u8?t=x"

#EXT-X-STREAM-INF:BANDWIDTH=1266673,RESOLUTION=1280x720,FRAME-RATE=23.974,CODECS="avc1.64001f,mp4a.40.2",AUDIO="audio0"
index-v1.m3u8?t=x
#EXT-X-STREAM-INF:BANDWIDTH=2266673,RESOLUTION=1920x1080,FRAME-RATE=23.974,CODECS="avc1.640028,mp4a.40.2",AUDIO="audio0"
index-v2.m3u8?t=x

#EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=124747,RESOLUTION=1280x720,CODECS="avc1.64001f",URI="iframes-v1.m3u8?t=x"
"""

        /** The group has no URI, so the sound is inside the variants */
        const val MUXED_SOUND = """#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aac",NAME="Español",LANGUAGE="es",DEFAULT=YES,AUTOSELECT=YES
#EXT-X-STREAM-INF:BANDWIDTH=1266673,RESOLUTION=1280x720,CODECS="avc1.64001f,mp4a.40.2",AUDIO="aac"
v720.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2266673,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2"
v1080.m3u8
"""

        const val DUB_APART = """#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="Español",LANGUAGE="es",URI="es.m3u8"
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",LANGUAGE="en",DEFAULT=YES,AUTOSELECT=YES
#EXT-X-STREAM-INF:BANDWIDTH=2266673,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="aud"
v1080.m3u8
"""

        const val MIXED_SOUND = """#EXTM3U
#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="hi",NAME="Español",LANGUAGE="es",DEFAULT=YES,AUTOSELECT=YES,URI="a.m3u8"
#EXT-X-STREAM-INF:BANDWIDTH=666673,RESOLUTION=854x480,CODECS="avc1.64001f,mp4a.40.2"
v480.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2266673,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="hi"
v1080.m3u8
"""
    }
}
