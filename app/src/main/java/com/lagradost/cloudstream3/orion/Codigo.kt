package com.lagradost.cloudstream3.orion

import android.app.Activity
import android.content.Context
import androidx.core.content.edit
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.settings.extensions.RepositoryData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Los sitios de un televisor, empacados para llevárselos a otro. */
internal class Maleta(val cajas: List<Caja>) {
    /** Una colección de sitios: de dónde se baja y cuáles tiene puestos este televisor. */
    class Caja(val nombre: String, val url: String, val sitios: List<String>)

    val cuantos get() = cajas.sumOf { it.sitios.size }

    /** Una dirección que lleva la lista adentro. Abierta en un navegador muestra la página de la app. */
    fun enlace(): String {
        val l = JSONArray()
        cajas.forEach { l.put(JSONObject().put("n", it.nombre).put("u", it.url).put("s", JSONArray(it.sitios))) }
        return CASA + l.toString().encodeUtf8().base64Url().trimEnd('=')
    }

    companion object {
        const val CASA = "https://github.com/SantiagoAgudelo369/orion-stream?sitios="

        /** null si esa dirección no la hizo Orión Stream. */
        fun de(enlace: String): Maleta? = try {
            val t = enlace.takeIf { it.startsWith(CASA) }?.removePrefix(CASA)?.decodeBase64()?.utf8()
            val l = JSONArray(t ?: "[]")
            val cajas = (0 until l.length()).map { l.getJSONObject(it) }.map { c ->
                val s = c.optJSONArray("s")
                Caja(c.optString("n").ifBlank { "Sitios" }, c.getString("u"), (0 until (s?.length() ?: 0)).map { s!!.getString(it) })
            }.filter { it.url.startsWith("https://") }
            Maleta(cajas).takeIf { cajas.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Seis números que llevan los sitios de un televisor a otro, esté en la casa que esté.
 *
 * La lista viaja dentro de una dirección corta pública (is.gd/orion482913): ahí solo van los nombres de los sitios y de
 * dónde se bajan. Nada de lo que se ha visto ni de quién lo vio.
 */
internal object Codigo {
    const val LARGO = 6
    private const val CORTO = "https://is.gd"
    private const val NOMBRE = "orion"

    sealed interface Respuesta {
        class Hay(val maleta: Maleta) : Respuesta
        data object NoExiste : Respuesta
        data object SinInternet : Respuesta
    }

    private val cliente by lazy { OkHttpClient.Builder().callTimeout(25, TimeUnit.SECONDS).build() }

    fun sinSitios() = PluginManager.getPluginsOnline().isEmpty() && PluginManager.getPluginsLocal().isEmpty()

    fun deEste(c: Context): Maleta {
        val puestos = PluginManager.getPluginsOnline()
        return Maleta(RepositoryManager.getRepositories().map { r ->
            Maleta.Caja(r.name, r.url, puestos.filter { p ->
                PluginManager.getPluginPath(c, p.internalName, r.url).let { File(it.parentFile!!.name, it.name) } ==
                    File(p.filePath).let { File(it.parentFile!!.name, it.name) }
            }.map { it.internalName }.sorted())
        }.filter { it.sitios.isNotEmpty() })
    }

    /** El código de este televisor. Mientras los sitios no cambien es siempre el mismo. null = no hubo cómo hacerlo. */
    suspend fun mio(c: Context, m: Maleta): String? = withContext(Dispatchers.IO) {
        val enlace = m.enlace()
        val n = c.getSharedPreferences("orion_codigo", Context.MODE_PRIVATE)
        if (n.getString("enlace", null) == enlace) n.getString("codigo", null)?.let { return@withContext it }
        try {
            repeat(6) {
                val codigo = Random.nextInt(100_000, 1_000_000).toString()
                val j = pide("create.php?format=json&shorturl=$NOMBRE$codigo&url=" + URLEncoder.encode(enlace, "UTF-8"))
                when {
                    j.has("shorturl") -> {
                        n.edit { putString("enlace", enlace).putString("codigo", codigo) }
                        return@withContext codigo
                    }
                    // Ese número ya lo tiene otro televisor: se prueba con el siguiente.
                    j.optInt("errorcode") == 2 -> delay(1_200)
                    else -> throw IOException(j.optString("errormessage"))
                }
            }
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            null
        }
    }

    suspend fun abre(codigo: String): Respuesta = withContext(Dispatchers.IO) {
        for (vez in 1..3) {
            try {
                val j = pide("forward.php?format=json&shorturl=$NOMBRE$codigo")
                Maleta.de(j.optString("url"))?.let { return@withContext Respuesta.Hay(it) }
                if (j.has("url") || j.optInt("errorcode") in 1..2) return@withContext Respuesta.NoExiste
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
            }
            delay(1_500L * vez)
        }
        Respuesta.SinInternet
    }

    class Quedo(val puestos: Int, val faltan: Int)

    /** Pone los sitios de [m] en este televisor. Lo que no baje a la primera se intenta otras dos veces. */
    suspend fun trae(a: Activity, m: Maleta, avance: (van: Int, de: Int) -> Unit): Quedo = withContext(Dispatchers.IO) {
        var sinLista = 0
        val todos = m.cajas.flatMap { caja ->
            val r = RepositoryData(caja.nombre, caja.url)
            var l = RepositoryManager.getRepoPlugins(r).orEmpty()
            if (l.isEmpty()) {
                delay(2_000)
                l = RepositoryManager.getRepoPlugins(r).orEmpty()
            }
            if (l.isEmpty()) sinLista += maxOf(1, caja.sitios.size) else RepositoryManager.addRepository(r)
            l.map { it.plugin }.filter { (caja.sitios.isEmpty() || it.internalName in caja.sitios) && !pideCuenta(it.description) }
                .map { r to it }
        }
        val van = AtomicInteger()
        var faltan = todos
        avance(0, todos.size)
        for (vez in 1..3) {
            faltan = faltan.amap { (r, s) ->
                // Uno que baja y no carga ya está puesto: volver a bajarlo no lo arregla.
                val quedo = PluginManager.downloadPlugin(a, s.url, s.fileHash, s.internalName, r.url, s.status != PROVIDER_STATUS_DOWN) ||
                    PluginManager.getPluginPath(a, s.internalName, r.url).exists()
                if (quedo) avance(van.incrementAndGet(), todos.size)
                (r to s).takeIf { !quedo }
            }.filterNotNull()
            if (faltan.isEmpty()) break
            delay(1_500L * vez)
        }
        Quedo(todos.size - faltan.size, faltan.size + sinLista)
    }

    /**
     * Un sitio que pide usuario y clave no muestra nada sin ellos, y se atraviesa con un cuadro que no se quita con Atrás.
     * Quien tenga cuenta lo agrega a mano.
     */
    fun pideCuenta(descripcion: String?) = descripcion != null && CUENTA.containsMatchIn(descripcion)

    private val CUENTA = Regex("""(necesita|requiere|pide|requires?|needs?)\s+(una\s+|an\s+)?(cuenta|account|login|registro)""", RegexOption.IGNORE_CASE)

    private fun pide(que: String): JSONObject =
        cliente.newCall(Request.Builder().url("$CORTO/$que").build()).execute().use { JSONObject(it.body.string()) }
}
