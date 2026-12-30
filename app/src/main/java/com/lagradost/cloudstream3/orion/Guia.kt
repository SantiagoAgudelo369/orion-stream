package com.lagradost.cloudstream3.orion

import android.content.Context
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.chispa.OrbitGuide
import com.lagradost.cloudstream3.chispa.TrendingRanking
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.ui.result.yearOfSearchResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * La guía de Orión: qué se está viendo y los datos de cada título.
 *
 * Las filas públicas salen de dos fuentes que cualquiera puede revisar: el Top 10 semanal que Netflix
 * publica para Colombia y las listas de TMDB. Nada se ordena al azar ni se rellena: si una fuente no
 * responde o su semana ya venció, la fila no aparece. Todo queda guardado en el equipo para que Inicio
 * abra lleno, y se renueva por detrás. No lee ni envía nada de lo que la persona ve.
 */
internal object Guia {
    private const val HORA = 3_600_000L
    private const val DIA = 24 * HORA
    private const val FICHA_VALE = 30 * DIA
    private const val NOMBRE_VALE = 30 * DIA
    private const val NOMBRE_FALLO = 3 * DIA
    private const val MAXIMO_FICHAS = 1500

    /** Sube cuando la ficha guarda algo que antes no traía. */
    private const val VERSION = 2

    /** Sube cuando cambia la forma de reconocer un nombre. */
    private const val BUSCA = 2

    class Lista(
        val clave: String,
        val titulo: String,
        val nota: String,
        val puestos: Boolean,
        val obras: List<Obra>,
        val traida: Long,
        /** Hasta cuándo se puede seguir diciendo lo que dice el título de la fila. */
        val hasta: Long,
    ) {
        fun con(otras: List<Obra>) = Lista(clave, titulo, nota, puestos, otras, traida, hasta)
    }

    /**
     * Una fila por género: películas que ya se pueden ver en casa, de las más buscadas con buena nota. La guía le pone
     * a cada una varios géneros a la vez: lo que se quita en cada fila es para que ninguna salga en dos.
     */
    private class Tema(
        val titulo: String, val genero: String, val sin: String, val nota: String = "6.3",
        val votos: Int = 300, val anios: Int = 3
    )

    private val TEMAS = linkedMapOf(
        "accion" to Tema("Acción", "28", "99,16", "6.6", 500),
        "comedia" to Tema("Comedias", "35", "99,16,10402,28,27,878,53,10751"),
        "suspenso" to Tema("Suspenso", "53", "99,16,27,28,35,10751"),
        "terror" to Tema("Terror", "27", "99,16,28"),
        "drama" to Tema("Drama", "18", "99,16,28,27,35,10751,53", "6.6"),
        "familia" to Tema("Para ver en familia", "10751", "99", "6.6", 500),
        "documentales" to Tema("Documentales", "99", "10402", "7", 80, 6),
    )

    /** Las filas en el orden en que salen, y cada cuánto se renuevan. Primero lo nuevo; nunca dos clases en una sin decirlo. */
    private val cada = linkedMapOf(
        "nuevo-cine" to 8 * HORA, "nuevo-series" to 8 * HORA, "nuevo-episodios" to 6 * HORA,
        "netflix-cine" to 12 * HORA, "netflix-series" to 12 * HORA, "hoy" to 3 * HORA
    ).apply {
        TEMAS.keys.forEach { put(it, 3 * DIA) }
        put("mejor-cine", 5 * DIA)
        put("mejor-series", 5 * DIA)
    }
    private val ORDEN = cada.keys.toList()

    /** Noticieros, concursos, entrevistas y documentales: la guía los guarda como series y no lo son. */
    const val NO_SERIE = "99,10763,10764,10767"

    /** Lo que va debajo de cada carátula de una fila. */
    fun pie(lista: String, o: Obra, hoy: String = Frases.dia()): String = when {
        lista == "nuevo-cine" -> Frases.hace(o.casa, hoy)
        lista == "nuevo-series" -> Frases.hace(o.fecha, hoy)
        lista == "nuevo-episodios" -> when {
            o.ultimoT <= 0 -> Frases.hace(o.ultimoDia, hoy)
            (Frases.diasEntre(o.estrenoT, hoy) ?: 99) in 0..10 -> "Temporada ${o.ultimoT}"
            else -> "T${o.ultimoT} E${o.ultimoE}, " + Frases.corta(o.ultimoDia, hoy)
        }
        lista.startsWith("netflix") -> o.clase.takeIf { it != "Película" && it != "Serie" }.orEmpty()
        lista == "hoy" -> if (o.enCines(hoy)) "En cines" else o.clase
        else -> if (o.votos > 4 && o.nota > 0) "Nota " + Frases.nota(o.nota) else ""
    }

    private val publicadas = MutableStateFlow<List<Lista>>(emptyList())
    val listas: StateFlow<List<Lista>> = publicadas

    @Volatile private var raiz: File? = null
    private val red = Semaphore(4)

    /** Para Explorar y Buscar: no hacen fila detrás de lo que Inicio prepara por detrás. */
    private val redYa = Semaphore(4)

    /** Las muchas preguntas cortas con que se arma lo nuevo: no le quitan el turno a lo que se está mirando. */
    private val fondo = Semaphore(3)
    private val abrir = Mutex()
    private val renovar = Mutex()
    private val turnos = Array(17) { Mutex() }
    private val fichas = ConcurrentHashMap<String, Obra>()

    /** Nombre como lo escribe un sitio -> ficha pública. id 0: se buscó y no está. */
    private class Nombre(val tipo: String, val id: Int, val vence: Long)

    private val nombres = object : LinkedHashMap<String, Nombre>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Nombre>?) = size > 1200
    }

    // ── Guardado en el equipo ──────────────────────────────────────────────────────────────────
    suspend fun abre(c: Context) = withContext(Dispatchers.IO) {
        abrir.withLock {
            if (raiz != null) return@withLock
            val r = File(c.filesDir, "orion")
            File(r, "obras").mkdirs()
            raiz = r
            try {
                leeNombres(File(r, "nombres.json"))
                publicadas.value = leeListas(File(r, "listas.json"))
                leeSitios(File(r, "en-sitios.json"))
            } catch (e: Exception) {
                logError(e)
            }
        }
    }

    private fun escribe(f: File, texto: String) {
        try {
            val t = File(f.parentFile, f.name + ".nuevo")
            t.writeText(texto)
            if (!t.renameTo(f)) {
                f.delete()
                t.renameTo(f)
            }
        } catch (e: Exception) {
            logError(e)
        }
    }

    private fun leeListas(f: File): List<Lista> {
        if (!f.exists()) return emptyList()
        val ahora = System.currentTimeMillis()
        return JSONArray(f.readText()).objetos().mapNotNull { j ->
            val clave = j.texto("clave") ?: return@mapNotNull null
            val hasta = j.optLong("hasta")
            if (clave !in ORDEN || hasta <= ahora) return@mapNotNull null
            val obras = j.optJSONArray("obras").objetos().mapNotNull { Obra.de(it) }.map { conFechas(leeFicha(it.clave), it) }
            if (obras.isEmpty()) null else Lista(
                clave, j.texto("titulo").orEmpty(), j.texto("nota").orEmpty(), j.optBoolean("puestos"),
                obras, j.optLong("traida"), hasta
            )
        }.sortedBy { ORDEN.indexOf(it.clave) }
    }

    private fun guardaListas() {
        val f = File(raiz ?: return, "listas.json")
        val a = JSONArray()
        publicadas.value.forEach { l ->
            a.put(JSONObject().apply {
                put("clave", l.clave); put("titulo", l.titulo); put("nota", l.nota); put("puestos", l.puestos)
                put("traida", l.traida); put("hasta", l.hasta)
                // En la lista va lo básico; la ficha completa vive en su propio archivo.
                put("obras", JSONArray().apply {
                    l.obras.forEach { put(it.copy(fondos = emptyList(), completa = false).json()) }
                })
            })
        }
        escribe(f, a.toString())
    }

    private fun leeNombres(f: File) {
        if (!f.exists()) return
        val ahora = System.currentTimeMillis()
        synchronized(nombres) {
            JSONArray(f.readText()).objetos().forEach { j ->
                val k = j.texto("k") ?: return@forEach
                val vence = j.optLong("v")
                // Lo que antes no se encontró se busca otra vez: ahora también se reconoce el nombre parecido.
                if (vence > ahora && (j.optInt("i") > 0 || j.optInt("c") >= BUSCA)) nombres[k] = Nombre(j.optString("t"), j.optInt("i"), vence)
            }
        }
    }

    @Volatile private var nombresNuevos = false
    fun guardaNombres() {
        if (!nombresNuevos) return
        nombresNuevos = false
        val a = JSONArray()
        synchronized(nombres) {
            nombres.forEach { (k, n) ->
                a.put(JSONObject().apply { put("k", k); put("t", n.tipo); put("i", n.id); put("v", n.vence); put("c", BUSCA) })
            }
        }
        escribe(File(raiz ?: return, "nombres.json"), a.toString())
    }

    private fun archivo(clave: String): File? = raiz?.let { File(it, "obras/$clave.json") }

    private fun leeFicha(clave: String): Obra? {
        fichas[clave]?.let { return it }
        val f = archivo(clave) ?: return null
        return try {
            if (!f.exists()) null
            else Obra.de(JSONObject(f.readText()))?.also { fichas[clave] = it }
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    private fun guardaFicha(o: Obra) {
        fichas[o.clave] = o
        archivo(o.clave)?.let { escribe(it, o.json().toString()) }
    }

    /** Una serie que sigue saliendo o una película que todavía no llega a la casa cambian de una semana a otra. */
    fun vigente(o: Obra): Boolean {
        if (!o.completa || o.version < VERSION) return false
        val vale = when {
            o.serie && !o.acabada -> 5 * DIA
            !o.serie && (o.casa.isEmpty() || o.casa > Frases.dia()) && (Frases.diasEntre(o.fecha, Frases.dia()) ?: 999) < 250 -> 4 * DIA
            else -> FICHA_VALE
        }
        return System.currentTimeMillis() - o.guardada in 0 until vale
    }

    /** La ficha completa con las fechas más frescas de las dos: la lista se renueva más seguido. */
    private fun conFechas(ficha: Obra?, de: Obra): Obra = if (ficha == null) de else ficha.copy(
        generoIds = ficha.generoIds.ifEmpty { de.generoIds }, forma = ficha.forma.ifEmpty { de.forma },
        episodios = if (ficha.episodios > 0) ficha.episodios else de.episodios, acabada = ficha.acabada || de.acabada,
        sala = de.sala.ifEmpty { ficha.sala }, casa = de.casa.ifEmpty { ficha.casa }
    ).let {
        if (de.ultimoDia > it.ultimoDia) it.copy(ultimoDia = de.ultimoDia, ultimoT = de.ultimoT, ultimoE = de.ultimoE, estrenoT = de.estrenoT)
        else it
    }

    // ── Lo nuevo que de verdad se puede abrir ──────────────────────────────────────────────────
    const val NUEVAS = "nuevo-cine"

    private class EnSitios(val esta: Boolean, val vence: Long)

    /** Una película que apenas salió a la venta puede tardar días en llegar a los sitios. */
    private val enSitios = ConcurrentHashMap<String, EnSitios>()

    /** Si algún sitio la tiene; null si no se sabe o ya hay que volver a preguntar. */
    fun esta(o: Obra): Boolean? = enSitios[o.clave]?.takeIf { it.vence > System.currentTimeMillis() }?.esta

    fun anotaSiEsta(o: Obra, si: Boolean) {
        if (o.soloNombre) return
        enSitios[o.clave] = EnSitios(si, System.currentTimeMillis() + if (si) 20 * DIA else 5 * HORA)
    }

    /** De las películas nuevas, las que falta saber si se pueden abrir. */
    fun porRevisar(): List<Obra> = publicadas.value.find { it.clave == NUEVAS }?.obras.orEmpty().filter { esta(it) == null }

    private fun leeSitios(f: File) {
        if (!f.exists()) return
        val ahora = System.currentTimeMillis()
        JSONArray(f.readText()).objetos().forEach { j ->
            val k = j.texto("k") ?: return@forEach
            if (j.optLong("v") > ahora) enSitios[k] = EnSitios(j.optBoolean("e"), j.optLong("v"))
        }
    }

    fun guardaSitios() {
        val ahora = System.currentTimeMillis()
        val a = JSONArray()
        enSitios.forEach { (k, s) ->
            if (s.vence > ahora) a.put(JSONObject().apply { put("k", k); put("e", s.esta); put("v", s.vence) })
        }
        escribe(File(raiz ?: return, "en-sitios.json"), a.toString())
    }

    /** Deja las fichas más recientes; las demás se vuelven a pedir si hacen falta. */
    private fun limpia() {
        val todas = File(raiz ?: return, "obras").listFiles() ?: return
        if (todas.size <= MAXIMO_FICHAS) return
        todas.sortedBy { it.lastModified() }.take(todas.size - MAXIMO_FICHAS + 200).forEach { it.delete() }
    }

    // ── Red ────────────────────────────────────────────────────────────────────────────────────
    private suspend fun pide(ruta: String, vararg datos: Pair<String, String>) = pide(red, ruta, *datos)

    private suspend fun pide(turno: Semaphore, ruta: String, vararg datos: Pair<String, String>): JSONObject = turno.withPermit {
        val r = app.get(
            "https://api.themoviedb.org/3/$ruta",
            params = TrendingRanking.catalogParams() + datos.toMap(),
            timeout = 12L
        )
        if (!r.isSuccessful) throw IOException("La guía respondió ${r.code}")
        JSONObject(r.text)
    }

    private fun numeros(a: JSONArray?): List<Int> =
        if (a == null) emptyList() else (0 until a.length()).map { a.optInt(it) }

    private fun legible(t: String): Boolean =
        t.none { it.isLetter() } || t.any { it.isLetter() && it.code < 0x250 }

    /** Lo que trae una línea de cualquier lista de TMDB. */
    private fun basica(j: JSONObject, tipo: String): Obra? {
        val tv = tipo == "tv"
        val id = j.optInt("id")
        val titulo = j.texto(if (tv) "name" else "title") ?: return null
        if (id <= 0 || j.optBoolean("adult")) return null
        val generos = j.optJSONArray("genres")?.let { g -> g.objetos().map { it.optInt("id") } }
            ?: numeros(j.optJSONArray("genre_ids"))
        return Obra(
            tipo = tipo, id = id, titulo = titulo,
            original = j.texto(if (tv) "original_name" else "original_title").orEmpty(),
            fecha = j.texto(if (tv) "first_air_date" else "release_date").orEmpty(),
            resena = j.texto("overview").orEmpty().replace(Regex("\\s+"), " "),
            nota = j.optDouble("vote_average", 0.0).takeIf { it.isFinite() } ?: 0.0,
            votos = j.optInt("vote_count"), generos = Frases.generos(generos),
            afiche = j.texto("poster_path"), fondoBase = j.texto("backdrop_path"),
            idioma = j.texto("original_language").orEmpty(), generoIds = generos
        )
    }

    /** Cuándo llegó a cines y desde cuándo se puede ver en casa (alquiler, servicio, disco o televisión), en el primer país. */
    internal fun estrenos(j: JSONObject?): Pair<String, String> {
        var sala = ""
        var casa = ""
        for (p in j?.optJSONArray("results").objetos()) for (r in p.optJSONArray("release_dates").objetos()) {
            val dia = r.texto("release_date")?.take(10) ?: continue
            when (r.optInt("type")) {
                2, 3 -> if (sala.isEmpty() || dia < sala) sala = dia
                4, 5, 6 -> if (casa.isEmpty() || dia < casa) casa = dia
            }
        }
        return sala to casa
    }

    /** Qué clase de programa es y cuál fue su último episodio. */
    internal fun conSerie(o: Obra, j: JSONObject): Obra {
        val u = j.optJSONObject("last_episode_to_air")
        val t = u?.optInt("season_number") ?: 0
        return o.copy(
            forma = j.texto("type").orEmpty(), temporadas = j.optInt("number_of_seasons"), episodios = j.optInt("number_of_episodes"),
            acabada = j.optString("status") in setOf("Ended", "Canceled"),
            ultimoDia = u?.texto("air_date").orEmpty(), ultimoT = t, ultimoE = u?.optInt("episode_number") ?: 0,
            estrenoT = j.optJSONArray("seasons").objetos().firstOrNull { it.optInt("season_number") == t && t > 0 }
                ?.texto("air_date").orEmpty()
        )
    }

    private fun lineas(j: JSONObject, tipo: String?): List<Obra> =
        j.optJSONArray("results").objetos().mapNotNull { x ->
            val t = tipo ?: x.optString("media_type")
            if (t != "movie" && t != "tv") return@mapNotNull null
            if (OrbitGuide.isAnime(x)) return@mapNotNull null
            basica(x, t)?.takeIf { legible(it.titulo) }
        }

    // ── Ficha completa ─────────────────────────────────────────────────────────────────────────

    /** Lo que ya se sabe de un título, sin tocar la red. */
    fun sabida(o: Obra): Obra = conFechas(fichas[o.clave], o)

    /** Si la guía ya dijo qué es la carátula de un sitio: movie o tv. Sin red. */
    fun tipoSabido(carta: SearchResponse): String? {
        val (limpios, anio) = partes(carta)
        return synchronized(nombres) { nombres[claveNombre(carta.type, limpios, anio)] }?.takeIf { it.id > 0 }?.tipo
    }

    private suspend fun ligera(tipo: String, id: Int): Obra? {
        val j = pide("$tipo/$id")
        return basica(j, tipo)?.let { if (tipo == "tv") conSerie(it, j) else it }
    }

    /** Duración, servicio, logotipo y fotos. Si la red falla devuelve lo que haya. */
    suspend fun detalle(o: Obra): Obra {
        if (o.id <= 0) return o
        fichas[o.clave]?.takeIf { vigente(it) }?.let { return it }
        return withContext(Dispatchers.IO) {
            turnos[(o.clave.hashCode() and Int.MAX_VALUE) % turnos.size].withLock {
                val vieja = leeFicha(o.clave)
                if (vieja != null && vigente(vieja)) return@withLock vieja
                try {
                    traeFicha(o, vieja)?.also { guardaFicha(it) } ?: vieja ?: o
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logError(e)
                    vieja ?: o
                }
            }
        }
    }

    private suspend fun traeFicha(o: Obra, vieja: Obra?): Obra? {
        val ruta = "${o.tipo}/${o.id}"
        val j = pide(
            ruta, "append_to_response" to "images,watch/providers,translations" + if (o.serie) "" else ",release_dates",
            "include_image_language" to "es,en,null"
        )
        val b = basica(j, o.tipo) ?: return null
        val im = j.optJSONObject("images")
        fun voto(x: JSONObject) = x.optDouble("vote_average", 0.0)
        val orden = compareByDescending<JSONObject> { voto(it) }.thenByDescending { it.optInt("vote_count") }
        val fondos = im?.optJSONArray("backdrops").objetos()
            .filter { it.texto("iso_639_1") == null && it.optInt("width") >= 1280 }
            .sortedWith(orden).mapNotNull { it.texto("file_path") }.take(8)
        // Un logotipo en inglés solo sirve si el nombre en español es el mismo.
        val mismo = Frases.normal(b.titulo) == Frases.normal(b.original)
        val logos = im?.optJSONArray("logos").objetos().filter { it.optString("file_path").endsWith(".png") }
        // Muchas se llaman distinto en España: su logotipo solo sirve si allá tiene el mismo nombre que aquí.
        val enEspana = j.optJSONObject("translations")?.optJSONArray("translations").objetos()
            .firstOrNull { it.optString("iso_639_1") == "es" && it.optString("iso_3166_1") == "ES" }
            ?.optJSONObject("data")?.let { it.texto("title") ?: it.texto("name") }
        val igual = enEspana == null || Frases.normal(enEspana) == Frases.normal(b.titulo)
        val logo = logos.filter { it.texto("iso_639_1") == "es" && (igual || it.texto("iso_3166_1") != "ES") }
            .minWithOrNull(compareBy<JSONObject> { it.texto("iso_3166_1") == "ES" }.then(orden))
            ?: (if (mismo) logos.filter { it.texto("iso_639_1") == "en" }.minWithOrNull(orden) else null)
            ?: (if (mismo) logos.filter { it.texto("iso_639_1") == null }.minWithOrNull(orden) else null)
        val servicio = j.optJSONObject("watch/providers")?.optJSONObject("results")?.optJSONObject("CO")
            ?.optJSONArray("flatrate").objetos().firstNotNullOfOrNull { it.texto("provider_name") }
            ?.let { OrbitGuide.short(it) }
        var resena = b.resena
        for (idioma in listOf("es-ES", "en-US")) {
            if (resena.isNotEmpty()) break
            resena = pide(ruta, "language" to idioma).texto("overview").orEmpty().replace(Regex("\\s+"), " ")
        }
        val (sala, casa) = if (o.serie) "" to "" else estrenos(j.optJSONObject("release_dates"))
        // Las fotos ya escogidas se quedan: volver a mirarlas todas es lo más pesado de una ficha.
        val fotos = vieja?.takeIf { it.foto2 != null && it.foto in fondos && it.foto2 in fondos }
        return (if (o.serie) conSerie(b, j) else b).copy(
            resena = resena, completa = true, version = VERSION, sala = sala, casa = casa,
            minutos = if (o.serie) 0 else j.optInt("runtime"),
            servicio = servicio, logo = logo?.texto("file_path"),
            fondos = fondos.ifEmpty { listOfNotNull(b.fondoBase) },
            foto = FIJAS[o.clave] ?: fotos?.foto, foto2 = fotos?.foto2,
            dirige = if (o.serie) j.optJSONArray("created_by").objetos().mapNotNull { it.texto("name") }.take(2)
            else emptyList(),
            guardada = System.currentTimeMillis()
        )
    }

    /** Fotos escogidas a ojo donde la cuenta automática no deja la mejor. */
    private val FIJAS = mapOf(
        "movie-1559982" to "/5XVXXqwh4hTQuumWzALn3R3Yf89.jpg",
        "tv-270596" to "/1iXlTdOWpMeCHftkMFwUAG3w02s.jpg",
        "movie-287903" to "/h3X1YZXNeklLNKRVOS6DHGRosog.jpg",
        "tv-291507" to "/m3Lfu63nadIJEjgY6hVqZkKzhbo.jpg",
        "movie-1170608" to "/Ab0xvjvnZIbqKUItfX08jf1qH17.jpg",
    )

    /** Deja escogida la foto que no tapa el texto. La cuenta se hace una sola vez por título. */
    suspend fun conFoto(c: Context, o: Obra): Obra {
        val d = detalle(o)
        if (!d.completa || d.foto2 != null || d.fondos.isEmpty()) return d
        val elegidas = Fotos.escoge(c, d.fondos)
        if (elegidas.isEmpty()) return d
        val foto = d.foto ?: elegidas.first()
        val n = d.copy(foto = foto, foto2 = elegidas.firstOrNull { it != foto } ?: foto)
        withContext(Dispatchers.IO) { guardaFicha(n) }
        return n
    }

    /** Quién la dirige y quién actúa; se pide cuando se abre la ficha. */
    suspend fun conGente(o: Obra): Obra {
        val d = detalle(o)
        if (!d.completa || d.gente) return d
        return try {
            val j = pide("${d.tipo}/${d.id}/credits")
            val dirige = if (d.serie) d.dirige else j.optJSONArray("crew").objetos()
                .filter { it.optString("job") == "Director" }.mapNotNull { it.texto("name") }.take(2)
            val reparto = j.optJSONArray("cast").objetos().mapNotNull { it.texto("name") }.take(3)
            d.copy(dirige = dirige, reparto = reparto, gente = true)
                .also { withContext(Dispatchers.IO) { guardaFicha(it) } }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            d
        }
    }

    // ── Todo lo demás de un título ─────────────────────────────────────────────────────────────
    private val detallados = android.util.LruCache<String, Detalles>(30)

    /** Reparto con foto, saga, parecidas y ficha técnica. null si la guía no contestó. */
    suspend fun detalles(o: Obra): Detalles? {
        if (o.id <= 0) return null
        detallados[o.clave]?.let { return it }
        return withContext(Dispatchers.IO) {
            try {
                val j = pide(
                    redYa, "${o.tipo}/${o.id}", "append_to_response" to
                        if (o.serie) "aggregate_credits,recommendations,content_ratings" else "credits,recommendations,release_dates"
                )
                // Si la saga no contesta se muestra lo demás, y la próxima vez se le vuelve a preguntar.
                var entera = true
                val saga = j.optJSONObject("belongs_to_collection")?.optInt("id")?.takeIf { it > 0 }?.let { id ->
                    try {
                        pide(redYa, "collection/$id").optJSONArray("parts").objetos().mapNotNull { basica(it, "movie") }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        entera = false
                        null
                    }
                }
                // Lo parecido a un anime es anime: ahí no se aparta.
                val r = j.optJSONObject("recommendations")?.optJSONArray("results").objetos().mapNotNull { x ->
                    val t = x.optString("media_type")
                    if ((t != "movie" && t != "tv") || (o.clase != "Anime" && OrbitGuide.isAnime(x))) null
                    else basica(x, t)?.takeIf { legible(it.titulo) && it.afiche != null }
                }
                Detalles.de(o, j, saga.orEmpty(), r).also { if (entera) detallados.put(o.clave, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
                null
            }
        }
    }

    /** En qué más sale alguien, de lo más conocido a lo menos. */
    suspend fun deQuien(id: Int): List<Obra> = withContext(Dispatchers.IO) {
        try {
            pide(redYa, "person/$id/combined_credits").optJSONArray("cast").objetos()
                .mapNotNull { x -> x.texto("media_type")?.takeIf { it == "movie" || it == "tv" }?.let { basica(x, it) } }
                .filter { it.clase != "Programa" && it.clase != "Noticias" }
                .distinctBy { it.clave }.sortedByDescending { it.votos }.take(40)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            emptyList()
        }
    }

    // ── De un nombre a su ficha ────────────────────────────────────────────────────────────────

    /** Con varias que se llaman igual, solo se escoge si una es claramente la conocida. */
    private fun clara(l: List<Obra>, anio: Int?): Obra? {
        if (l.isEmpty()) return null
        if (anio != null) l.filter { it.anio == anio }.maxByOrNull { it.votos }?.let { return it }
        if (l.size == 1) return l[0]
        val o = l.sortedByDescending { it.votos }
        return o[0].takeIf { it.votos >= 40 && it.votos >= o[1].votos * 4 }
    }

    private suspend fun busca(nombre: String, tipo: String, anio: Int?, idioma: String, vistas: MutableList<Obra>): Obra? {
        val k = Frases.normal(nombre)
        if (k.isEmpty()) return null
        fun sirve(l: List<Obra>) = l.filter {
            (Frases.normal(it.titulo) == k || Frases.normal(it.original) == k) &&
                (anio == null || it.anio == null || kotlin.math.abs(it.anio!! - anio) <= 1)
        }
        suspend fun pregunta(conAnio: Boolean): List<Obra> {
            val datos = arrayListOf("query" to nombre.take(100), "include_adult" to "false", "language" to idioma)
            if (conAnio && anio != null) datos += (if (tipo == "tv") "first_air_date_year" else "year") to "$anio"
            return pide("search/$tipo", *datos.toTypedArray()).optJSONArray("results").objetos()
                .mapNotNull { basica(it, tipo) }.also { vistas += it }
        }
        clara(sirve(pregunta(false)), anio)?.let { return it }
        return if (anio == null) null else clara(sirve(pregunta(true)), anio)
    }

    private fun tiposDe(t: TvType?): List<String> = when (workTypeClass(t)) {
        "movie" -> listOf("movie")
        "tv" -> listOf("tv")
        "documentary" -> listOf("movie", "tv")
        "anime", "cartoon" -> listOf("tv", "movie")
        "other" -> listOf("movie", "tv")
        else -> emptyList()
    }

    private fun claveNombre(tipo: TvType?, limpios: List<String>, anio: Int?) =
        workTypeClass(tipo) + "|" + limpios.joinToString("/") { Frases.normal(it) } + "|" + (anio ?: 0)

    private fun partes(nombre: String, suAnio: Int?): Pair<List<String>, Int?> {
        val (limpios, suyo) = Frases.limpia(nombre.take(160))
        return limpios to (suAnio?.takeIf { it in 1870..2100 } ?: suyo)
    }

    private fun partes(carta: SearchResponse) = partes(carta.name, yearOfSearchResponse(carta))

    /** Ficha pública de una carátula de un sitio, si ya se conoce (sin red). */
    fun conocida(carta: SearchResponse): Obra? {
        val (limpios, anio) = partes(carta)
        val n = synchronized(nombres) { nombres[claveNombre(carta.type, limpios, anio)] } ?: return null
        return if (n.id > 0) fichas["${n.tipo}-${n.id}"] else null
    }

    /** Ya se buscó y la guía no la tiene: no hace falta esperar más. */
    fun sinFicha(carta: SearchResponse): Boolean {
        if (tiposDe(carta.type).isEmpty()) return true
        val (limpios, anio) = partes(carta)
        val n = synchronized(nombres) { nombres[claveNombre(carta.type, limpios, anio)] } ?: return false
        return n.id <= 0 && n.vence > System.currentTimeMillis()
    }

    suspend fun identifica(carta: SearchResponse): Obra? =
        identifica(carta.name, carta.type, yearOfSearchResponse(carta))

    /** Qué es de verdad la carátula de un sitio, sin bajar su ficha completa. */
    private suspend fun reconoce(carta: SearchResponse): Obra? =
        identifica(carta.name, carta.type, yearOfSearchResponse(carta), false)

    /**
     * Hay sitios que guardan una película como si fuera una serie. Con la pantalla quieta se le pregunta a la guía
     * por las que se están viendo, y ahí sí se escribe qué es cada una.
     */
    suspend fun confirma(l: List<Tarjeta>, alSaber: () -> Unit) {
        val faltan = l.filter { it.obra == null && !it.buscada && it.carta != null }
        for (tres in faltan.chunked(3)) {
            val supo = AtomicBoolean()
            coroutineScope {
                tres.forEach { t ->
                    launch {
                        val c = t.carta ?: return@launch
                        val o = reconoce(c)
                        if (o != null) t.obra = o
                        t.buscada = o != null || sinFicha(c)
                        t.pie = null
                        if (t.buscada) supo.set(true)
                    }
                }
            }
            // Avisar sin haber sabido nada haría volver a preguntar lo mismo sin parar.
            if (supo.get()) alSaber()
        }
        if (faltan.isNotEmpty()) withContext(Dispatchers.IO) { guardaNombres() }
    }

    suspend fun identifica(nombre: String, tipo: TvType?, suAnio: Int?, entera: Boolean = true): Obra? = withContext(Dispatchers.IO) {
        val tipos = tiposDe(tipo)
        if (tipos.isEmpty()) return@withContext null
        val (limpios, anio) = partes(nombre, suAnio)
        val k = claveNombre(tipo, limpios, anio)
        val ahora = System.currentTimeMillis()
        synchronized(nombres) { nombres[k] }?.takeIf { it.vence > ahora }?.let { n ->
            if (n.id <= 0) return@withContext null
            leeFicha("${n.tipo}-${n.id}")?.let { return@withContext it }
            return@withContext if (entera) detalle(Obra(n.tipo, n.id, limpios.first())) else try {
                ligera(n.tipo, n.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
                null
            }
        }
        try {
            var hallada: Obra? = null
            // Hay sitios que guardan una película como serie de un episodio: si no hay serie con ese
            // nombre exacto, se mira entre las películas.
            val otros = tipos + (if (tipos == listOf("tv")) listOf("movie") else emptyList())
            val vistas = ArrayList<Obra>()
            buscar@ for (idioma in listOf("es-MX", "es-ES")) for (t in otros) for (n in limpios) {
                hallada = busca(n, t, anio, idioma, vistas)
                if (hallada != null) break@buscar
            }
            // Escrita un poco distinto: vale si es del mismo año y no hay otra que se le parezca.
            if (hallada == null && anio != null) hallada = vistas.distinctBy { it.clave }.filter { o ->
                o.anio == anio && limpios.any { n -> listOf(o.titulo, o.original).any { Frases.casi(Frases.normal(n), Frases.normal(it)) } }
            }.singleOrNull()
            synchronized(nombres) {
                nombres[k] = Nombre(
                    hallada?.tipo.orEmpty(), hallada?.id ?: 0,
                    ahora + if (hallada != null) NOMBRE_VALE else NOMBRE_FALLO
                )
            }
            nombresNuevos = true
            hallada?.let { if (entera) detalle(it) else it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    /** Un título del Top 10 (Netflix lo publica en inglés) a su ficha en español. */
    private suspend fun delTop(titulo: String, tipo: String, puesto: Int): Obra {
        val limpio = if (tipo == "tv") OrbitGuide.sinTemporada(titulo) else titulo
        val k = "top-$tipo|" + Frases.normal(limpio)
        val ahora = System.currentTimeMillis()
        val nada = Obra(tipo, -puesto, limpio, servicio = "Netflix")
        val sabido = synchronized(nombres) { nombres[k] }?.takeIf { it.vence > ahora }
        val base = if (sabido != null) {
            if (sabido.id <= 0) return nada
            Obra(tipo, sabido.id, limpio)
        } else {
            val q = Frases.normal(limpio)
            val r = pide("search/$tipo", "query" to limpio.take(100), "include_adult" to "false", "language" to "en-US")
                .optJSONArray("results").objetos().map { basica(it, tipo) to it.optDouble("popularity", 0.0) }
                .mapNotNull { (o, p) -> o?.let { it to p } }
            fun alias(o: Obra) = listOf(Frases.normal(o.titulo), Frases.normal(o.original))
            val exacta = r.filter { q in alias(it.first) }.maxByOrNull { it.second }?.first
            val parecida = exacta ?: r.firstOrNull { (o, _) ->
                alias(o).any { it.length > 3 && (it.startsWith(q) || q.startsWith(it)) }
            }?.first
            synchronized(nombres) {
                nombres[k] = Nombre(tipo, parecida?.id ?: 0, ahora + if (parecida != null) NOMBRE_VALE else DIA)
            }
            nombresNuevos = true
            parecida ?: return nada
        }
        return detalle(base).let { if (it.servicio == null) it.copy(servicio = "Netflix") else it }
    }

    // ── Filas ──────────────────────────────────────────────────────────────────────────────────
    private fun finDelDia(t: Long): Long = Calendar.getInstance(Frases.bogota, Locale.US).apply {
        timeInMillis = t
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        add(Calendar.DAY_OF_MONTH, 1)
    }.timeInMillis

    private suspend fun trae(clave: String): Lista? {
        val ahora = System.currentTimeMillis()
        val hoy = Frases.dia(ahora)
        return when (clave) {
            "netflix-cine", "netflix-series" -> {
                val tv = clave == "netflix-series"
                val s = OrbitGuide.semana(if (tv) "tv" else "films") ?: return null
                val obras = coroutineScope {
                    s.titulos.mapIndexed { i, t -> async { delTop(t, if (tv) "tv" else "movie", i + 1) } }.awaitAll()
                }
                val dias = Frases.semana(s.desde, s.hasta)
                Lista(
                    clave, if (tv) "Series más vistas en Netflix Colombia" else "Películas más vistas en Netflix Colombia",
                    dias, true, obras, ahora, s.hasta + 11 * DIA
                )
            }

            "hoy" -> {
                val obras = lineas(pide("trending/all/day"), null).filter { it.fecha.length == 10 && it.fecha <= hoy }
                Lista(clave, "Hoy en el mundo", "lo que más se está mirando, según TMDB", false, obras, ahora, finDelDia(ahora))
            }

            "nuevo-cine" -> Lista(
                clave, "Películas nuevas", "ya salieron para ver en casa", false, cineNuevo(ahora, hoy), ahora, ahora + 4 * DIA
            )

            "nuevo-series" -> Lista(
                clave, "Series nuevas", "acaban de estrenar", false, seriesNuevas(ahora, hoy), ahora, ahora + 4 * DIA
            )

            "nuevo-episodios" -> Lista(
                clave, "Episodios nuevos", "series que siguen, esta semana", false, episodiosNuevos(ahora, hoy), ahora, ahora + 2 * DIA
            )

            "mejor-cine", "mejor-series" -> {
                val tv = clave == "mejor-series"
                val tipo = if (tv) "tv" else "movie"
                val obras = lineas(
                    pide(
                        "discover/$tipo", "sort_by" to "vote_average.desc", "vote_count.gte" to if (tv) "2500" else "5000",
                        "without_genres" to if (tv) NO_SERIE else "99,10402", "include_adult" to "false"
                    ), tipo
                )
                Lista(
                    clave, if (tv) "Las series mejor calificadas" else "Las películas mejor calificadas", "de todos los tiempos, según TMDB",
                    false, obras, ahora, ahora + 30 * DIA
                )
            }

            else -> {
                val t = TEMAS[clave] ?: return null
                val desde = Dias.anio() - t.anios
                val obras = lineas(
                    pide(
                        "discover/movie", "with_genres" to t.genero, "without_genres" to t.sin, "include_adult" to "false",
                        "with_release_type" to "4|5|6", "vote_average.gte" to t.nota, "vote_count.gte" to "${t.votos}",
                        "primary_release_date.gte" to "$desde-01-01", "primary_release_date.lte" to Frases.dia(ahora - 75 * DIA),
                        "sort_by" to "popularity.desc"
                    ), "movie"
                )
                Lista(
                    clave, t.titulo, "desde $desde, con nota de ${t.nota.replace('.', ',')} para arriba", false, obras, ahora, ahora + 30 * DIA
                )
            }
        }
    }

    private suspend fun <A> variasDe(l: List<A>, lee: suspend (A) -> List<Obra>): List<Obra> {
        val (hojas, error) = cadaUna(l, lee)
        // Se cayó el internet a la mitad: una lista mocha no reemplaza a la completa que ya estaba.
        if (hojas.count { it == null } * 5 > hojas.size) throw error ?: IOException("La guía no contestó")
        return hojas.filterNotNull().flatten().distinctBy { it.clave }
    }

    /**
     * Lo que acaba de salir para ver en casa, de la más nueva a la más vieja. La fecha de cine no sirve: una película
     * que estuvo tres meses en cartelera es nueva el día que se puede alquilar o entra a un servicio.
     */
    private suspend fun cineNuevo(ahora: Long, hoy: String): List<Obra> {
        val desde = Frases.dia(ahora - Obra.NUEVA * DIA)
        val fama = ConcurrentHashMap<String, Double>()
        // En cualquier país, y aparte lo de aquí cerca, que afuera se busca menos.
        val hojas = (1..4).map { null to it } + listOf("CO" to 1, "MX" to 1, "ES" to 1)
        val todas = variasDe(hojas) { (pais, pagina) ->
            pide(
                fondo, "discover/movie", "with_release_type" to "4", "release_date.gte" to desde, "release_date.lte" to hoy,
                "vote_count.gte" to "8", "sort_by" to "popularity.desc", "include_adult" to "false", "page" to "$pagina",
                *listOfNotNull(pais?.let { "region" to it }).toTypedArray()
            ).optJSONArray("results").objetos().filter { !OrbitGuide.isAnime(it) }.mapNotNull { j ->
                basica(j, "movie")?.takeIf { legible(it.titulo) && it.clase == "Película" }
                    ?.also { fama[it.clave] = j.optDouble("popularity", 0.0) }
            }
        }
        val vieja = Frases.dia(ahora - 540 * DIA)
        val conocidas = todas.filter { it.fecha >= vieja && (fama[it.clave] ?: 0.0) >= 8 }.sortedByDescending { fama[it.clave] }.take(56)
        return variasDe(conocidas) { o ->
            val (sala, casa) = estrenos(pide(fondo, "movie/${o.id}/release_dates"))
            if (casa in desde..hoy) listOf(o.copy(sala = sala, casa = casa)) else emptyList()
        }.sortedByDescending { it.casa }.take(36)
    }

    private val enColombia = listOf("watch_region" to "CO", "with_watch_monetization_types" to "flatrate")

    private suspend fun seriesNuevas(ahora: Long, hoy: String): List<Obra> {
        val desde = Frases.dia(ahora - 60 * DIA)
        val f = listOf(
            "with_type" to "2|4", "without_genres" to NO_SERIE, "first_air_date.gte" to desde, "first_air_date.lte" to hoy,
            "sort_by" to "popularity.desc", "include_adult" to "false"
        )
        return variasDe(
            listOf(
                enColombia + ("vote_count.gte" to "5"), enColombia + listOf("vote_count.gte" to "5", "page" to "2"),
                listOf("with_original_language" to "en|es", "vote_count.gte" to "15")
            )
        ) { lineas(pide("discover/tv", *(f + it).toTypedArray()), "tv") }
            .filter { it.fecha in desde..hoy && it.idioma != "ja" }.sortedByDescending { it.fecha }.take(36)
    }

    /** Series que ya venían y esta semana sacaron episodio o temporada. */
    private suspend fun episodiosNuevos(ahora: Long, hoy: String): List<Obra> {
        val desde = Frases.dia(ahora - 8 * DIA)
        val f = listOf(
            "with_type" to "2|4", "without_genres" to "$NO_SERIE,10766,10762", "air_date.gte" to desde, "air_date.lte" to hoy,
            "first_air_date.lte" to Frases.dia(ahora - 61 * DIA), "sort_by" to "popularity.desc", "include_adult" to "false"
        )
        val siguen = variasDe(
            listOf(
                enColombia + ("vote_count.gte" to "60"), enColombia + listOf("vote_count.gte" to "60", "page" to "2"),
                listOf("with_original_language" to "en|es", "vote_count.gte" to "300")
            )
        ) { lineas(pide("discover/tv", *(f + it).toTypedArray()), "tv") }.filter { it.idioma != "ja" }
        return variasDe(siguen.take(36)) { o -> listOf(conSerie(o, pide(fondo, "tv/${o.id}"))) }
            .filter { it.ultimoDia in desde..hoy }.sortedByDescending { it.ultimoDia }
    }

    /** Pide solo lo que ya toca renovar. Cada fila entra apenas llega; ninguna espera a otra. */
    suspend fun renueva(): Unit = withContext(Dispatchers.IO) {
        // Antes de leer lo guardado todo parece faltar y se bajaría completo otra vez en cada arranque.
        if (abrir.withLock { raiz } == null) return@withContext
        if (!renovar.tryLock()) return@withContext
        try {
            val ahora = System.currentTimeMillis()
            publicadas.update { l -> if (l.all { it.hasta > ahora }) l else l.filter { it.hasta > ahora } }
            var cambio = false
            coroutineScope {
                ORDEN.forEach { clave ->
                    val vieja = publicadas.value.find { it.clave == clave }
                    if (vieja != null && ahora - vieja.traida in 0 until cada.getValue(clave)) return@forEach
                    launch {
                        val nueva = try {
                            withTimeoutOrNull(if (clave.startsWith("nuevo")) 150_000L else 60_000L) { trae(clave) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logError(e)
                            null
                        }
                        if (nueva == null || nueva.obras.isEmpty()) return@launch
                        cambio = true
                        publicadas.update { l ->
                            ORDEN.mapNotNull { k -> if (k == clave) nueva else l.find { it.clave == k } }
                        }
                    }
                }
            }
            if (cambio) {
                guardaListas()
                limpia()
            }
            guardaNombres()
        } finally {
            renovar.unlock()
        }
    }

    /** Cómo se llama en los países de donde son los sitios. El primero es el de aquí. */
    suspend fun nombres(o: Obra): List<String> {
        val l = arrayListOf(o.titulo)
        if (o.soloNombre) return l
        try {
            val j = withContext(Dispatchers.IO) {
                pide("${o.tipo}/${o.id}", "append_to_response" to "translations,alternative_titles")
            }
            val t = j.optJSONObject("translations")?.optJSONArray("translations").objetos()
            for ((idioma, pais) in listOf("es" to "ES", "en" to "US")) {
                val d = t.firstOrNull { it.optString("iso_639_1") == idioma && it.optString("iso_3166_1") == pais }
                    ?.optJSONObject("data")
                (d?.texto("title") ?: d?.texto("name"))?.let { l += it }
            }
            l += o.original
            val otros = j.optJSONObject("alternative_titles")
            for (x in (otros?.optJSONArray("titles") ?: otros?.optJSONArray("results")).objetos())
                if (x.optString("iso_3166_1") in setOf("MX", "ES", "CO", "AR", "CL", "PE", "US")) x.texto("title")?.let { l += it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            l += o.original
        }
        return l.filter { it.isNotBlank() && legible(it) }.distinctBy { Frases.normal(it) }
    }

    /**
     * Si con ese nombre no se puede confundir con otra: ninguna de las que se llaman igual (y son de ese
     * [anio], cuando se sabe) es conocida al lado de ella.
     */
    suspend fun unica(o: Obra, anio: Int?): Boolean = try {
        val nombres = listOf(o.titulo, o.original).filter { it.isNotBlank() && legible(it) }.distinctBy { Frases.normal(it) }
        val suyos = nombres.map { Frases.normal(it) }
        val halladas = withContext(Dispatchers.IO) {
            nombres.flatMap { q ->
                pide(redYa, "search/${o.tipo}", "query" to q.take(100), "include_adult" to "false")
                    .optJSONArray("results").objetos().mapNotNull { basica(it, o.tipo) }
            }
        }
        val votos = maxOf(o.votos, halladas.firstOrNull { it.id == o.id }?.votos ?: 0)
        halladas.none { x ->
            x.id != o.id && (anio == null || x.anio == anio) && x.votos * 10 > votos &&
                listOf(x.titulo, x.original).any { Frases.normal(it) in suyos }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logError(e)
        true
    }

    /** Una ficha guardada en el equipo, para cuando la aplicación vuelve de estar cerrada. */
    fun guardada(clave: String): Obra? = fichas[clave] ?: leeFicha(clave)

    class Capitulo(val nombre: String, val resena: String, val minutos: Int)

    private val temporadas = ConcurrentHashMap<String, Map<Int, Capitulo>>()

    /** Nombres, reseñas y duración de los episodios de una temporada. Vacío si no se sabe. */
    suspend fun temporada(o: Obra, n: Int): Map<Int, Capitulo> {
        if (!o.serie || o.soloNombre || n < 0) return emptyMap()
        temporadas["${o.id}/$n"]?.let { return it }
        return try {
            val j = withContext(Dispatchers.IO) { pide("tv/${o.id}/season/$n") }
            j.optJSONArray("episodes").objetos().associate {
                it.optInt("episode_number") to Capitulo(
                    it.texto("name").orEmpty(), it.texto("overview").orEmpty().replace(Regex("\\s+"), " "), it.optInt("runtime")
                )
            }.also { temporadas["${o.id}/$n"] = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            emptyMap()
        }
    }

    // ── Explorar y Buscar ──────────────────────────────────────────────────────────────────────

    /** Una página de la guía y cuántas hay. */
    class Hojeada(val obras: List<Obra>, val paginas: Int)

    /** Una página entera, sin apartar nada: ni anime, ni lo poco conocido, ni lo que no tiene carátula. */
    suspend fun hojea(ruta: String, tipo: String?, pagina: Int, filtros: List<Pair<String, String>>): Hojeada =
        withContext(Dispatchers.IO) {
            val datos = (filtros + listOf("include_adult" to "false", "page" to "$pagina")).toTypedArray()
            fun lee(j: JSONObject): List<Obra> = j.optJSONArray("results").objetos().mapNotNull { x ->
                val t = tipo ?: x.optString("media_type")
                if (t == "movie" || t == "tv") basica(x, t) else null
            }
            val j = pide(redYa, ruta, *datos)
            var obras = lee(j)
            // Sin nombre en español viene en su alfabeto: se cambia por el internacional, y si no tiene, se deja.
            if (obras.any { !legible(it.titulo) }) {
                val otros = try {
                    lee(pide(redYa, ruta, *datos, "language" to "en-US")).associateBy { it.clave }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logError(e)
                    emptyMap()
                }
                obras = obras.map { o ->
                    if (legible(o.titulo)) o
                    else otros[o.clave]?.titulo?.takeIf { legible(it) }?.let { o.copy(titulo = it) } ?: o
                }
            }
            // Cuando se pregunta por un país, la fecha que contesta es la de allá, y esa es la que vale.
            val deAlla = filtros.any { it.first == "region" }
            Hojeada(
                obras.map { o -> fichas[o.clave]?.let { if (deAlla && o.fecha.isNotEmpty()) it.copy(fecha = o.fecha) else it } ?: o },
                j.optInt("total_pages")
            )
        }

    /** Lo que la guía tiene con ese nombre; con el de una persona, sus títulos más conocidos al final. */
    suspend fun busca(texto: String, pagina: Int): Hojeada = withContext(Dispatchers.IO) {
        val j = pide(redYa, "search/multi", "query" to texto.take(100), "include_adult" to "false", "page" to "$pagina")
        val x = j.optJSONArray("results").objetos()
        fun de(l: List<JSONObject>) = l.mapNotNull { o ->
            o.optString("media_type").takeIf { it == "movie" || it == "tv" }?.let { basica(o, it) }
        }
        val gente = x.filter { it.optString("media_type") == "person" }.take(3)
            .flatMap { de(it.optJSONArray("known_for").objetos()) }
        Hojeada((de(x) + gente).distinctBy { it.clave }.map { fichas[it.clave] ?: it }, j.optInt("total_pages"))
    }
}
