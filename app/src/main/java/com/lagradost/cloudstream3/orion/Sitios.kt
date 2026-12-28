package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.ui.result.FichaServerOption
import com.lagradost.cloudstream3.ui.result.languageHint
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities

/** Cómo se lee en español lo que cada sitio dice de sus servidores. No inventa: lo que no consta, no se dice. */
internal object Sitios {
    fun idioma(o: FichaServerOption): String = when (val i = languageHint(o.link)) {
        null -> if (o.link.audioTracks.size > 1) "${o.link.audioTracks.size} idiomas" else "Idioma sin dato"
        "Subtitulado", "VOSE" -> "Subtitulada"
        "Dual" -> "Dos idiomas"
        else -> i
    }

    fun calidad(o: FichaServerOption): String {
        val q = o.link.quality
        val sabe = q > 0 && q != Qualities.Unknown.value
        return when {
            sabe -> Qualities.getStringByInt(q).ifBlank { "${q}p" }
            o.link.type == ExtractorLinkType.M3U8 || o.link.type == ExtractorLinkType.DASH -> "Automática"
            else -> "Sin dato"
        }
    }

    private val corchetes = Regex("""[\[(][^\])]*[\])]""")
    private val idiomas = Regex(
        """\b(latino|lat|castellano|cast?|español|espanol|subtitulad[oa]s?|subs?|vose?|dual|english|ingles|inglés|eng|ing|esp|es|mx)\b""",
        RegexOption.IGNORE_CASE
    )
    private val calidades = Regex("""\b\d{3,4}p\b|\b(hd|fhd|uhd|4k|cam)\b""", RegexOption.IGNORE_CASE)

    /** Del nombre del enlace queda el servidor: se quita el sitio, el idioma y la calidad, que ya van en su columna. */
    fun servidor(o: FichaServerOption): String {
        fun corta(t: String, adentro: Boolean = false) =
            (if (adentro) t.replace(Regex("""[\[\]()]"""), " ") else t.replace(corchetes, " "))
                .replace(o.origin, " ", ignoreCase = true).replace(Regex("""[|·:_/]+"""), " ")
                .replace(idiomas, " ").replace(calidades, " ").replace(Regex("""\s-\s|\s-$|^-\s"""), " ")
                .replace(Regex("""\s+"""), " ").trim(' ', '-', ',', '.')
        // «LAT [Voe]»: fuera del corchete solo está el idioma, y el servidor va adentro.
        val n = corta(o.link.name).ifBlank { corta(o.link.source) }.ifBlank { corta(o.link.name, true) }
            .ifBlank { o.link.source }.ifBlank { "servidor" }
        return n.split(' ').distinctBy { it.lowercase() }.joinToString(" ").replaceFirstChar { it.uppercase() }.take(34)
    }
}
