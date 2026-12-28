package com.lagradost.cloudstream3.ui.result

import java.text.Normalizer
import java.util.Locale

/**
 * Chispa — identidad COMÚN de una obra y de una opción de servidor (encargo §4/§5/§6).
 *
 * Lógica PURA, sin dependencias de Android ni de los modelos de CloudStream, para poder probarla en
 * JVM sin red ni dispositivo. Los adaptadores (ViewModels de Inicio/Buscar/ficha) la llaman con los
 * campos reales (título, año, tipo, proveedor...).
 *
 * Problema que resuelve: hoy cada proveedor arma su propia tarjeta y la ficha resuelve un solo
 * origen. Con una identidad canónica, Inicio y Buscar muestran UNA carátula por obra aunque varios
 * proveedores la tengan, y la ficha junta los servidores de todos esos proveedores.
 */

/**
 * Normaliza un título para compararlo entre proveedores: sin tildes, en minúsculas, y dejando solo
 * letras y números separados por un espacio. Así "El Mago (1949)" y "el mago" quedan iguales.
 * Usa java.text (no android.*), así que corre en pruebas JVM puras.
 */
private val TILDES = Regex("\\p{Mn}+")
private val OTROS_SIGNOS = Regex("[^a-z0-9]+")

fun normalizeWorkTitle(title: String?): String {
    val t = title ?: return ""
    val noAccents = Normalizer.normalize(t, Normalizer.Form.NFD)
        .replace(TILDES, "")
    return noAccents.lowercase(Locale.ROOT)
        .replace(OTROS_SIGNOS, " ")
        .trim()
}

/**
 * Clave canónica de una OBRA = título normalizado + año + clase de tipo.
 * Dos proveedores que tengan la MISMA película la comparten (misma clave). Una película y una serie
 * del mismo nombre y año NO se mezclan (distinta clase de tipo). Sin año fiable se usa 0; eso puede
 * unir dos obras homónimas sin año, riesgo aceptado y menor que partir una misma obra en dos.
 */
fun canonicalWorkKey(title: String?, year: Int?, typeClass: String): String {
    return normalizeWorkTitle(title) + "|" + (year ?: 0) + "|" + typeClass
}

/**
 * Clave de una OPCIÓN de servidor dentro de la ficha. Incluye el ORIGEN (qué proveedor la resolvió)
 * y una firma de audio, para que dos opciones con el mismo servidor, host y calidad pero distinto
 * proveedor o distinto audio NO colisionen (eran el bug de linkIdentityKey que las fundía en una).
 */
fun serverOptionKey(
    origin: String?,
    source: String?,
    name: String?,
    quality: Int,
    type: String?,
    audioSignature: String?,
): String {
    return listOf(
        origin ?: "",
        source ?: "",
        name ?: "",
        quality.toString(),
        type ?: "",
        audioSignature ?: "",
    ).joinToString("|")
}

/**
 * Agrupa una lista preservando el orden de primera aparición (no reordena). Devuelve, por cada clave,
 * los items en el orden en que llegaron. Base de la deduplicación por obra de Inicio y Buscar:
 * una obra compartida por A y B aparece UNA sola vez, en la posición donde se vio primero.
 */
fun <T> dedupStable(items: List<T>, keyOf: (T) -> String?): List<Pair<String, List<T>>> {
    val groups = LinkedHashMap<String, MutableList<T>>()
    for (item in items) {
        val k = keyOf(item) ?: continue
        groups.getOrPut(k) { ArrayList() }.add(item)
    }
    return groups.entries.map { it.key to it.value.toList() }
}
