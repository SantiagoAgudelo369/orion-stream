package com.lagradost.cloudstream3.orion

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

/** Una pestaña: su nombre, sus opciones si tiene, y cómo se arma su catálogo. */
internal class Pestana(
    val clave: String,
    val nombre: String,
    val nota: String = "",
    val subs: List<String> = emptyList(),
    /** false = se arma de nuevo cada vez que se abre. */
    val guarda: Boolean = true,
    /** Cuándo se trajo su lista: con una nueva se arma otra vez. */
    val traida: Long = 0L,
    val crea: (Int) -> Catalogo,
)

/** Qué se puede recorrer y dónde quedó la persona. Vive con la aplicación. */
internal class MuroModelo : ViewModel() {
    class Lugar {
        var pestana: String? = null

        /** Por nombre: la lista de sitios se reordena cuando terminan de cargar. */
        val sub = HashMap<String, String>()
        val seccion = HashMap<String, Int>()
        var enMuro = false
    }

    private val lugares = HashMap<String, Lugar>()
    fun lugar(pantalla: String) = lugares.getOrPut(pantalla) { Lugar() }

    var sitios: () -> List<MainAPI> = { emptyList() }
    private val rastreo = Rastreo { sitios() }

    /** Los últimos que se abrieron, con su puesto; los demás se vuelven a armar. */
    private val catalogos = object : LinkedHashMap<String, Catalogo>(16, .75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Catalogo>?) = size > 6
    }

    fun catalogo(pantalla: String, p: Pestana, sub: Int): Catalogo {
        val n = p.subs.getOrNull(sub) ?: "$sub"
        val k = "$pantalla/${p.clave}/$n/${lugar(pantalla).seccion["${p.clave}/$n"] ?: -1}"
        val ya = catalogos[k]
        if (!p.guarda) return p.crea(sub).also { c ->
            c.foco = ya?.foco ?: 0
            catalogos[k] = c
        }
        // A quien va bajando por las carátulas no se le cambian porque haya llegado una lista más nueva.
        if (ya != null && (ya.traida == p.traida || ya.foco > 0)) return ya
        return p.crea(sub).also {
            it.traida = p.traida
            catalogos[k] = it
        }
    }

    fun mas(c: Catalogo) = c.mas(viewModelScope)
    fun hayMasSitios() = catalogos.values.forEach { it.hayMasSitios() }

    private var dudas: Job? = null

    /** Con la pantalla quieta se confirma qué es lo que trae cada sitio. */
    fun confirma(l: List<Tarjeta>, alSaber: () -> Unit) {
        dudas?.cancel()
        dudas = viewModelScope.launch { Guia.confirma(l, alSaber) }
    }

    // ── Explorar ───────────────────────────────────────────────────────────────────────────────
    /** Lo de los sitios va donde dice la guía; si ella no lo conoce, donde diga el sitio. */
    private fun de(clase: String): (SearchResponse) -> Boolean = { c ->
        val o = Guia.conocida(c)
        val suya = workTypeClass(c.type)
        when {
            o != null -> when (clase) {
                "movie" -> !o.serie && o.clase != "Documental"
                "tv" -> o.serie && o.clase !in PROGRAMAS && o.clase !in APARTE_DE_SERIES
                "documentary" -> o.clase == "Documental" || o.clase == "Docuserie"
                "anime" -> o.clase == "Anime"
                else -> suya == clase
            }

            (clase == "movie" || clase == "tv") && (suya == "movie" || suya == "tv") -> (Guia.tipoSabido(c) ?: suya) == clase
            else -> suya == clase
        }
    }

    private fun cine(vararg f: Pair<String, String>) = "movie" to f.toList()
    private fun tv(vararg f: Pair<String, String>) = "tv" to f.toList()

    private fun todo(
        vararg de: Pair<String, List<Pair<String, String>>>,
        deSitios: ((SearchResponse) -> Boolean)? = null, desde: Int? = null, hasta: Int? = null,
        orden: List<Pair<String, String>> = POPULAR,
        /** Lo que va arriba, en ese orden; después sigue todo lo demás. */
        antes: List<Pair<String, String>> = emptyList(),
        solo: (Obra) -> Boolean = { true },
        pie: ((Tarjeta) -> String)? = QUE_ES
    ) = Catalogo(
        de.map { (tipo, f) ->
            EnFila((antes.map { f + it } + listOf(f)).map { Corriente(tipo, it + orden, desde, hasta) }, solo)
        },
        if (deSitios != null) rastreo else null, sirve = deSitios ?: { true }, pie = pie
    )

    fun explorar(): List<Pestana> {
        val sitios = sitios().filter { it.hasMainPage }.sortedBy { it.name.lowercase() }
        val anios = listOf(Dias.anio() + 1) + (Dias.anio() downTo 1900)
        return listOf(
            Pestana("todo", "Todo") { todo(cine(), tv(), deSitios = { true }) },
            Pestana("cine", "Películas") {
                todo(cine("without_genres" to "99"), deSitios = de("movie"), orden = CONOCIDAS, pie = { Renglones.pie(it, "Película") })
            },
            Pestana("series", "Series") {
                // El anime y las novelas tienen su pestaña.
                todo(
                    tv("with_type" to "2|4|6", "without_genres" to "${Guia.NO_SERIE},10766"), deSitios = de("tv"),
                    solo = { it.clase !in APARTE_DE_SERIES }, pie = { Renglones.pie(it, "Serie") }
                )
            },
            Pestana("programas", "Programas", subs = VARIOS.map { it.nombre }) { i ->
                val v = VARIOS[i]
                if (v.palabras != null) todo(
                    cine("with_keywords" to v.palabras), antes = IDIOMA, pie = { Renglones.pie(it, it.obra?.clase.orEmpty()) }
                )
                // Los que la guía rotula así, y aparte los que solo tienen el género.
                else todo(
                    tv("with_type" to "${v.forma}"),
                    tv("with_type" to (0..6).filter { it != v.forma }.joinToString("|"), "with_genres" to v.genero.orEmpty()),
                    antes = IDIOMA, pie = { Renglones.pie(it, it.obra?.clase.orEmpty()) }
                )
            },
            Pestana("anime", "Anime") {
                val f = arrayOf("with_genres" to "16", "with_original_language" to "ja")
                todo(cine(*f), tv(*f), deSitios = de("anime"), antes = listOf("vote_count.gte" to "300"), pie = FORMATO)
            },
            Pestana("documentales", "Documentales") {
                todo(
                    cine("with_genres" to "99"), tv("with_genres" to "99"),
                    tv("with_type" to "0", "without_genres" to "99"), deSitios = de("documentary"),
                    antes = listOf("vote_count.gte" to "30"), pie = FORMATO
                )
            },
            Pestana("infantil", "Infantil") {
                todo(
                    cine("with_genres" to "10751"), tv("with_genres" to "10762"), deSitios = de("cartoon"),
                    antes = listOf("vote_count.gte" to "100"), pie = FORMATO
                )
            },
            Pestana("novelas", "Novelas") {
                todo(
                    tv("with_genres" to "10766"),
                    deSitios = { it.type == TvType.AsianDrama || Guia.conocida(it)?.clase == "Novela" },
                    antes = IDIOMA.take(1), pie = { Renglones.pie(it, "Novela") }
                )
            },
            Pestana("genero", "Género", subs = GENEROS.map { it.nombre }) { i ->
                val g = GENEROS[i]
                fun f(v: String) = if (v.startsWith("k")) "with_keywords" to v.drop(1) else "with_genres" to v
                todo(
                    *listOfNotNull(g.cine?.let { cine(f(it)) }, g.tv?.let { tv(f(it)) }).toTypedArray(),
                    // Los que solo son de televisión arrancaban con programas coreanos y chinos.
                    antes = if (g.cine == null) IDIOMA else emptyList()
                )
            },
            Pestana("anio", "Año", subs = anios.map { "$it" } + "Antes de 1900" + "Sin fecha") { i ->
                val a = anios.getOrNull(i)
                if (a != null) todo(cine(), tv(), desde = Dias.de(a, 1, 1), hasta = Dias.de(a, 12, 31))
                else if (i == anios.size) todo(cine(), tv(), desde = Dias.de(1800, 1, 1), hasta = Dias.de(1899, 12, 31))
                else Catalogo(listOf(SinFecha("movie", APARTE), SinFecha("tv")), pie = QUE_ES)
            },
            Pestana("pais", "País", subs = PAISES.map { it.second }) { i ->
                val f = "with_origin_country" to PAISES[i].first
                todo(cine(f), tv(f))
            }
        ) + if (sitios.isEmpty()) emptyList() else listOf(
            Pestana("sitio", "Sitio", subs = sitios.map { it.name }) { i ->
                val s = sitios[i]
                Catalogo(
                    sitios = Rastreo(3, lugar("explorar").seccion["sitio/${s.name}"]) { listOf(s) }, une = false,
                    vacio = "${s.name} no está respondiendo.", pie = QUE_ES
                )
            }
        )
    }

    /** Secciones de un sitio, para escoger una sola. */
    fun secciones(i: Int): List<String> =
        sitios().filter { it.hasMainPage }.sortedBy { it.name.lowercase() }.getOrNull(i)?.mainPage?.map { it.name }.orEmpty()

    // ── Lo nuevo ───────────────────────────────────────────────────────────────────────────────
    fun ultimo(): List<Pestana> {
        val hoy = Frases.dia()
        val antes = Frases.dia(System.currentTimeMillis() - (Obra.NUEVA + 1) * Dias.UNO)
        fun de(clave: String, nombre: String, nota: (Guia.Lista) -> String, sigue: () -> Corriente? = { null }): Pestana? {
            val l = Guia.listas.value.find { it.clave == clave }?.let { l ->
                if (clave == Guia.NUEVAS) l.con(l.obras.filter { Guia.esta(it) != false }) else l
            } ?: return null
            return Pestana(clave, nombre, nota(l), traida = l.traida) {
                Catalogo(
                    listOfNotNull(sigue()),
                    fijas = l.obras.mapIndexed { i, o ->
                        val s = Guia.sabida(o)
                        Tarjeta("${l.clave}:$i:${o.clave}", o.titulo, s, puesto = if (l.puestos) i + 1 else 0)
                            .also { it.pie = Guia.pie(clave, s, hoy) }
                    }, puestos = l.puestos, pie = { t -> t.obra?.fecha?.let { Frases.mesAnio(it) }.orEmpty() }
                )
            }
        }
        return listOfNotNull(
            de("nuevo-cine", "Películas nuevas", { "Ya se pueden ver en casa. Primero la que salió más hace poco." }) {
                Corriente(
                    "movie", listOf(
                        "region" to "US", "with_release_type" to "4|5|6", "release_date.lte" to hoy,
                        "primary_release_date.lte" to antes, "without_genres" to "99",
                        "vote_count.gte" to "40", "sort_by" to "primary_release_date.desc"
                    ), parte = false
                )
            },
            de("nuevo-series", "Series nuevas", { "Acaban de estrenar su primera temporada." }) {
                Corriente(
                    "tv", listOf(
                        "with_type" to "2|4", "without_genres" to Guia.NO_SERIE, "first_air_date.lte" to antes,
                        "vote_count.gte" to "20", "sort_by" to "first_air_date.desc"
                    ), parte = false
                )
            },
            de("nuevo-episodios", "Episodios nuevos", { "Series que ya venían y esta semana sacaron episodio o temporada." }),
            Pestana("cines", "En cines", "Lo que está en las salas de Colombia. Casi nada de esto ha salido para ver en casa.") {
                Catalogo(listOf(Corriente("movie", listOf("region" to "CO"), ruta = "movie/now_playing", parte = false)), pie = { t ->
                    t.obra?.let { o -> if (o.casa.isNotEmpty() && o.casa <= hoy) "Ya en casa" else "Desde " + Frases.corta(o.fecha, hoy) }.orEmpty()
                })
            },
            de("netflix-cine", "Películas en Netflix", { "Las 10 más vistas en Netflix Colombia, " + it.nota }),
            de("netflix-series", "Series en Netflix", { "Las 10 más vistas en Netflix Colombia, " + it.nota }),
            Pestana("hoy", "Hoy en el mundo", "Lo que más se mira hoy en todo el mundo, según TMDB") {
                Catalogo(listOf(Corriente("todo", ruta = "trending/all/day", parte = false)), pie = QUE_ES)
            },
            Pestana("semana", "Esta semana", "Lo que más se miró esta semana en todo el mundo, según TMDB") {
                Catalogo(listOf(Corriente("todo", ruta = "trending/all/week", parte = false)), pie = QUE_ES)
            },
            Pestana("sitios", "Nuevo en tus sitios", "En el orden en que cada sitio lo va subiendo") {
                Catalogo(sitios = rastreo, vacio = "Tus sitios no están respondiendo.", pie = QUE_ES)
            }
        )
    }

    // ── Mi lista ───────────────────────────────────────────────────────────────────────────────
    fun miLista(): List<Pestana> {
        val guardadas = DataStoreHelper.getAllWatchStateIds().orEmpty().mapNotNull { id ->
            DataStoreHelper.getBookmarkedData(id)?.let { DataStoreHelper.getResultWatchState(id) to it }
        }.sortedByDescending { it.second.latestUpdatedTime }
        val favoritas = DataStoreHelper.getAllFavorites().sortedByDescending { it.latestUpdatedTime }
        fun fijas(l: List<SearchResponse>) = Catalogo(fijas = l.distinctBy { it.apiName + "|" + it.url }.map { r ->
            Tarjeta("p:${r.apiName}|${r.url}", Frases.limpia(r.name).first.first(), Guia.conocida(r), r)
        }, vacio = "Todavía no has guardado nada. Abre una película o una serie y escoge «Guardar en Mi lista».", pie = QUE_ES)

        val todas = (guardadas.map { it.second.latestUpdatedTime to (it.second as SearchResponse) } +
            favoritas.map { it.latestUpdatedTime to (it as SearchResponse) }).sortedByDescending { it.first }.map { it.second }
        val l = arrayListOf(Pestana("todas", "Todo", guarda = false) { fijas(todas) })
        for ((estado, nombre) in listOf(
            WatchType.PLANTOWATCH to "Por ver", WatchType.WATCHING to "Viéndola", WatchType.ONHOLD to "En pausa",
            WatchType.COMPLETED to "Ya la vi", WatchType.DROPPED to "La dejé"
        )) {
            val suyas = guardadas.filter { it.first == estado }.map { it.second }
            if (suyas.isNotEmpty() && suyas.size < todas.size) l += Pestana(estado.name, nombre, guarda = false) { fijas(suyas) }
        }
        if (favoritas.isNotEmpty() && favoritas.size < todas.size) l += Pestana("favoritas", "Favoritas", guarda = false) { fijas(favoritas) }
        return if (l.size > 1) l else listOf(Pestana("todas", "Mi lista", guarda = false) { fijas(todas) })
    }

    private class Genero(val nombre: String, val cine: String?, val tv: String?)

    /** Lo que no es película ni serie: por cómo lo rotula la guía, por su género o por palabras clave. */
    private class Varios(val nombre: String, val forma: Int = 0, val genero: String? = null, val palabras: String? = null)

    private companion object {
        /** Conciertos, peleas, especiales de humor y demás que la guía deja por fuera si no se piden. */
        val APARTE = listOf("include_video" to "true")
        val CONOCIDAS = listOf("sort_by" to "popularity.desc")
        val POPULAR = CONOCIDAS + APARTE

        /** Donde hay de todo, debajo de cada carátula dice qué es. */
        val QUE_ES: (Tarjeta) -> String = { Renglones.clase(it, true) }
        val FORMATO: (Tarjeta) -> String = { it.obra?.formato ?: Renglones.clase(it, true) }

        val PROGRAMAS = setOf("Programa", "Noticias")
        val APARTE_DE_SERIES = setOf("Docuserie", "Anime", "Novela")

        /** Primero lo hablado en español y después lo que viene en inglés. */
        val IDIOMA = listOf("with_original_language" to "es", "with_original_language" to "en")
        val VARIOS = listOf(
            Varios("Concursos y realities", 3, "10764"), Varios("Entrevistas", 5, "10767"), Varios("Noticias", 1, "10763"),
            Varios("Conciertos", palabras = "156205|318730"), Varios("Humor", palabras = "9716"),
            Varios("Lucha y peleas", palabras = "331674|379494|271585|308144")
        )

        /** Donde la guía de series no tiene el género, se usa su palabra clave (k). */
        val GENEROS = listOf(
            Genero("Acción", "28", "10759"), Genero("Animación", "16", "16"), Genero("Aventura", "12", "10759"),
            Genero("Ciencia ficción", "878", "10765"), Genero("Comedia", "35", "35"), Genero("Crimen", "80", "80"),
            Genero("Documental", "99", "99"), Genero("Drama", "18", "18"), Genero("Entrevistas", null, "10767"),
            Genero("Familia", "10751", "10751"), Genero("Fantasía", "14", "10765"), Genero("Guerra", "10752", "10768"),
            Genero("Historia", "36", null), Genero("Misterio", "9648", "9648"), Genero("Música", "10402", null),
            Genero("Noticias", null, "10763"), Genero("Película de TV", "10770", null),
            Genero("Romance", "10749", "k9840"), Genero("Suspenso", "53", "k316362|12565|10291"),
            Genero("Telerrealidad", null, "10764"), Genero("Terror", "27", "k315058|3133|12377"),
            Genero("Vaqueros", "37", "37")
        )

        /** Primero los de aquí cerca y los que más producen; después todos los demás, en orden alfabético. */
        val PAISES: List<Pair<String, String>> by lazy {
            val es = Locale("es", "CO")
            val primero = listOf(
                "CO", "MX", "AR", "ES", "US", "GB", "KR", "JP", "FR", "IT", "BR", "TR", "DE", "IN", "CN", "CA",
                "CL", "PE", "VE", "EC"
            )
            val collator = java.text.Collator.getInstance(es)
            val resto = Locale.getISOCountries().filter { it !in primero }
                .map { it to Locale("", it).getDisplayCountry(es) }.sortedWith { a, b -> collator.compare(a.second, b.second) }
            primero.map { it to Locale("", it).getDisplayCountry(es) } + resto
        }
    }
}
