package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.ui.result.normalizeWorkTitle
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Lo que la pantalla muestra de una película o serie: nombre en español, logotipo, foto sin letras,
 * reseña y datos. Sale de la ficha pública de TMDB; no guarda nada de lo que la persona ve.
 */
internal data class Obra(
    val tipo: String,                       // movie | tv
    val id: Int,
    val titulo: String,
    val original: String = "",
    val fecha: String = "",                 // aaaa-mm-dd
    val resena: String = "",
    val nota: Double = 0.0,
    val votos: Int = 0,
    val generos: List<String> = emptyList(),
    val afiche: String? = null,
    val fondoBase: String? = null,
    val completa: Boolean = false,
    val minutos: Int = 0,
    val temporadas: Int = 0,
    val servicio: String? = null,
    val logo: String? = null,
    val fondos: List<String> = emptyList(), // fotos sin letras, de más a menos votada
    val foto: String? = null,               // la que deja libre el lado del texto
    val foto2: String? = null,              // otra distinta, para la tarjeta de «Seguir viendo»
    val idioma: String = "",                // idioma original
    val dirige: List<String> = emptyList(), // dirección, o quien creó la serie
    val reparto: List<String> = emptyList(),
    val gente: Boolean = false,             // ya se pidió el reparto
    val guardada: Long = 0L,
    val generoIds: List<Int> = emptyList(), // todos, para saber qué clase de título es
    val forma: String = "",                 // cómo la rotula la guía: Scripted, Miniseries, Reality…
    val episodios: Int = 0,
    val acabada: Boolean = false,           // la serie ya no saca más episodios
    val ultimoDia: String = "",             // cuándo salió su último episodio, y cuál fue
    val ultimoT: Int = 0,
    val ultimoE: Int = 0,
    val estrenoT: String = "",              // cuándo empezó esa temporada
    val sala: String = "",                  // cuándo llegó a cines
    val casa: String = "",                  // desde cuándo se puede ver en casa
    val version: Int = 0,
) {
    /** Un título del Top 10 que la guía no tiene: se muestra su nombre y nada más. */
    val soloNombre: Boolean get() = id < 0
    val clave: String get() = "$tipo-$id"
    val anio: Int? get() = fecha.take(4).toIntOrNull()?.takeIf { it in 1870..2100 }
    val serie: Boolean get() = tipo == "tv"
    val formato: String get() = if (serie) "Serie" else "Película"

    private fun es(id: Int, nombre: String) = id in generoIds || nombre in generos

    /** Qué es, dicho como lo diría una persona. En la guía «tv» también son los noticieros y los concursos. */
    val clase: String get() = when {
        idioma == "ja" && es(16, "animación") -> "Anime"
        serie -> when {
            forma == "Talk Show" || forma == "Reality" -> "Programa"
            forma == "News" -> "Noticias"
            forma == "Documentary" -> "Docuserie"
            es(10767, "entrevistas") || es(10764, "telerrealidad") -> "Programa"
            es(10763, "noticias") -> "Noticias"
            es(99, "documental") -> "Docuserie"
            es(10766, "telenovela") -> "Novela"
            episodios == 1 && acabada -> "Especial"
            forma == "Miniseries" -> "Miniserie"
            else -> "Serie"
        }
        es(99, "documental") -> "Documental"
        generoIds == listOf(10402) -> "Concierto"
        EVENTO.containsMatchIn(titulo) -> "Evento"
        minutos in 1..39 -> "Corto"
        else -> "Película"
    }

    /** Los géneros, sin repetir lo que ya dijo la clase. */
    val temas: List<String> get() = generos.filter { it !in DICHOS && !(it == "animación" && clase == "Anime") }

    /** Está en cartelera y todavía no ha salido para ver en casa. Sin fecha de salida anunciada solo se cree un tiempo. */
    fun enCines(hoy: String = Frases.dia()): Boolean =
        servicio == null && sala.isNotEmpty() && sala <= hoy && (casa.isEmpty() || casa > hoy) &&
            (Frases.diasEntre(sala, hoy) ?: 999) < if (casa.isEmpty()) 75 else 200

    /** Lo que la hace nueva, si lo es: «Salió hace 3 días», «Episodio nuevo ayer», «Todavía en cines». */
    fun novedad(hoy: String = Frases.dia()): String? {
        Renglones.estreno(this)?.let { return it }
        fun nueva(dia: String, plazo: Int) = Frases.diasEntre(dia, hoy)?.let { it in 0..plazo } == true
        return when {
            serie -> when {
                !nueva(ultimoDia, 13) -> null
                ultimoT > 1 && nueva(estrenoT, 13) -> "Temporada $ultimoT nueva"
                ultimoT <= 1 && nueva(fecha, 13) -> "Estreno " + Frases.haceLargo(fecha, hoy)
                else -> "Episodio nuevo " + Frases.haceLargo(ultimoDia, hoy)
            }
            nueva(casa, NUEVA) -> "Salió " + Frases.haceLargo(casa, hoy)
            enCines(hoy) -> "Todavía en cines"
            else -> null
        }
    }

    /** «**Fulana** dirige, con **A** y **B**»; lo que va en negrita lleva true. */
    fun creditos(): List<Pair<String, Boolean>> {
        val l = ArrayList<Pair<String, Boolean>>()
        dirige.firstOrNull()?.let { l += it to true; l += (if (serie) " la creó" else " dirige") to false }
        val con = reparto.take(2)
        if (con.isNotEmpty()) {
            l += (if (l.isEmpty()) "Con " else ", con ") to false
            l += con[0] to true
            if (con.size > 1) { l += " y " to false; l += con[1] to true }
        }
        return l
    }

    fun json(): JSONObject = JSONObject().apply {
        put("tipo", tipo); put("id", id); put("titulo", titulo); put("original", original)
        put("fecha", fecha); put("resena", resena); put("nota", nota); put("votos", votos)
        put("generos", JSONArray(generos)); put("afiche", afiche); put("fondoBase", fondoBase)
        put("completa", completa); put("minutos", minutos); put("temporadas", temporadas)
        put("servicio", servicio); put("logo", logo); put("fondos", JSONArray(fondos))
        put("foto", foto); put("foto2", foto2); put("idioma", idioma); put("dirige", JSONArray(dirige))
        put("reparto", JSONArray(reparto)); put("gente", gente); put("guardada", guardada)
        put("gid", JSONArray(generoIds)); put("forma", forma); put("episodios", episodios); put("acabada", acabada)
        put("ultimoDia", ultimoDia); put("ultimoT", ultimoT); put("ultimoE", ultimoE); put("estrenoT", estrenoT)
        put("sala", sala); put("casa", casa); put("version", version)
    }

    companion object {
        /** Cuántos días se sigue diciendo que una película es nueva en casa. */
        const val NUEVA = 60
        private val DICHOS = setOf("documental", "entrevistas", "telerrealidad", "noticias", "telenovela")
        private val EVENTO = Regex("""^(WWE|AEW|UFC|NXT|TNA)\b""")

        fun de(j: JSONObject): Obra? {
            val id = j.optInt("id")
            val titulo = j.texto("titulo") ?: return null
            if (id == 0) return null
            return Obra(
                tipo = if (j.optString("tipo") == "tv") "tv" else "movie",
                id = id, titulo = titulo, original = j.texto("original").orEmpty(),
                fecha = j.texto("fecha").orEmpty(), resena = j.texto("resena").orEmpty(),
                nota = j.optDouble("nota", 0.0), votos = j.optInt("votos"),
                generos = j.lista("generos"), afiche = j.texto("afiche"), fondoBase = j.texto("fondoBase"),
                completa = j.optBoolean("completa"), minutos = j.optInt("minutos"),
                temporadas = j.optInt("temporadas"), servicio = j.texto("servicio"), logo = j.texto("logo"),
                fondos = j.lista("fondos"), foto = j.texto("foto"), foto2 = j.texto("foto2"),
                idioma = j.texto("idioma").orEmpty(), dirige = j.lista("dirige"), reparto = j.lista("reparto"),
                gente = j.optBoolean("gente"), guardada = j.optLong("guardada"),
                generoIds = j.lista("gid").mapNotNull { it.toIntOrNull() }, forma = j.texto("forma").orEmpty(),
                episodios = j.optInt("episodios"), acabada = j.optBoolean("acabada"),
                ultimoDia = j.texto("ultimoDia").orEmpty(), ultimoT = j.optInt("ultimoT"), ultimoE = j.optInt("ultimoE"),
                estrenoT = j.texto("estrenoT").orEmpty(), sala = j.texto("sala").orEmpty(), casa = j.texto("casa").orEmpty(),
                version = j.optInt("version")
            )
        }
    }
}

/** JSONObject devuelve la palabra "null" en vez de nada: aquí se limpia de una vez. */
internal fun JSONObject.texto(k: String): String? =
    if (isNull(k)) null else optString(k).trim().takeIf { it.isNotEmpty() && it != "null" }

internal fun JSONObject.lista(k: String): List<String> {
    val a = optJSONArray(k) ?: return emptyList()
    return (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { it.isNotBlank() && it != "null" } }
}

internal fun JSONArray?.objetos(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

/** Frases y números como se escriben en español de Colombia. */
internal object Frases {
    val bogota: TimeZone = TimeZone.getTimeZone("America/Bogota")
    private val meses = listOf(
        "enero", "febrero", "marzo", "abril", "mayo", "junio", "julio", "agosto",
        "septiembre", "octubre", "noviembre", "diciembre"
    )

    fun dia(t: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = bogota }.format(Date(t))

    private fun cal(t: Long) = Calendar.getInstance(bogota, Locale.US).apply { timeInMillis = t }

    fun mes(m: Int): String = meses.getOrElse(m - 1) { "" }

    private fun partes(dia: String): List<Int>? =
        dia.takeIf { it.length == 10 }?.split("-")?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 3 }

    /** Días de una fecha a otra (aaaa-mm-dd); null si alguna no sirve. */
    fun diasEntre(desde: String, hasta: String): Int? {
        val a = partes(desde) ?: return null
        val b = partes(hasta) ?: return null
        return Dias.de(b[0], b[1], b[2]) - Dias.de(a[0], a[1], a[2])
    }

    /** «18 dic», para lo que va debajo de una carátula. */
    fun corta(dia: String, hoy: String = dia()): String = when (diasEntre(dia, hoy)) {
        null -> ""
        0 -> "hoy"
        1 -> "ayer"
        else -> partes(dia)?.let { "${it[2]} ${mes(it[1]).take(3)}" }.orEmpty()
    }

    /** «Hoy», «Ayer», «Hace 3 días», «18 dic». */
    fun hace(dia: String, hoy: String = dia()): String {
        val n = diasEntre(dia, hoy) ?: return ""
        return if (n in 2..6) "Hace $n días" else corta(dia, hoy).replaceFirstChar { it.uppercase() }
    }

    /** «Oct 2026». */
    fun mesAnio(dia: String): String =
        partes(dia)?.let { "${mes(it[1]).take(3)} ${it[0]}".trim().replaceFirstChar { c -> c.uppercase() } }.orEmpty()

    /** Lo mismo dentro de una frase: «hace 3 días», «el 18 de diciembre». */
    fun haceLargo(dia: String, hoy: String = dia()): String {
        val n = diasEntre(dia, hoy) ?: return ""
        return if (n in 0..6) hace(dia, hoy).lowercase() else partes(dia)?.let { "el ${it[2]} de ${mes(it[1])}" }.orEmpty()
    }

    /** Dos escrituras del mismo nombre: «Avatar: Aang, El último Maestro Aire» y «Avatar Aang: El último maestro del aire». */
    fun casi(a: String, b: String): Boolean {
        val x = a.split(" ").filter { it.length > 2 }.toSet()
        val y = b.split(" ").filter { it.length > 2 }.toSet()
        return min(x.size, y.size) >= 3 && x.intersect(y).size >= max(x.size, y.size) * .75
    }

    /** «24 de octubre de 2025». */
    fun larga(dia: String): String? = partes(dia)?.let { "${it[2]} de ${mes(it[1])} de ${it[0]}" }

    /** «1.240». */
    fun miles(n: Int): String = String.format(Locale.US, "%,d", n).replace(',', '.')

    fun fecha(t: Long): String = cal(t).let { "${it.get(Calendar.DAY_OF_MONTH)} de ${meses[it.get(Calendar.MONTH)]}" }

    /** «del 14 al 20 de diciembre» o «del 28 de diciembre al 3 de enero». */
    fun semana(desde: Long, hasta: Long): String {
        val a = cal(desde)
        val b = cal(hasta)
        return if (a.get(Calendar.MONTH) == b.get(Calendar.MONTH))
            "del ${a.get(Calendar.DAY_OF_MONTH)} al ${fecha(hasta)}"
        else "del ${fecha(desde)} al ${fecha(hasta)}"
    }

    fun duracion(minutos: Int): String = when {
        minutos < 60 -> "$minutos min"
        minutos % 60 == 0 -> "${minutos / 60} h"
        else -> "${minutos / 60} h ${minutos % 60} min"
    }

    /** «1:02:05» o «56:48». */
    fun reloj(ms: Long): String {
        val s = max(0L, ms / 1000)
        val h = s / 3600
        val m = s % 3600 / 60
        val x = s % 60
        return if (h > 0) "%d:%02d:%02d".format(Locale.US, h, m, x) else "%d:%02d".format(Locale.US, m, x)
    }

    fun nota(n: Double): String {
        val d = (n * 10).roundToInt()
        return "${d / 10},${d % 10}"
    }

    private val nombres = mapOf(
        28 to "acción", 12 to "aventura", 16 to "animación", 35 to "comedia", 80 to "crimen",
        99 to "documental", 18 to "drama", 10751 to "familia", 14 to "fantasía", 36 to "historia",
        27 to "terror", 10402 to "música", 9648 to "misterio", 10749 to "romance", 878 to "ciencia ficción",
        10770 to "película de TV", 53 to "suspenso", 10752 to "guerra", 37 to "vaqueros",
        10759 to "acción|aventura", 10762 to "infantil", 10763 to "noticias", 10764 to "telerrealidad",
        10765 to "ciencia ficción|fantasía", 10766 to "telenovela", 10767 to "entrevistas",
        10768 to "guerra|política"
    )

    fun generos(ids: List<Int>): List<String> =
        ids.mapNotNull { nombres[it] }.take(2).flatMap { it.split("|") }.distinct().take(3)

    /** «Acción y comedia», «Drama e historia», «Acción, aventura y drama». */
    fun junta(g: List<String>): String {
        if (g.isEmpty()) return ""
        val ultimo = g.last()
        val y = if (ultimo.startsWith("i") || (ultimo.startsWith("hi") && !ultimo.startsWith("hie"))) " e " else " y "
        val s = if (g.size == 1) ultimo else g.dropLast(1).joinToString(", ") + y + ultimo
        return s.replaceFirstChar { it.uppercase() }
    }

    fun temporadas(n: Int) = if (n == 1) "1 temporada" else "$n temporadas"

    private val prefijo = Regex("""^\s*(?:ver|mirar|descargar|watch)\s+(?:la\s+)?(?:pel[ií]cula\s+|serie\s+)?""", RegexOption.IGNORE_CASE)
    private val colaSitio = Regex(
        """[\s\-–|:,.]*\b(?:online|on line|en l[ií]nea|gratis|completa|full\s*hd|hd|4k|1080p|720p|latino|castellano|subtitulad[oa]|espa[ñn]ol(?:\s+latino)?|sub espa[ñn]ol|repelis\w*|pelisplus\w*|cuevana\w*|gnula\w*)\s*$""",
        RegexOption.IGNORE_CASE
    )
    private val anioEntre = Regex("""[(\[]\s*((?:18|19|20)\d{2})\s*[)\]]""")
    private val corchetes = Regex("""\[[^\]]*]""")

    /** Nombre limpio de un sitio («Ver Avatar (2009) online» queda «Avatar», 2009). */
    fun limpia(crudo: String): Pair<List<String>, Int?> {
        val anio = anioEntre.findAll(crudo).lastOrNull()?.groupValues?.get(1)?.toIntOrNull()
        val sinAnio = crudo.replace(anioEntre, " ").replace(corchetes, " ")
        var t = sinAnio.replace(Regex("\\s+"), " ").trim()
        var corto = false
        while (true) {
            val n = t.replace(colaSitio, "").trim()
            if (n == t || n.isEmpty()) break
            t = n
            corto = true
        }
        if (corto || anio != null) t.replace(prefijo, "").trim().takeIf { it.length > 1 }?.let { t = it }
        val partes = t.split(" · ").map { it.trim(' ', '-', '–', '|', ':') }.filter { it.isNotEmpty() }
        return (partes.ifEmpty { listOf(crudo.trim()) }) to anio
    }

    fun normal(s: String?): String = normalizeWorkTitle(s)
}

/** Medidas que comparten las pantallas. */
internal object Medida {
    /** Cada logotipo ocupa un área parecida, así uno ancho y uno cuadrado pesan igual. */
    fun logo(ancho: Int, alto: Int, area: Float = 78000f, maxAncho: Float = 620f, maxAlto: Float = 212f): FloatArray {
        val p = ancho.toFloat() / max(1, alto)
        val h = sqrt(area / p)
        val w = h * p
        val f = min(1f, min(maxAncho / w, maxAlto / h))
        return floatArrayOf(floor(w * f + .5f), floor(h * f + .5f))
    }

    /**
     * Qué tan libre deja una foto el lado del texto. Recibe 160 x 90 en ARGB: detalle y piel a la derecha
     * suman; detalle, piel y brillo a la izquierda restan. Se probó con los 59 títulos de la maqueta.
     */
    fun libre(px: IntArray, w: Int = 160, h: Int = 90): Pair<Double, Double> {
        val y = DoubleArray(w * h)
        val piel = BooleanArray(w * h)
        var luz = 0.0
        for (i in px.indices) {
            val r = (px[i] shr 16) and 255
            val g = (px[i] shr 8) and 255
            val b = px[i] and 255
            val l = .299 * r + .587 * g + .114 * b
            y[i] = l
            luz += l
            val cb = 128 - .168736 * r - .331264 * g + .5 * b
            val cr = 128 + .5 * r - .418688 * g - .081312 * b
            piel[i] = cr > 136 && cr < 176 && cb > 82 && cb < 128 && l > 50
        }
        fun peso(f: Int, c: Int): Double {
            val i = f * w + c
            var d = 0.0
            if (c > 0) d += kotlin.math.abs(y[i] - y[i - 1])
            if (f > 0) d += kotlin.math.abs(y[i] - y[i - w])
            return d / 14 + if (piel[i]) 1.1 else 0.0
        }
        fun media(f0: Int, f1: Int, c0: Int, c1: Int): Double {
            var s = 0.0
            for (f in f0 until f1) for (c in c0 until c1) s += peso(f, c)
            return s / ((f1 - f0) * (c1 - c0))
        }
        var brillo = 0.0
        for (f in 8 until 58) for (c in 0 until 74) brillo += y[f * w + c]
        brillo /= (50 * 74 * 255.0)
        val nota = media(4, 62, 80, 154) - media(8, 58, 0, 74) - media(8, 58, 40, 74) * .6 - brillo * .45
        return nota to luz / (px.size * 255.0)
    }
}
