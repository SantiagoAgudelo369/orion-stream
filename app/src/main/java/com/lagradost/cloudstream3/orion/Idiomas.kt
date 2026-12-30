package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.base64Decode
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.player.AudioTrack
import com.lagradost.cloudstream3.ui.result.languageHint
import com.lagradost.cloudstream3.ui.result.languagesIn
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.SubtitleHelper.fromTagToLanguageName
import com.lagradost.cloudstream3.utils.extractorLinkObserver
import okhttp3.Interceptor
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import java.net.URLDecoder
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * El idioma de cada servidor, dicho por el sitio, y cuál va primero: el latino siempre que exista.
 *
 * Casi todas las páginas escriben el idioma al lado de cada reproductor («Español Latino», «Castellano») y la
 * extensión lo pierde al abrir el enlace. Aquí se oyen las mismas páginas que ella lee mientras busca servidores, se
 * anota qué idioma le puso el sitio a cada reproductor, y el enlace que sale de ese reproductor lo hereda.
 */
internal object Idiomas {
    const val LATINO = "Latino"
    const val CASTELLANO = "Castellano"
    const val SUBTITULADO = "Subtitulado"
    const val ESPANOL = "Español"
    const val DUAL = "Dual"

    // ── Leer la página ─────────────────────────────────────────────────────────────────────────
    /** Lo que dice una página: el idioma de cada reproductor, y el de todos si es uno solo. */
    class Pagina(val porClave: Map<String, String>, val unico: String?)

    private val ANFITRION = Regex("""(?:https?:)?//[^/?#"'\s]+""")
    private val TROZO = Regex("[A-Za-z0-9]{8,}")
    private val BASE64 = Regex("[A-Za-z0-9+/_-]{16,}={0,2}")

    /**
     * Con qué se reconoce un reproductor: su dirección completa y el código largo del video («n7e6stevszfu»), que no
     * cambia aunque el sitio lo mande por otra dirección o lo escriba cifrado en base 64.
     */
    fun claves(valor: String, pagina: String = ""): Set<String> {
        var v = valor.trim()
        if (v.length < 6) return emptySet()
        if (BASE64.matches(v)) try {
            base64Decode(v).takeIf { it.startsWith("http") || it.startsWith("//") }?.let { v = it }
        } catch (_: Throwable) {
        }
        if ('%' in v) try {
            v = URLDecoder.decode(v.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
        }
        val r = LinkedHashSet<String>()
        if ("//" in v || v.startsWith("/") || v.startsWith("?")) r += completa(v, pagina)
        for (m in TROZO.findAll(v.replace(ANFITRION, " "))) {
            val t = m.value
            if (t.any { it.isDigit() } && t.any { it.isLetter() }) r += t
        }
        return r
    }

    private fun anfitrion(url: String): String =
        url.substringAfter("//", "").substringBefore('/').substringBefore('?').removePrefix("www.").lowercase()

    private fun completa(v: String, pagina: String): String {
        val t = v.substringBefore('#')
        return when {
            "//" in t -> t.substringAfter("//").removePrefix("www.")
            else -> anfitrion(pagina) + (if (t.startsWith("/")) "" else "/") + t
        }.trimEnd('/')
    }

    private val CAMPOS = listOf(
        "data-server", "data-src", "data-player", "data-url", "data-embed", "data-link", "data-video", "data-iframe", "onclick", "value"
    )
    private val DE_SERVIDOR = Regex("""trembed=|/(?:player|external|embed|e|v|f|go|enlace|link|redirect|out)[/.?-]""")
    private val FUERA = setOf("script", "style", "noscript", "nav", "header", "footer", "svg", "head")
    private val BANDERA = Regex("""/(lat|latino|mx|cas|cast|castellano|es|esp|sub|vose|en|eng)\.(?:png|svg|webp|jpe?g|gif)""", RegexOption.IGNORE_CASE)
    private val PAGINA_DE = Regex("""[-/](latino|castellano)(?:[-/.]|$)""", RegexOption.IGNORE_CASE)

    private fun dicen(e: Element): Set<String> {
        val r = LinkedHashSet<String>()
        for (n in e.childNodes()) if (n is TextNode) {
            val t = n.text().trim()
            if (t.length in 2..60) r += languagesIn(t)
        }
        for (a in listOf("alt", "title", "data-language", "data-idioma"))
            e.attr(a).takeIf { it.length in 2..60 }?.let { r += languagesIn(it) }
        // Los reproductores compartidos numeran: 0 latino, 1 castellano, 2 subtitulado.
        when (val n = e.attr("data-lang")) {
            "" -> Unit
            "0" -> r += LATINO
            "1" -> r += CASTELLANO
            "2" -> r += SUBTITULADO
            else -> r += languagesIn(n)
        }
        if (r.isEmpty() && e.tagName() == "img")
            BANDERA.find(e.attr("src").ifEmpty { e.attr("data-src") })?.let { r += languagesIn(it.groupValues[1].let { b -> if (b == "es") "esp" else b }) }
        return r
    }

    private fun leeHtml(html: String, url: String, heredado: String?): Pagina {
        val doc = Jsoup.parse(html, url)
        val dice = IdentityHashMap<Element, Set<String>>()
        fun recorre(e: Element): Set<String> {
            if (e.tagName() in FUERA) return emptySet()
            var r = dicen(e)
            for (h in e.children()) recorre(h).let { if (it.isNotEmpty()) r = r + it }
            if (r.isNotEmpty()) dice[e] = r
            return r
        }
        recorre(doc.body())
        // Pestañas: la que dice «Latino» apunta al bloque donde están sus servidores.
        val pestanas = HashMap<String, Set<String>>()
        for (e in doc.select("[href^=#],[aria-controls],[data-target^=#],[data-bs-target^=#],[data-tab]")) {
            val id = listOf("href", "aria-controls", "data-target", "data-bs-target", "data-tab")
                .firstNotNullOfOrNull { a -> e.attr(a).takeIf { it.length > 1 && (a != "href" || it.startsWith("#")) } }
                ?.removePrefix("#") ?: continue
            dice[e]?.let { pestanas[id] = it }
        }

        fun idiomaDe(e: Element): String? {
            var x: Element? = e
            var pasos = if (e.tagName() == "iframe") 4 else 7
            while (x != null && x !== doc.body() && pasos-- > 0) {
                val d = dice[x].orEmpty()
                if (d.size == 1) return d.first()
                if (d.size > 1) return null
                x.id().takeIf { it.isNotEmpty() }?.let { pestanas[it] }?.singleOrNull()?.let { return it }
                x = x.parent()
            }
            return null
        }

        val hallados = LinkedHashMap<String, String>()
        val de = ArrayList<String?>()
        for (e in doc.body().getAllElements()) {
            val valores = ArrayList<String>()
            for (c in CAMPOS) if (e.hasAttr(c) && (c != "value" || e.tagName() == "option")) valores += e.attr(c)
            if (e.tagName() == "iframe") valores += e.attr("src")
            if (e.tagName() == "a") e.attr("href").let { if (DE_SERVIDOR.containsMatchIn(it)) valores += it }
            val k = valores.flatMapTo(LinkedHashSet()) { claves(it, url) }
            // Las fotos que cargan tarde también usan «data-src».
            if (k.isEmpty() || e.tagName() == "img") continue
            val i = idiomaDe(e) ?: heredado
            de += i
            if (i != null) for (c in k) {
                val antes = hallados[c]
                hallados[c] = if (antes == null || antes == i) i else DUAL
            }
        }
        return cierra(hallados, de, url, pestanas.values.any { LATINO in it })
    }

    private val OBJETO = Regex("""\{[^{}]*\}""")
    private val CAMPO_IDIOMA = Regex(""""(?:video_)?(?:lang|language|idioma|audio)"\s*:\s*"([^"]{1,40})"""", RegexOption.IGNORE_CASE)
    private val CAMPO_URL = Regex(""":\s*"((?:https?:)?//[^"]+)"""")

    private fun leeJson(json: String, url: String, heredado: String?): Pagina {
        val hallados = LinkedHashMap<String, String>()
        val de = ArrayList<String?>()
        for (o in OBJETO.findAll(json.replace("\\/", "/").replace("\\u0026", "&"))) {
            val i = CAMPO_IDIOMA.find(o.value)?.let { languagesIn(it.groupValues[1]).singleOrNull() } ?: heredado
            val k = CAMPO_URL.findAll(o.value).flatMapTo(LinkedHashSet()) { claves(it.groupValues[1], url) }
            if (k.isEmpty()) continue
            de += i
            if (i != null) for (c in k) hallados[c] = i
        }
        return cierra(hallados, de, url, false)
    }

    /** «Español» a secas, en una página que también ofrece «Latino», es el de España. */
    private fun cierra(hallados: Map<String, String>, de: List<String?>, url: String, ofreceLatino: Boolean): Pagina {
        val hayLatino = ofreceLatino || LATINO in de
        fun claro(i: String) = if (i == ESPANOL && hayLatino) CASTELLANO else i
        val todos = de.toSet()
        val unico = when {
            todos.size == 1 && todos.first() != null -> claro(todos.first()!!)
            // Hay sitios con una página por doblaje: «…-audio-latino».
            todos.all { it == null } -> PAGINA_DE.find(url)?.let { languagesIn(it.groupValues[1]).singleOrNull() }
            else -> null
        }
        return Pagina(hallados.mapValues { claro(it.value) }, unico)
    }

    fun lee(texto: String, url: String, heredado: String? = null): Pagina {
        val t = texto.trimStart()
        return if (t.startsWith("{") || t.startsWith("[")) leeJson(t, url, heredado) else leeHtml(t, url, heredado)
    }

    // ── Oír lo que lee la extensión ────────────────────────────────────────────────────────────
    private const val TOPE = 1_500_000L
    private fun <K, V> memoria(n: Int): MutableMap<K, V> = Collections.synchronizedMap(object : LinkedHashMap<K, V>(64, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > n
    })

    private val oyendo = AtomicInteger()
    private val reproductores = memoria<String, String>(1500)
    private val enlaces = memoria<String, String>(600)
    private val unicos = memoria<String, String>(40)

    /** Mientras corre [busca], las páginas que pasen por la aplicación se leen para saber sus idiomas. */
    suspend fun <T> oye(sitio: String, busca: suspend () -> T): T {
        extractorLinkObserver = ::anota
        unicos.remove(anfitrion(sitio))
        oyendo.incrementAndGet()
        try {
            return busca()
        } finally {
            oyendo.decrementAndGet()
        }
    }

    private fun conocido(url: String): String? = claves(url).firstNotNullOfOrNull { reproductores[it] }

    val oido = Interceptor { cadena ->
        val r = cadena.proceed(cadena.request())
        if (oyendo.get() > 0) try {
            anotaPagina(cadena.request().url.toString(), r)
        } catch (t: Throwable) {
            logError(t)
        }
        r
    }

    private fun anotaPagina(url: String, r: Response) {
        if (!r.isSuccessful) return
        val tipo = r.body.contentType()?.toString().orEmpty()
        if ("html" !in tipo && "json" !in tipo && "text/plain" !in tipo) return
        if (r.body.contentLength() > TOPE) return
        val texto = r.peekBody(TOPE).string()
        if (texto.length < 12 || texto.startsWith("#EXTM3U")) return
        val p = lee(texto, url, conocido(url))
        reproductores.putAll(p.porClave)
        p.unico?.let { unicos[anfitrion(url)] = it }
    }

    /** De qué reproductor salió un enlace: hereda el idioma que le puso el sitio. */
    fun anota(reproductor: String, enlace: ExtractorLink) {
        conocido(reproductor)?.let { enlaces[enlace.url] = it }
    }

    /** Un enlace que la extensión armó sola: si la página del sitio tiene un solo idioma, es ese. */
    fun anotaSuelto(sitio: String, enlace: ExtractorLink) {
        if (de(enlace) == null) (conocido(enlace.referer) ?: unicos[anfitrion(sitio)])?.let { enlaces[enlace.url] = it }
    }

    /** El idioma de un enlace. Manda lo que dice la página de su reproductor; después, el nombre del enlace. */
    fun de(enlace: ExtractorLink): String? = enlaces[enlace.url] ?: languageHint(enlace)

    /** El idioma que la persona escogió a mano en el reproductor: mientras no salga de ahí, ese va primero. */
    @Volatile
    var escogido: String? = null

    /** Qué va primero. El latino siempre; lo que no dice idioma va antes que lo que se sabe que no es latino. */
    fun gusto(enlace: ExtractorLink?): Int {
        val i = enlace?.let(::de)
        return when {
            i != null && i == escogido -> -1
            i == LATINO -> 0
            i == DUAL || (i == null && (enlace?.audioTracks?.size ?: 0) > 1) -> 1
            i == ESPANOL -> 2
            i == null -> 3
            i == CASTELLANO -> 4
            i == SUBTITULADO -> 5
            else -> 6
        }
    }

    /** Dentro de una frase: «en latino», «subtitulada». */
    fun dicho(idioma: String): String = when (idioma) {
        SUBTITULADO -> "subtitulada"
        DUAL -> "en dos idiomas"
        else -> "en ${idioma.lowercase()}"
    }

    fun esLatino(enlace: ExtractorLink?): Boolean = enlace != null && de(enlace) == LATINO

    /** El que de verdad se quería: el latino, o el idioma que se escogió a mano. */
    fun esElQueQueria(enlace: ExtractorLink?): Boolean =
        enlace != null && de(enlace) == (escogido ?: LATINO)

    // ── El sonido dentro de un mismo video ─────────────────────────────────────────────────────
    private val DE_AQUI = Regex("""^(?:es|spa)[-_](?:419|mx|la|us|co|ar|cl|pe|ve|lat)$|^lat$""", RegexOption.IGNORE_CASE)
    private val DE_ESPANA = Regex("""^(?:es|spa)[-_]es$|^cas$""", RegexOption.IGNORE_CASE)

    private fun gustoDePista(p: AudioTrack): Int {
        val dice = languagesIn(p.label.orEmpty())
        val l = p.language.orEmpty()
        return when {
            LATINO in dice || DE_AQUI.matches(l) -> 0
            CASTELLANO in dice || DE_ESPANA.matches(l) -> 2
            ESPANOL in dice || l.startsWith("es", true) || l.equals("spa", true) -> 1
            else -> 9
        }
    }

    private val espanol = java.util.Locale("es")

    /** Los subtítulos llegan como «Spanish» o «es-419»: aquí quedan en español. */
    fun nombreDeSubtitulo(raya: String?, suNombre: String): String {
        val r = raya?.trim().orEmpty()
        val dice = languagesIn(suNombre)
        return when {
            LATINO in dice || DE_AQUI.matches(r) -> "Español latino"
            CASTELLANO in dice || DE_ESPANA.matches(r) -> "Español de España"
            r.isEmpty() -> suNombre.trim()
            else -> java.util.Locale.forLanguageTag(r.replace('_', '-')).getDisplayLanguage(espanol).takeIf { it.isNotBlank() && it != r } ?: suNombre.trim()
        }.replaceFirstChar { it.uppercase() }
    }

    /** Cómo se llama una pista de sonido en la lista. */
    fun nombre(p: AudioTrack): String {
        val raya = p.language?.trim().orEmpty()
        val dice = languagesIn(p.label.orEmpty())
        return when {
            LATINO in dice || DE_AQUI.matches(raya) -> LATINO
            CASTELLANO in dice || DE_ESPANA.matches(raya) -> CASTELLANO
            raya.isEmpty() || raya == "und" -> p.label?.trim()?.takeIf { it.isNotEmpty() } ?: "Sonido original"
            else -> fromTagToLanguageName(raya) ?: fromTagToLanguageName(raya.replace('_', '-').substringBefore('-').lowercase()) ?: raya
        }.replaceFirstChar { it.uppercase() }
    }

    /** Un video puede traer varios doblajes: la pista que debe sonar, o null si la que suena está bien. */
    fun mejorPista(pistas: List<AudioTrack>, suena: AudioTrack?): AudioTrack? {
        if (pistas.size < 2) return null
        val mejor = pistas.minByOrNull(::gustoDePista) ?: return null
        val g = gustoDePista(mejor)
        return mejor.takeIf { g < 9 && (suena == null || g < gustoDePista(suena)) }
    }
}
