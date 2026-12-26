package com.lagradost.cloudstream3.chispa

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.StringUtils.encodeUri
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.annotation.JsonProperty

/**
 * Chispa · Fuente legal de películas y documentales DESCARGABLES desde Internet Archive
 * (archive.org). Proveedor nativo compilado (MainAPI), registrado al arranque en
 * CloudStreamApp.onCreate con APIHolder.allProviders.add + addPluginMapping.
 *
 * Legalidad (hallazgo del análisis 25-dic): el campo licenseurl NO es confiable (subidas pirata
 * lo falsifican). Por eso solo se consideran legales: (a) un catálogo curado de identificadores
 * verificados uno a uno (200/206 video/mp4 desde IP colombiana), (b) la colección curada
 * "prelinger" (documentales de dominio público) y (c) obras con año < 1929 (dominio público por
 * antigüedad). NUNCA se filtra por el campo de licencia.
 *
 * Cada enlace se emite como ExtractorLinkType.VIDEO (.mp4 directo): reproducible en ExoPlayer y
 * descargable con el gestor de Descargas de CloudStream (progreso, pausa, reanudación por HTTP
 * Range, reproducción offline). No se eluden bloqueos ni se extraen servidores privados.
 */
class InternetArchiveProvider : MainAPI() {
    override var name = "Cine Abierto (Internet Archive)"
    override var mainUrl = "https://archive.org"
    override var lang = "es"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.Documentary)

    companion object {
        private const val DL = "https://archive.org/download"

        /** Un título curado: enlace .mp4 verificado, sin red para abrir la ficha ni reproducir. */
        private data class Curado(
            val id: String,
            val titulo: String,
            val anio: Int,
            val tipo: TvType,
            val calidad: Int,
            val archivo: String,   // ruta dentro de /download/<id>/ (ya URL-encoded donde hace falta)
            val sinopsis: String,
        )

        // Catálogo curado · 16 títulos verificados 200/206 video/mp4 (25-dic-2026).
        private val CURADO: List<Curado> = listOf(
            // Películas de dominio público
            Curado("night_of_the_living_dead_dvd", "La noche de los muertos vivientes (1968)", 1968,
                TvType.Movie, 480, "Night.mp4",
                "Clásico de terror de George A. Romero, en dominio público. Audio en inglés."),
            Curado("his_girl_friday", "Luna nueva · His Girl Friday (1940)", 1940,
                TvType.Movie, 480, "his_girl_friday.mp4",
                "Comedia de Howard Hawks, dominio público. Audio en inglés."),
            Curado("meet_john_doe", "Juan Nadie · Meet John Doe (1941)", 1941,
                TvType.Movie, 480, "meet_john_doe.mp4",
                "Drama de Frank Capra, dominio público. Audio en inglés."),
            Curado("lost_world", "El mundo perdido (1925)", 1925,
                TvType.Movie, 480, "lost_world.mp4",
                "Aventura muda, dominio público por antigüedad."),
            Curado("plan-9-from-outer-space", "Plan 9 del espacio exterior (1959)", 1959,
                TvType.Movie, 240, "plan-9-from-outer-space.mp4",
                "Ciencia ficción de culto, dominio público. Audio en inglés."),
            Curado("Sita_Sings_the_Blues", "Sita canta el blues (2008)", 2008,
                TvType.Movie, 480, "Sita_Sings_the_Blues_480p_2150kbps.mp4",
                "Animación de Nina Paley, licencia CC0. Audio en inglés."),
            // Cine mudo en español (dominio público por antigüedad, intertítulos en español)
            Curado("la-revolucion-de-mayo-1909", "La Revolución de Mayo (1909)", 1909,
                TvType.Movie, 480, "La%20revolucion%20de%20mayo%281909%29.mp4",
                "Cine mudo argentino, dominio público. Intertítulos en español."),
            Curado("nobleza-gaucha-1915", "Nobleza Gaucha (1915)", 1915,
                TvType.Movie, 480, "Nobleza%20gaucha%20%281915%29.mp4",
                "Cine mudo argentino, dominio público. Intertítulos en español."),
            Curado("el-ultimo-malon-1918", "El Último Malón (1918)", 1918,
                TvType.Movie, 480, "El%20ultimo%20malon%20%281918%29.mp4",
                "Docudrama mudo argentino, dominio público. Intertítulos en español."),
            // Documentales (colección Prelinger, dominio público)
            Curado("DuckandC1951", "Agáchate y cúbrete · Duck and Cover (1951)", 1951,
                TvType.Documentary, 480, "DuckandC1951.ia.mp4",
                "Documental educativo Prelinger, dominio público. Audio en inglés."),
            Curado("Despotis1946", "Despotismo · Despotism (1946)", 1946,
                TvType.Documentary, 480, "Despotis1946.mp4",
                "Documental educativo Prelinger, dominio público. Audio en inglés."),
            Curado("Destinat1956", "Destino la Tierra · Destination Earth (1956)", 1956,
                TvType.Documentary, 480, "Destinat1956.mp4",
                "Documental animado Prelinger, dominio público. Audio en inglés."),
            // Cine libre de Blender (Creative Commons Attribution)
            Curado("BigBuckBunny_124", "Big Buck Bunny", 2008,
                TvType.Movie, 720, "Content/big_buck_bunny_720p_surround.mp4",
                "Corto de animación de Blender, CC BY. Casi sin diálogo."),
            Curado("Sintel", "Sintel", 2010,
                TvType.Movie, 1080, "sintel-2048-surround.mp4",
                "Corto de animación de Blender, CC BY. Diálogo en inglés."),
            Curado("satplus-tears-of-steel", "Tears of Steel", 2012,
                TvType.Movie, 1080, "tears_of_steel_1080p.mp4",
                "Corto de ciencia ficción de Blender, CC BY. Diálogo en inglés."),
            Curado("cosmos-laundromat-first-cycle", "Cosmos Laundromat", 2015,
                TvType.Movie, 1080, "Cosmos%20Laundromat%20-%20First%20Cycle.mp4",
                "Corto de animación de Blender, CC BY. Diálogo en inglés."),
        )

        private val POR_ID = CURADO.associateBy { it.id }

        // Filas del Inicio (clave -> nombre visible)
        private val FILAS = linkedMapOf(
            "pd" to "Películas · dominio público",
            "mudo-es" to "Cine mudo en español",
            "doc" to "Documentales",
            "blender" to "Cine libre (Blender)",
        )

        private val IDS_PD = setOf(
            "night_of_the_living_dead_dvd", "his_girl_friday", "meet_john_doe",
            "lost_world", "plan-9-from-outer-space", "Sita_Sings_the_Blues",
        )
        private val IDS_MUDO_ES = setOf(
            "la-revolucion-de-mayo-1909", "nobleza-gaucha-1915", "el-ultimo-malon-1918",
        )
        private val IDS_BLENDER = setOf(
            "BigBuckBunny_124", "Sintel", "satplus-tears-of-steel", "cosmos-laundromat-first-cycle",
        )

        private fun fila(clave: String): List<Curado> = when (clave) {
            "pd" -> CURADO.filter { it.id in IDS_PD }
            "mudo-es" -> CURADO.filter { it.id in IDS_MUDO_ES }
            "doc" -> CURADO.filter { it.tipo == TvType.Documentary }
            "blender" -> CURADO.filter { it.id in IDS_BLENDER }
            else -> emptyList()
        }

        private const val MARCA_CALIDAD = "#q="
    }

    override val mainPage = mainPageOf(*FILAS.map { (clave, nombre) -> clave to nombre }.toTypedArray())

    private fun Curado.poster() = "$mainUrl/services/img/$id"
    private fun Curado.detalle() = "$mainUrl/details/$id"
    private fun Curado.mp4() = "$DL/$id/$archivo"

    private fun Curado.aSearch(): SearchResponse =
        newMovieSearchResponse(titulo, detalle(), tipo) {
            this.year = anio
            this.posterUrl = poster()
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val lista = fila(request.data).map { it.aSearch() }
        return newHomePageResponse(request, lista, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        // 1) Curado (sin red, siempre responde)
        val curados = CURADO.filter {
            it.titulo.contains(q, ignoreCase = true)
        }.map { it.aSearch() }
        // 2) En vivo (dominio público): se suma lo que devuelva, filtrado por legalidad
        val vivos = buscarEnVivo(q)
        // Deduplicar por id de detalle
        val vistos = HashSet<String>()
        return (curados + vivos).filter { vistos.add(it.url) }
    }

    /** Búsqueda en archive.org restringida a dominio público (colección feature_films/prelinger,
     * año < 1929) para no traer subidas pirata. Defensiva: si falla la red, devuelve lista vacía. */
    private suspend fun buscarEnVivo(query: String): List<SearchResponse> {
        if (query.length < 3) return emptyList()
        return try {
            val q = ("($query) AND mediatype:(movies) AND " +
                "(collection:(prelinger) OR year:[1900 TO 1928])").encodeUri()
            val url = "$mainUrl/advancedsearch.php?q=$q" +
                "&fl[]=identifier&fl[]=title&fl[]=year&fl[]=mediatype" +
                "&rows=24&page=1&output=json"
            val body = app.get(url, timeout = 15L).text
            val docs = tryParseJson<BusquedaResp>(body)?.response?.docs.orEmpty()
            docs.mapNotNull { d ->
                val id = d.identifier ?: return@mapNotNull null
                if (id in POR_ID) return@mapNotNull null
                val anio = d.year?.take(4)?.toIntOrNull()
                newMovieSearchResponse(d.title ?: id, "$mainUrl/details/$id", TvType.Movie) {
                    this.year = anio
                    this.posterUrl = "$mainUrl/services/img/$id"
                }
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = url.substringAfterLast("/details/").substringBefore("/").substringBefore("?")
        // Curado: ficha + enlace directo sin red
        POR_ID[id]?.let { c ->
            val datos = "${c.mp4()}$MARCA_CALIDAD${c.calidad}"
            return newMovieLoadResponse(c.titulo, c.detalle(), c.tipo, dataUrl = datos) {
                this.year = c.anio
                this.plot = c.sinopsis
                this.posterUrl = c.poster()
            }
        }
        // En vivo: resolver el mejor .mp4 por metadata
        return try {
            val meta = tryParseJson<MetaResp>(app.get("$mainUrl/metadata/$id", timeout = 15L).text)
                ?: return null
            val server = meta.server
            val dir = meta.dir
            val archivo = elegirArchivo(meta.files) ?: return null
            val base = if (server != null && dir != null) "https://$server$dir" else "$DL/$id"
            val calidad = calidadDe(archivo)
            val urlMp4 = "$base/${archivo.name?.encodeUri()}"
            newMovieLoadResponse(
                meta.metadata?.title ?: id, "$mainUrl/details/$id", TvType.Movie,
                dataUrl = "$urlMp4$MARCA_CALIDAD$calidad",
            ) {
                this.year = meta.metadata?.year?.take(4)?.toIntOrNull()
                this.plot = meta.metadata?.description
                this.posterUrl = "$mainUrl/services/img/$id"
            }
        } catch (_: Throwable) {
            null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val urlMp4 = data.substringBefore(MARCA_CALIDAD)
        if (!urlMp4.startsWith("http")) return false
        val calidad = data.substringAfter(MARCA_CALIDAD, "").toIntOrNull() ?: Qualities.Unknown.value
        callback(
            newExtractorLink(
                source = this.name,
                name = this.name,
                url = urlMp4,
                type = ExtractorLinkType.VIDEO, // .mp4 directo: progresivo + descargable (Range 206)
            ) {
                this.quality = calidad
            }
        )
        return true
    }

    private fun calidadDe(f: Archivo): Int {
        val n = (f.name ?: "").lowercase()
        return when {
            n.contains("1080") -> Qualities.P1080.value
            n.contains("720") -> Qualities.P720.value
            n.contains("480") -> Qualities.P480.value
            n.contains("360") -> Qualities.P360.value
            else -> f.height?.toIntOrNull()?.let { h ->
                when {
                    h >= 1080 -> Qualities.P1080.value
                    h >= 720 -> Qualities.P720.value
                    h >= 480 -> Qualities.P480.value
                    h >= 360 -> Qualities.P360.value
                    else -> Qualities.P240.value
                }
            } ?: Qualities.Unknown.value
        }
    }

    /** Elige el mejor .mp4 reproducible en ExoPlayer: prioriza H.264 y resolución baja para el
     * ONEtv de 32 bits. Evita Cinepack (.avi) y Ogg (.ogv). Descarta multiparte (NN of M). */
    private fun elegirArchivo(files: List<Archivo>): Archivo? {
        val mp4 = files.filter {
            val n = (it.name ?: "").lowercase()
            (n.endsWith(".mp4") || n.endsWith(".m4v")) &&
                !n.contains(" of ") && !Regex("\\d+of\\d+").containsMatchIn(n)
        }
        if (mp4.isEmpty()) return null
        val h264 = mp4.filter { (it.format ?: "").startsWith("h.264", ignoreCase = true) }
        val candidatos = h264.ifEmpty { mp4 }
        // Preferir el de menor altura >= 240 (ideal para TV viejo); si no hay altura, el primero.
        return candidatos.minByOrNull { it.height?.toIntOrNull() ?: 480 } ?: candidatos.first()
    }

    // --- Modelos JSON (Jackson) ---
    private data class BusquedaResp(@JsonProperty("response") val response: Inner?) {
        data class Inner(@JsonProperty("docs") val docs: List<Doc> = emptyList())
        data class Doc(
            @JsonProperty("identifier") val identifier: String?,
            @JsonProperty("title") val title: String?,
            @JsonProperty("year") val year: String?,
            @JsonProperty("mediatype") val mediatype: String?,
        )
    }

    private data class MetaResp(
        @JsonProperty("server") val server: String?,
        @JsonProperty("dir") val dir: String?,
        @JsonProperty("metadata") val metadata: Meta?,
        @JsonProperty("files") val files: List<Archivo> = emptyList(),
    ) {
        data class Meta(
            @JsonProperty("title") val title: String?,
            @JsonProperty("description") val description: String?,
            @JsonProperty("year") val year: String?,
        )
    }

    private data class Archivo(
        @JsonProperty("name") val name: String?,
        @JsonProperty("format") val format: String?,
        @JsonProperty("height") val height: String?,
    )
}
