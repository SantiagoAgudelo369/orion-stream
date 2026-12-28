package com.lagradost.cloudstream3.orion

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.utils.DataStoreHelper
import java.util.Locale

/** Una pestaña: su nombre, sus opciones si tiene, y cómo se arma su catálogo. */
internal class Pestana(
    val clave: String,
    val nombre: String,
    val nota: String = "",
    val subs: List<String> = emptyList(),
    /** false = se arma de nuevo cada vez que se abre. */
    val guarda: Boolean = true,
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
        if (!p.guarda) return p.crea(sub).also { c -> c.foco = catalogos.put(k, c)?.foco ?: 0 }
        return catalogos.getOrPut(k) { p.crea(sub) }
    }

    fun mas(c: Catalogo) = c.mas(viewModelScope)
    fun hayMasSitios() = catalogos.values.forEach { it.hayMasSitios() }

    // ── Explorar ───────────────────────────────────────────────────────────────────────────────
    private fun de(vararg clases: String): (SearchResponse) -> Boolean = { workTypeClass(it.type) in clases }

    private fun todo(
        cine: List<Pair<String, String>>?, tv: List<Pair<String, String>>?,
        deSitios: ((SearchResponse) -> Boolean)? = null, desde: Int? = null, hasta: Int? = null
    ) = Catalogo(
        listOfNotNull(cine?.let { Corriente("movie", it + POPULAR, desde, hasta) }, tv?.let { Corriente("tv", it + POPULAR, desde, hasta) }),
        if (deSitios != null) rastreo else null, sirve = deSitios ?: { true }
    )

    fun explorar(): List<Pestana> {
        val sitios = sitios().filter { it.hasMainPage }.sortedBy { it.name.lowercase() }
        val anios = listOf(Dias.anio() + 1) + (Dias.anio() downTo 1900)
        return listOf(
            Pestana("todo", "Todo") { todo(emptyList(), emptyList(), { true }) },
            Pestana("cine", "Películas") { todo(emptyList(), null, de("movie")) },
            Pestana("series", "Series") { todo(null, emptyList(), de("tv")) },
            Pestana("anime", "Anime") {
                val f = listOf("with_genres" to "16", "with_original_language" to "ja")
                todo(f, f, de("anime"))
            },
            Pestana("documentales", "Documentales") {
                val f = listOf("with_genres" to "99")
                todo(f, f, de("documentary"))
            },
            Pestana("infantil", "Infantil") {
                todo(listOf("with_genres" to "10751"), listOf("with_genres" to "10762"), de("cartoon"))
            },
            Pestana("novelas", "Novelas") {
                todo(null, listOf("with_genres" to "10766"), { it.type == TvType.AsianDrama })
            },
            Pestana("genero", "Género", subs = GENEROS.map { it.nombre }) { i ->
                val g = GENEROS[i]
                fun f(v: String?) = v?.let {
                    listOf(if (it.startsWith("k")) "with_keywords" to it.drop(1) else "with_genres" to it)
                }
                todo(f(g.cine), f(g.tv))
            },
            Pestana("anio", "Año", subs = anios.map { "$it" } + "Antes de 1900" + "Sin fecha") { i ->
                val a = anios.getOrNull(i)
                if (a != null) todo(emptyList(), emptyList(), desde = Dias.de(a, 1, 1), hasta = Dias.de(a, 12, 31))
                else if (i == anios.size) todo(emptyList(), emptyList(), desde = Dias.de(1800, 1, 1), hasta = Dias.de(1899, 12, 31))
                else Catalogo(listOf(SinFecha("movie", APARTE), SinFecha("tv")))
            },
            Pestana("pais", "País", subs = PAISES.map { it.second }) { i ->
                val f = listOf("with_origin_country" to PAISES[i].first)
                todo(f, f)
            }
        ) + if (sitios.isEmpty()) emptyList() else listOf(
            Pestana("sitio", "Sitio", subs = sitios.map { it.name }) { i ->
                val s = sitios[i]
                Catalogo(
                    sitios = Rastreo(3, lugar("explorar").seccion["sitio/${s.name}"]) { listOf(s) }, une = false,
                    vacio = "${s.name} no está respondiendo."
                )
            }
        )
    }

    /** Secciones de un sitio, para escoger una sola. */
    fun secciones(i: Int): List<String> =
        sitios().filter { it.hasMainPage }.sortedBy { it.name.lowercase() }.getOrNull(i)?.mainPage?.map { it.name }.orEmpty()

    // ── Lo último ──────────────────────────────────────────────────────────────────────────────
    fun ultimo(): List<Pestana> {
        val hoy = Frases.dia()
        fun fijas(l: Guia.Lista) = Catalogo(
            fijas = l.obras.mapIndexed { i, o ->
                Tarjeta("${l.clave}:$i:${o.clave}", o.titulo, Guia.sabida(o), puesto = if (l.puestos) i + 1 else 0)
            }, puestos = l.puestos
        )
        fun reciente(tipo: String, campo: String) = Catalogo(
            listOf(
                Corriente(
                    tipo, listOf(
                        "watch_region" to "CO", "with_watch_monetization_types" to "flatrate", "$campo.lte" to hoy,
                        "sort_by" to "$campo.desc", "vote_count.gte" to "5"
                    ), parte = false
                )
            )
        )
        val netflix = Guia.listas.value.filter { it.clave.startsWith("netflix") }.map { l ->
            val tv = l.clave == "netflix-series"
            Pestana(
                l.clave, if (tv) "Series en Netflix" else "Cine en Netflix",
                "Las 10 más vistas en Netflix Colombia, " + l.nota.substringAfter("películas, "), guarda = false
            ) { fijas(l) }
        }
        return netflix + listOf(
            Pestana("hoy", "Hoy en el mundo", "Lo que más se mira hoy en todo el mundo, según TMDB") {
                Catalogo(listOf(Corriente("todo", ruta = "trending/all/day", parte = false)))
            },
            Pestana("semana", "Esta semana", "Lo que más se miró esta semana en todo el mundo, según TMDB") {
                Catalogo(listOf(Corriente("todo", ruta = "trending/all/week", parte = false)))
            },
            Pestana("cine", "Cine reciente", "De la más nueva a la más vieja, en los servicios que hay en Colombia") {
                reciente("movie", "primary_release_date")
            },
            Pestana("series", "Series recientes", "De la más nueva a la más vieja, en los servicios que hay en Colombia") {
                reciente("tv", "first_air_date")
            },
            Pestana("sitios", "Nuevo en tus sitios", "En el orden en que cada sitio lo va subiendo") {
                Catalogo(sitios = rastreo, vacio = "Tus sitios no están respondiendo.")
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
        }, vacio = "Todavía no has guardado nada. Abre una película o una serie y escoge «Guardar en Mi lista».")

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

    private companion object {
        /** Conciertos, peleas, especiales de humor y demás que la guía deja por fuera si no se piden. */
        val APARTE = listOf("include_video" to "true")
        val POPULAR = listOf("sort_by" to "popularity.desc") + APARTE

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
