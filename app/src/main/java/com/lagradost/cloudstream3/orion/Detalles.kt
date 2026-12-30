package com.lagradost.cloudstream3.orion

import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/** Alguien del reparto y a quién hace. */
internal class Persona(val id: Int, val nombre: String, val papel: String, val foto: String?)

/** Todo lo demás que la guía sabe de un título, ya dicho en palabras. */
internal class Detalles(
    val lema: String = "",
    /** «Dirección», «James Cameron». En el orden en que interesan. */
    val datos: List<Pair<String, String>> = emptyList(),
    val gente: List<Persona> = emptyList(),
    /** Las otras partes, por fecha de estreno. */
    val saga: List<Obra> = emptyList(),
    val parecidas: List<Obra> = emptyList(),
) {
    companion object {
        private val es = Locale("es")

        /** Lee la respuesta de la guía. [partes] son las obras de su saga y [parecidas] las que recomienda. */
        fun de(o: Obra, j: JSONObject, partes: List<Obra>, parecidas: List<Obra>): Detalles {
            val creditos = j.optJSONObject(if (o.serie) "aggregate_credits" else "credits")
            val equipo = creditos?.optJSONArray("crew").objetos()
            fun oficio(vararg cual: String) = equipo.filter { x ->
                x.optString("job") in cual || x.optJSONArray("jobs").objetos().any { it.optString("job") in cual }
            }.mapNotNull { it.texto("name") }.distinct()

            val d = ArrayList<Pair<String, String>>()
            fun pon(que: String, v: String?) {
                if (!v.isNullOrBlank()) d += que to v
            }
            if (o.serie) {
                pon("Creada por", junta(j.optJSONArray("created_by").objetos().mapNotNull { it.texto("name") }.take(3)))
                pon("Estreno", fecha(o.fecha))
                val t = j.optInt("number_of_seasons")
                val e = j.optInt("number_of_episodes")
                if (t > 0 && e > 0) pon("Tiene", Frases.temporadas(t) + ", " + if (e == 1) "1 episodio" else "$e episodios")
                j.optJSONObject("next_episode_to_air")?.let { n ->
                    pon("Próximo episodio", fecha(n.texto("air_date").orEmpty())?.let {
                        "$it, temporada ${n.optInt("season_number")}, episodio ${n.optInt("episode_number")}"
                    })
                } ?: pon("¿Sigue?", when (j.optString("status")) {
                    "Ended" -> "No, ya terminó"
                    "Canceled" -> "No, la cancelaron"
                    "Returning Series" -> "Sí, todavía sin fecha"
                    else -> null
                })
                pon("Canal", junta(j.optJSONArray("networks").objetos().mapNotNull { it.texto("name") }.take(2)))
            } else {
                pon("Dirección", junta(oficio("Director").take(3)))
                pon("Guion", junta(oficio("Screenplay", "Writer").ifEmpty { oficio("Story", "Novel") }.take(3)))
                pon("Estreno", fecha(o.fecha))
            }
            pon("Edad", edad(j, o.serie))
            if (o.votos > 4 && o.nota > 0) pon("Nota", "${Frases.nota(o.nota)} de 10, con ${Frases.miles(o.votos)} votos")
            if (Frases.normal(o.original) != Frases.normal(o.titulo)) pon("Título original", o.original)
            val paises = j.optJSONArray("production_countries").objetos().mapNotNull { it.texto("iso_3166_1") }
                .ifEmpty { j.lista("origin_country") }.map { Locale("", it).getDisplayCountry(es) }.filter { it.length > 2 }
            pon("País", junta(paises.take(3)))
            pon("Idioma original", o.idioma.takeIf { it.length == 2 }?.let { Locale(it).getDisplayLanguage(es) }
                ?.takeIf { it.length > 2 }?.replaceFirstChar { it.uppercase() })
            pon("Música", junta(oficio("Original Music Composer").take(2)))
            val costo = j.optLong("budget")
            val gano = j.optLong("revenue")
            pon("Costó", costo.takeIf { it >= 1_000_000 }?.let { dinero(it) })
            pon("Recogió en cines", gano.takeIf { it >= 1_000_000 }?.let { dinero(it) })
            pon("En Colombia está en", o.servicio)

            val gente = creditos?.optJSONArray("cast").objetos().mapNotNull { x ->
                val nombre = x.texto("name") ?: return@mapNotNull null
                val papel = x.texto("character") ?: x.optJSONArray("roles").objetos().firstNotNullOfOrNull { it.texto("character") }
                Persona(x.optInt("id"), nombre, papel(papel.orEmpty()), x.texto("profile_path"))
            }.distinctBy { it.id }.take(24)
            return Detalles(
                j.texto("tagline").orEmpty(), d, gente,
                partes.filter { it.fecha.isNotEmpty() }.sortedBy { it.fecha }.takeIf { it.size > 1 }.orEmpty(),
                parecidas.filter { p -> p.clave != o.clave && partes.none { it.clave == p.clave } },
            )
        }

        private fun junta(l: List<String>) = l.joinToString(", ")

        /** «24 de octubre de 2025». */
        fun fecha(dia: String): String? = Frases.larga(dia)

        /** «350 millones de dólares», «1.486 millones de dólares». */
        fun dinero(n: Long): String {
            val m = (n / 1_000_000.0).roundToInt()
            return if (m == 1) "1 millón de dólares" else "${Frases.miles(m)} millones de dólares"
        }

        /** Los personajes llegan con notas en inglés: «Jake (voice)», «Self». */
        fun papel(p: String): String {
            val t = p.replace(Regex("""\((uncredited|credit only|rumored)\)""", RegexOption.IGNORE_CASE), " ")
                .replace(Regex("""\(voice\)""", RegexOption.IGNORE_CASE), "(voz)")
                .replace(Regex("""\(archive (footage|sound)\)""", RegexOption.IGNORE_CASE), "(archivo)")
                .replace(Regex("""\s*/\s*"""), ", ").replace(Regex("""\s+"""), " ").trim(' ', ',')
            return if (Regex("""^(self|himself|herself|themselves)\b.*""", RegexOption.IGNORE_CASE).matches(t)) "En persona" else t
        }

        private val PAISES = listOf("CO", "ES", "US", "MX", "AR", "BR", "DE")

        private fun edad(j: JSONObject, serie: Boolean): String? {
            val r = j.optJSONObject(if (serie) "content_ratings" else "release_dates")?.optJSONArray("results").objetos()
                .associateBy { it.optString("iso_3166_1") }
            for (p in PAISES) {
                val x = r[p] ?: continue
                val c = if (serie) listOfNotNull(x.texto("rating"))
                else x.optJSONArray("release_dates").objetos().mapNotNull { it.texto("certification") }
                c.firstNotNullOfOrNull { edad(it, p) }?.let { return it }
            }
            return null
        }

        /** Cada país le dice distinto: «PG-13», «B15», «12», «TV-MA». */
        fun edad(c: String, pais: String): String? {
            val n = Regex("""\d+""").find(c)?.value?.toIntOrNull()
            return when {
                n != null -> if (n < 1) "Para todos" else "Desde $n años"
                c == "R" || c == "TV-MA" || (pais == "MX" && c in setOf("C", "D")) -> "Desde 18 años"
                pais == "MX" && c == "B" -> "Desde 12 años"
                c == "PG" || c == "TV-PG" -> "Niños, con un adulto"
                c in setOf("G", "TV-G", "TV-Y", "A", "AA", "T", "TP", "ATP", "APTA", "L", "U") -> "Para todos"
                else -> null
            }
        }
    }
}
