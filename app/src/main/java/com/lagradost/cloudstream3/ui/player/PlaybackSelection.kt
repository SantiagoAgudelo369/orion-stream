package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import kotlinx.coroutines.CancellationException

/**
 * Chispa — reproducir EXACTAMENTE el servidor que el usuario eligió en la ficha,
 * sin sustituirlo en silencio por otro (encargo, sección 8).
 *
 * La identidad del servidor elegido NO puede ser su url: muchas fuentes firman la url
 * y la regeneran (CDN, expiración de caché a los 20 min), así que la misma opción lógica
 * aparece con otra url al recargar. La identidad estable se compone de
 * proveedor + servidor + calidad + tipo, que no cambian al re-resolver.
 */
fun linkIdentityKey(link: ExtractorLink?): String? {
    link ?: return null
    return listOf(
        link.source,
        link.name,
        link.quality.toString(),
        link.type.name
    ).joinToString("|")
}

/** Qué debe hacer el reproductor al arrancar, dada la elección del usuario. */
sealed interface PlaybackChoice {
    /** Reproduce exactamente el enlace en esta posición de la lista ya ordenada. */
    data class Play(val index: Int) : PlaybackChoice

    /** El servidor elegido aún no aparece y la carga sigue: esperar, nunca arrancar otro. */
    data object Wait : PlaybackChoice

    /** La carga terminó y el servidor elegido no apareció: no sustituir en silencio. */
    data object ChosenMissing : PlaybackChoice

    /** No hay ningún enlace utilizable. */
    data object NoLinks : PlaybackChoice
}

/**
 * Decide qué reproducir. Función pura (sin Android) para poder probarla sin dispositivo.
 *
 * @param keys       clave estable (linkIdentityKey) de cada enlace, en el MISMO orden en que el
 *                   reproductor los ve ya ordenados por calidad/prioridad.
 * @param usable     si cada enlace pasa el filtro de calidad/errores (shouldUseLink).
 * @param selectedKey clave del servidor elegido por el usuario, o null si abrió sin elegir.
 * @param loadingDone si la resolución de enlaces ya terminó.
 */
fun choosePlayback(
    keys: List<String?>,
    usable: List<Boolean>,
    selectedKey: String?,
    loadingDone: Boolean,
): PlaybackChoice {
    if (selectedKey != null) {
        val i = keys.indexOfFirst { it == selectedKey }
        if (i >= 0) return PlaybackChoice.Play(i)
        // El elegido todavía no está. Mientras la carga siga, esperar; NUNCA arrancar otro.
        return if (!loadingDone) PlaybackChoice.Wait else PlaybackChoice.ChosenMissing
    }
    // Sin elección explícita: primer enlace utilizable (comportamiento del botón Reproducir).
    val i = usable.indexOfFirst { it }
    return if (i >= 0) PlaybackChoice.Play(i) else PlaybackChoice.NoLinks
}

/**
 * Códigos largos de la ruta ("7kqzt2vbn4wd"), sin el dominio ni los parámetros. Los servidores
 * entregan un mismo video como lista (m3u8) y como mp4, con el mismo código en las dos direcciones.
 */
private fun uploadCodes(url: String): Set<String> =
    url.substringAfter("://").substringAfter('/', "").substringBefore('?').substringBefore('#')
        .split('/', '.', ',', '_', '-')
        .filterTo(mutableSetOf()) { code ->
            code.length >= 8 && code.any(Char::isDigit) && code.any(Char::isLetter)
        }

/**
 * Qué fuente poner cuando la actual trae imagen pero ningún sonido que se pueda reproducir.
 * Función pura (sin Android) para poder probarla sin dispositivo.
 *
 * Prefiere el mismo video en el mismo servidor, que conserva idioma y versión. Si no lo hay, sigue
 * con la próxima fuente de la lista y da la vuelta al llegar al final.
 *
 * @param urls    dirección de cada enlace, en el MISMO orden en que el reproductor los ve.
 * @param usable  si cada enlace se puede intentar (sin los que fallaron o ya se sabe que son mudos).
 * @param current posición del enlace actual, o -1 si ya no está en la lista.
 * @return posición de la fuente que sigue, o null si no queda ninguna por intentar.
 */
fun chooseSourceWithSound(urls: List<String?>, usable: List<Boolean>, current: Int): Int? {
    val codes = urls.getOrNull(current)?.let(::uploadCodes).orEmpty()
    val options = (urls.indices.drop(current + 1) + urls.indices.take(maxOf(current, 0)))
        .filter { usable[it] }
    return options.firstOrNull { i -> urls[i]?.let(::uploadCodes).orEmpty().any { it in codes } }
        ?: options.firstOrNull()
}

/**
 * Generador que envuelve al generador real y, para el episodio elegido, garantiza que el servidor
 * que el usuario escogió esté presente para reproducirlo EXACTO (emparejado por clave estable):
 *  - delega en el generador base, que re-resuelve TODOS los servidores con urls vigentes, de modo
 *    que si el servidor elegido vuelve a aparecer se usa su versión FRESCA (nunca una url caducada),
 *  - solo si el base no devuelve ese servidor (p. ej. ya no existe) se inyecta el enlace capturado
 *    como respaldo, para no dejar al usuario sin lo que pidió,
 *  - nunca se reproduce otro en su lugar; el diálogo de cambio de servidor conserva todas las
 *    opciones; los demás episodios (anterior/siguiente) se resuelven normal.
 * Mismo molde que [com.lagradost.cloudstream3.actions.temp.PlayMirrorAction].
 */
class SelectedLinkGenerator<T : Any>(
    private val base: VideoGenerator<T>,
    private val selectedEpisodeId: Int?,
    private val forcedLink: ExtractorLink,
    private val forcedSubs: List<SubtitleData>,
    /**
     * true cuando el servidor elegido viene de OTRO proveedor distinto al de la ficha (multi-origen):
     * se reproduce SOLO el enlace ya resuelto, sin delegar en el generador base (que es de otro
     * proveedor y no tiene esta opción), para no re-raspar ni arriesgar una colisión de clave con
     * un enlace del proveedor base. Con false (opción del mismo proveedor de la ficha) se prefiere la
     * versión fresca que re-resuelve el base.
     */
    private val mirrorOnly: Boolean = false,
) : VideoGenerator<T>(base.videos) {
    override val hasCache: Boolean = false

    // true para que el reproductor muestre el botón de saltar carga (paridad con el generador
    // normal): el servidor elegido se puede arrancar en cuanto aparece, sin esperar a todo el scrape.
    override val canSkipLoading: Boolean = true
    override fun getId(index: Int): Int? = base.getId(index)

    val forcedKey: String? = linkIdentityKey(forcedLink)

    override suspend fun generateLinks(
        clearCache: Boolean,
        sourceTypes: Set<ExtractorLinkType>,
        callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
        subtitleCallback: (SubtitleData) -> Unit,
        offset: Int,
        isCasting: Boolean
    ): Boolean {
        val isChosenEpisode = base.getId(offset) == selectedEpisodeId
        if (!isChosenEpisode) {
            return base.generateLinks(
                clearCache, sourceTypes, callback, subtitleCallback, offset, isCasting
            )
        }
        if (mirrorOnly) {
            // Opción de otro proveedor: reproducir SOLO el enlace ya resuelto, sin tocar el base.
            callback(forcedLink to null)
            forcedSubs.forEach(subtitleCallback)
            return true
        }
        // Preferir la versión FRESCA del servidor elegido: el base re-resuelve todos los servidores
        // con urls vigentes. Si el elegido vuelve a aparecer (misma clave estable), se usa ese enlace
        // fresco. Solo si el base no lo trae se inyecta el enlace capturado como respaldo.
        var sawForced = false
        try {
            base.generateLinks(
                clearCache, sourceTypes,
                { pair ->
                    if (linkIdentityKey(pair.first) == forcedKey) sawForced = true
                    callback(pair)
                },
                subtitleCallback, offset, isCasting
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            // Fallo al traer el resto; abajo nos aseguramos de que el elegido esté igualmente.
        }
        if (!sawForced) {
            // El base no devolvió el servidor elegido: usar el enlace ya resuelto como respaldo,
            // para no dejar al usuario sin lo que escogió.
            callback(forcedLink to null)
            forcedSubs.forEach(subtitleCallback)
        }
        return true
    }
}
