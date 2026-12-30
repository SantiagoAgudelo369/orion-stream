package com.lagradost.cloudstream3.orion

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.content.pm.PackageInfoCompat
import androidx.preference.PreferenceManager
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.services.DownloadQueueService
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Una versión publicada, como la anuncia GitHub. */
internal class Version(
    val codigo: Int,
    val nombre: String,
    val enlace: String,
    val peso: Long,
    val suma: String,
    /** Qué cambia, en una frase. */
    val trae: String,
    /** El Android más viejo en el que instala. */
    val androide: Int,
) {
    companion object {
        /** null si falta algo o si el instalador viene de otra parte: con un anuncio a medias no se baja nada. */
        fun lee(texto: String, anuncio: String = BuildConfig.NOVEDADES): Version? = try {
            val j = JSONObject(texto)
            Version(
                j.getInt("codigo"), j.getString("version").trim(), j.getString("instalador"), j.getLong("peso"),
                j.getString("sha256").lowercase(), j.optString("trae").trim(), j.optInt("android", 23)
            ).takeIf {
                it.codigo > 0 && it.nombre.isNotEmpty() && it.suma.length == 64 && it.peso in 1_000_000L..600_000_000L &&
                    it.enlace.startsWith(anuncio.substringBefore("/releases/") + "/releases/download/")
            }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Mantiene la app al día con lo que se publica en GitHub, esté en la casa que esté.
 *
 * La versión nueva se baja callada, nunca mientras hay una película en la pantalla, y se ofrece la próxima vez que se
 * abre la app. Desde Android 12 no hay que ofrecerla: entra sola cuando la app se cierra.
 */
internal object Actualizacion {
    /** En qué va la búsqueda. */
    sealed interface Va {
        data object Quieta : Va
        data object Pregunta : Va
        data class Baja(val v: Version, val van: Long) : Va
        data object Revisa : Va
    }

    /** Cómo terminó. */
    sealed interface Fin {
        data object AlDia : Fin
        class Lista(val v: Version) : Fin

        /** Empezó una película: sigue donde iba en otro momento. */
        data object Luego : Fin
        data object SinInternet : Fin
        data object Danada : Fin
        class NoCabe(val v: Version, val faltan: Long) : Fin
    }

    private val estado = MutableStateFlow<Va>(Va.Quieta)
    val va: StateFlow<Va> = estado
    private val turno = Mutex()
    private val ambito = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var hoja: Dialog? = null

    /** La app está en la pantalla: cualquiera de sus pantallas, también la de perfiles y la que abre un video de afuera. */
    @Volatile
    var aLaVista = false
        private set
    private var pantallas = 0

    /** Reproductores abiertos. Al pasar de episodio el nuevo puede nacer antes de que se vaya el viejo. */
    @Volatile
    private var reproductores = 0

    /** Hay una película puesta, andando o en pausa: el internet es para ella. */
    private val viendo get() = reproductores > 0

    fun ponePelicula() {
        reproductores++
    }

    fun quitaPelicula() {
        reproductores = maxOf(0, reproductores - 1)
    }

    /** Se llama una vez, cuando nace la app. */
    fun mira(app: Application) = app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(a: Activity) {
            pantallas++
            aLaVista = true
        }

        override fun onActivityStopped(a: Activity) {
            pantallas = maxOf(0, pantallas - 1)
            if (pantallas == 0 && !a.isChangingConfigurations) alIrse(a.applicationContext)
        }

        override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
        override fun onActivityResumed(a: Activity) = Unit
        override fun onActivityPaused(a: Activity) = Unit
        override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
        override fun onActivityDestroyed(a: Activity) = Unit
    })

    // Aparte del de los sitios: revisa el candado de la conexión y no guarda copia del instalador en el televisor.
    private val cliente by lazy {
        OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(40, TimeUnit.SECONDS).build()
    }

    private fun notas(c: Context) = c.getSharedPreferences("orion_version", Context.MODE_PRIVATE)
    private fun ahora() = System.currentTimeMillis()

    /** Un reloj mal puesto no puede dejar la espera para dentro de diez años. */
    private fun faltaPara(cuando: Long, maximo: Long) = cuando - ahora() in 1..maximo

    // Android 6 solo instala desde una carpeta que otras apps puedan leer.
    private fun carpeta(c: Context) =
        File(if (Build.VERSION.SDK_INT < 24) c.externalCacheDir ?: c.cacheDir else c.filesDir, "version").apply { mkdirs() }

    private fun archivo(c: Context, v: Version) = File(carpeta(c), "orion-stream-${v.codigo}.apk")

    /** Quien apaga «Mostrar actualizaciones» en Ajustes no recibe ninguna; con el botón la busca cuando quiera. */
    fun activa(c: Context) =
        PreferenceManager.getDefaultSharedPreferences(c).getBoolean(c.getString(R.string.auto_update_key), true)

    /** La que ya se bajó, se revisó y espera a que la instalen. */
    private fun lista(c: Context): Version? = notas(c).getString(LISTA, null)?.let { Version.lee(it) }
        ?.takeIf { it.codigo > BuildConfig.VERSION_CODE && archivo(c, it).length() == it.peso }

    // ── Buscar y bajar ─────────────────────────────────────────────────────────────────────────

    suspend fun busca(contexto: Context): Fin = turno.withLock {
        withContext(Dispatchers.IO) {
            try {
                buscaYa(contexto.applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logError(e)
                Fin.SinInternet
            } finally {
                estado.value = Va.Quieta
            }
        }
    }

    private suspend fun buscaYa(c: Context): Fin {
        estado.value = Va.Pregunta
        val texto = cliente.newCall(Request.Builder().url(BuildConfig.NOVEDADES).build()).execute().use {
            if (!it.isSuccessful) throw IOException("Preguntando por la versión: ${it.code}")
            it.body.string()
        }
        notas(c).edit { putLong(MIRO, ahora()) }
        val v = Version.lee(texto)
        if (v == null || v.codigo <= BuildConfig.VERSION_CODE || v.androide > Build.VERSION.SDK_INT) {
            deja(c, null)
            return Fin.AlDia
        }
        val f = archivo(c, v)
        lista(c)?.takeIf { it.codigo == v.codigo }?.let {
            if (!aLaVista) calladita(c)
            return Fin.Lista(it)
        }
        // Ya llegó dos veces y no sirvió: hasta que anuncien otra no se vuelve a gastar el internet de esa casa.
        if (notas(c).getString(MALA, null) == v.suma && notas(c).getInt(VECES, 0) >= 2) return Fin.Danada
        val parte = File(f.path + ".parte")
        deja(c, parte)
        // Cabe el instalador, lo que Android ocupa al ponerlo y lo que Android nunca deja llenar (5 %, hasta 500 MB).
        val faltan = v.peso * 3 - parte.length() - cabe(c, parte.parentFile!!)
        if (faltan > 0) {
            notas(c).edit { putLong(FALTAN, faltan) }
            return Fin.NoCabe(v, faltan)
        }
        if (!baja(v, parte)) return Fin.Luego
        estado.value = Va.Revisa
        if (suma(parte) != v.suma || !esMia(c, parte, v) || !parte.renameTo(f)) {
            parte.delete()
            notas(c).edit {
                putInt(VECES, if (notas(c).getString(MALA, null) == v.suma) notas(c).getInt(VECES, 0) + 1 else 1)
                putString(MALA, v.suma)
            }
            return Fin.Danada
        }
        notas(c).edit {
            putString(LISTA, texto)
            putLong(DESDE, ahora())
            remove(DESPUES)
            remove(FALTAN)
        }
        // Se terminó de bajar con la app cerrada: de una vez.
        if (!aLaVista) calladita(c)
        return Fin.Lista(v)
    }

    /** Lo que Android deja usar: lo libre y los temporales que él mismo borra, menos lo que guarda para no ahogarse. */
    private fun cabe(c: Context, casa: File): Long {
        if (Build.VERSION.SDK_INT >= 26) try {
            val s = c.getSystemService(StorageManager::class.java)
            return s.getAllocatableBytes(s.getUuidForPath(casa))
        } catch (e: Exception) {
            logError(e)
        }
        return casa.usableSpace - minOf(casa.totalSpace / 20, 500_000_000L)
    }

    /** Baja lo que falte y lo pega a lo que ya había. false = se detuvo porque empezó una película. */
    private suspend fun baja(v: Version, parte: File): Boolean {
        var fallas = 0
        if (parte.length() > v.peso) parte.delete()
        while (parte.length() < v.peso) {
            if (viendo && aLaVista) return false
            val habia = parte.length()
            try {
                val pide = Request.Builder().url(v.enlace).header("Accept-Encoding", "identity")
                if (habia > 0) pide.header("Range", "bytes=$habia-")
                cliente.newCall(pide.build()).execute().use { r ->
                    // Lo que hay no es un pedazo de este archivo: se empieza de cero.
                    if (r.code == 416) parte.delete()
                    if (!r.isSuccessful) throw IOException("Bajando la versión: ${r.code}")
                    val sigue = r.code == 206
                    var van = if (sigue) habia else 0L
                    FileOutputStream(parte, sigue).use { s ->
                        val e = r.body.byteStream()
                        val b = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (viendo && aLaVista) return false
                            val n = e.read(b)
                            if (n < 0) break
                            van += n
                            if (van > v.peso) throw IOException("Pesa más de lo anunciado")
                            s.write(b, 0, n)
                            estado.value = Va.Baja(v, van)
                        }
                    }
                }
                if (parte.length() > habia) fallas = 0 else throw IOException("No llegó nada")
            } catch (e: IOException) {
                // Lo que ya bajó se queda guardado: con un internet que se cae a cada rato también termina llegando.
                if (++fallas > 4) throw e
                delay(2_500L * fallas)
            }
        }
        return true
    }

    private fun suma(f: File): String {
        val m = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { e ->
            val b = ByteArray(256 * 1024)
            while (true) {
                val n = e.read(b)
                if (n < 0) break
                m.update(b, 0, n)
            }
        }
        return m.digest().joinToString("") { "%02x".format(it) }
    }

    /** La misma app, más nueva y firmada con la misma llave. Si no, Android la rechaza con un error que nadie entiende. */
    @Suppress("DEPRECATION")
    private fun esMia(c: Context, f: File, v: Version): Boolean {
        fun firma(p: PackageInfo) = p.signatures?.map { it.toCharsString() }?.toSet()
        val nueva = c.packageManager.getPackageArchiveInfo(f.path, PackageManager.GET_SIGNATURES) ?: return false
        val esta = c.packageManager.getPackageInfo(c.packageName, PackageManager.GET_SIGNATURES)
        return nueva.packageName == c.packageName && PackageInfoCompat.getLongVersionCode(nueva) == v.codigo.toLong() &&
            (firma(nueva).isNullOrEmpty() || firma(nueva) == firma(esta))
    }

    /** Borra los instaladores que ya no sirven; [menos] es el que se está bajando. */
    private fun deja(c: Context, menos: File?) {
        carpeta(c).listFiles()?.forEach { if (it != menos) it.delete() }
        notas(c).edit {
            remove(LISTA)
            remove(DESDE)
            remove(FALTAN)
        }
    }

    // ── Cuándo ─────────────────────────────────────────────────────────────────────────────────

    /** Queda a la vista. [enInicio] dice si está en Inicio: encima de una ficha o de una película no se pregunta nada. */
    fun alAbrir(a: Activity, enInicio: () -> Boolean) {
        if (!isLayout(TV)) return
        ambito.launch {
            val v = withContext(Dispatchers.IO) {
                WorkManager.getInstance(a).cancelUniqueWork(CALLADA)
                val l = lista(a)
                // Ya se instaló: el archivo sobra.
                if (l == null && notas(a).contains(LISTA)) deja(a, null)
                if (activa(a)) programa(a)
                l
            }
            val n = notas(a)
            if (v != null && faltaPara(n.getLong(PERMISO, 0L), DIEZ_MINUTOS)) {
                n.edit { remove(PERMISO) }
                if (puede(a)) return@launch instala(a, v)
            }
            if (!activa(a) || faltaPara(n.getLong(DESPUES, 0L), TRES_DIAS)) return@launch
            // La pantalla alcanza a salir y quien ya venía moviéndose sigue en lo suyo.
            delay(900)
            if (!aLaVista || !enInicio() || a.isFinishing || a.isDestroyed || hoja?.isShowing == true) return@launch
            when {
                v == null -> n.getLong(FALTAN, 0L).takeIf { it > 0 }?.let { noCabe(a, it) }
                !entraSola(a, v) -> ofrece(a, v)
            }
        }
    }

    private fun alIrse(c: Context) {
        aLaVista = false
        if (Build.VERSION.SDK_INT >= 31 && isLayout(TV) && activa(c)) ambito.launch(Dispatchers.IO) { calladita(c) }
    }

    /** «Salir» apaga la app de una vez, sin despedirse: lo que haya que dejar programado se deja antes. */
    fun alSalir(a: Activity) {
        aLaVista = false
        reproductores = 0
        if (Build.VERSION.SDK_INT >= 31 && activa(a)) runCatching {
            calladita(a.applicationContext)?.result?.get(2, TimeUnit.SECONDS)
        }
    }

    private fun programa(c: Context) {
        val w = WorkManager.getInstance(c)
        val red = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        w.enqueueUniquePeriodicWork(
            CADA_TANTO, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<BuscaVersion>(12, TimeUnit.HOURS).setConstraints(red).setInitialDelay(6, TimeUnit.HOURS).build()
        )
        val hace = ahora() - notas(c).getLong(MIRO, 0L)
        val aMedias = carpeta(c).list().orEmpty().any { it.endsWith(".parte") }
        if (estado.value != Va.Quieta || (hace in 0..SEIS_HORAS && !aMedias)) return
        w.enqueueUniqueWork(
            AHORA, ExistingWorkPolicy.REPLACE,
            // La app abre primero: en un televisor lento los primeros segundos son para ella.
            OneTimeWorkRequestBuilder<BuscaVersion>().setConstraints(red).setInitialDelay(20, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.MINUTES).build()
        )
    }

    // ── Sola, desde Android 12 ─────────────────────────────────────────────────────────────────

    /** Se le dan dos días para entrar sola; si este televisor no la deja, se ofrece como en los demás. */
    private fun entraSola(c: Context, v: Version) = Build.VERSION.SDK_INT >= 31 && puede(c) &&
        notas(c).getInt(NO_SOLA, 0) != v.codigo && ahora() - notas(c).getLong(DESDE, 0L) in 0..DOS_DIAS

    private fun calladita(c: Context): Operation? {
        val v = lista(c) ?: return null
        if (!entraSola(c, v)) return null
        // Con una película en pausa el protector de pantalla también cuenta como salir: se espera a que de verdad la dejen.
        val espera = if (viendo) maxOf(BuildConfig.ESPERA_SOLA, TRES_HORAS) else BuildConfig.ESPERA_SOLA
        return WorkManager.getInstance(c).enqueueUniqueWork(
            CALLADA, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<InstalaSola>().setInitialDelay(espera, TimeUnit.SECONDS)
                .setInputData(workDataOf(InstalaSola.TOCA to ahora() + espera * 1000)).build()
        )
    }

    /** false = hay algo bajándose y toca esperar. */
    fun instalaSola(c: Context): Boolean {
        val v = lista(c) ?: return true
        if (aLaVista || Build.VERSION.SDK_INT < 31) return true
        if (DownloadQueueService.isRunning || VideoDownloadManager.currentDownloads.value.isNotEmpty()) return false
        val i = c.packageManager.packageInstaller
        i.mySessions.forEach { s -> runCatching { i.abandonSession(s.sessionId) } }
        val como = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(c.packageName)
            setSize(v.peso)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = i.createSession(como)
        try {
            i.openSession(id).use { s ->
                s.openWrite("orion", 0, v.peso).use { sale ->
                    archivo(c, v).inputStream().use { it.copyTo(sale, 256 * 1024) }
                    s.fsync(sale)
                }
                if (aLaVista) {
                    i.abandonSession(id)
                    return true
                }
                val responde = Intent(c, ContestaInstalador::class.java).setPackage(c.packageName)
                s.commit(
                    PendingIntent.getBroadcast(c, id, responde, PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT).intentSender
                )
            }
        } catch (e: Exception) {
            logError(e)
            runCatching { i.abandonSession(id) }
            noSola(c)
        }
        return true
    }

    /** Ya quedó puesta: el instalador sobra. */
    fun quedo(c: Context) = deja(c, null)

    /** Este televisor pide permiso para esta versión: se le ofrece a la persona. */
    fun noSola(c: Context) {
        lista(c)?.let { v -> notas(c).edit { putInt(NO_SOLA, v.codigo) } }
    }

    // ── Ofrecerla ──────────────────────────────────────────────────────────────────────────────

    private fun puede(c: Context) = Build.VERSION.SDK_INT < 26 || c.packageManager.canRequestPackageInstalls()

    private fun manana(c: Context) = notas(c).edit { putLong(DESPUES, ahora() + VEINTE_HORAS) }

    private fun ofrece(a: Activity, v: Version) {
        manana(a)
        hoja = Hoja(
            a, "Hay una versión nueva", listOf(
                Hoja.Opcion("Instalarla", "1 minuto") { if (puede(a)) instala(a, v) else pidePermiso(a) },
                Hoja.Opcion("Mañana") {}
            ), nota = listOf(
                // El instalador de Android sale con «Cancelar» escogido: hay que decir para dónde moverse.
                v.trae, "Tu televisor va a preguntar: pasa a Instalar o Actualizar y dale OK. No se borra nada de lo tuyo."
            ).filter { it.isNotEmpty() }.joinToString(" ")
        ).muestra()
    }

    private fun pidePermiso(a: Activity) {
        hoja = Hoja(
            a, "Falta un permiso, solo esta vez", listOf(
                Hoja.Opcion("Abrir esa pantalla") {
                    notas(a).edit { putLong(PERMISO, ahora() + DIEZ_MINUTOS) }
                    try {
                        a.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + a.packageName)))
                    } catch (_: Exception) {
                        // Sin esa pantalla, el instalador de Android lo pregunta él mismo.
                        lista(a)?.let { instala(a, it) }
                    }
                },
                Hoja.Opcion("Mañana") {}
            ), nota = "En la pantalla que sigue busca Orión Stream, préndela con OK y vuelve con Atrás. Desde ahí sigue sola."
        ).muestra()
    }

    private fun instala(a: Activity, v: Version) {
        val f = archivo(a, v)
        val u = if (Build.VERSION.SDK_INT < 24) Uri.fromFile(f) else FileProvider.getUriForFile(a, a.packageName + ".provider", f)
        try {
            a.startActivity(
                Intent(Intent.ACTION_VIEW).setDataAndType(u, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            logError(e)
            Hoja(a, "Este televisor no abrió el instalador", listOf(Hoja.Opcion("Entendido") {}), nota = PAGINA).muestra()
        }
    }

    private fun noCabe(a: Activity, faltan: Long) {
        notas(a).edit { putLong(DESPUES, ahora() + TRES_DIAS) }
        hoja = Hoja(
            a, "Hay una versión nueva y no cabe", listOf(Hoja.Opcion("Entendido") {}),
            nota = "Faltan ${megas(faltan)}. Borra películas descargadas o alguna app que ya no uses, y se instala después."
        ).muestra()
    }

    /** Desde Ajustes: dice en qué va y termina ofreciéndola. */
    fun pregunta(a: Activity) {
        if (!isLayout(TV)) {
            runCatching { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PAGINA))) }
            return
        }
        val d = Avanza(a)
        d.show()
        ambito.launch {
            val mira = launch { va.collect { d.pon(it) } }
            val f = busca(a)
            mira.cancel()
            // Quien la cerró con Atrás sigue en lo suyo; la versión queda lista para la próxima vez.
            if (a.isFinishing || a.isDestroyed || !d.isShowing) return@launch
            d.dismiss()
            fun di(t: String, nota: String) {
                hoja = Hoja(a, t, listOf(Hoja.Opcion("Entendido") {}), nota = nota).muestra()
            }
            when (f) {
                is Fin.Lista -> ofrece(a, f.v)
                is Fin.NoCabe -> noCabe(a, f.faltan)
                Fin.AlDia -> di("Ya tienes la última", "Orión Stream, versión ${BuildConfig.ENTREGA}.")
                Fin.Luego -> di("Quedó a medias", "Sigue bajando sola cuando no haya una película andando.")
                Fin.Danada -> di("Llegó dañada", "Se borró. Búscala otra vez en un momento.")
                Fin.SinInternet -> {
                    val van = withContext(Dispatchers.IO) { carpeta(a).listFiles().orEmpty().firstOrNull { it.name.endsWith(".parte") }?.length() }
                    if (van == null) di("No se pudo preguntar", "Revisa el internet del televisor e intenta otra vez.")
                    else {
                        programa(a)
                        di("Se cayó el internet", "Van ${megas(van)}. Cuando vuelva sigue sola desde ahí.")
                    }
                }
            }
        }
    }

    fun megas(b: Long) = "${(b + 999_999) / 1_000_000} MB"

    private const val PAGINA = "https://github.com/SantiagoAgudelo369/orion-stream/releases/latest"
    private const val LISTA = "lista"
    private const val DESDE = "desde"
    private const val MIRO = "miro"
    private const val DESPUES = "despues"
    private const val PERMISO = "permiso"
    private const val FALTAN = "faltan"
    private const val NO_SOLA = "no_sola"
    private const val MALA = "mala"
    private const val VECES = "veces"
    private const val CADA_TANTO = "orion_version"
    private const val AHORA = "orion_version_ya"
    private const val CALLADA = "orion_version_sola"
    private const val DIEZ_MINUTOS = 600_000L
    private const val TRES_HORAS = 3 * 3_600L
    private const val SEIS_HORAS = 6 * 3_600_000L
    private const val VEINTE_HORAS = 20 * 3_600_000L
    private const val DOS_DIAS = 48 * 3_600_000L
    private const val TRES_DIAS = 72 * 3_600_000L
}

/** Busca y baja la versión nueva. Corre sola, también con la app cerrada. */
class BuscaVersion(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        if (!Actualizacion.activa(applicationContext)) return Result.success()
        return when (Actualizacion.busca(applicationContext)) {
            Actualizacion.Fin.Luego, Actualizacion.Fin.SinInternet -> Result.retry()
            // Si llega dañada no se insiste: se intenta en la vuelta siguiente, para no bajarla veinte veces en un día.
            else -> Result.success()
        }
    }
}

/** Instala la que ya se bajó, sin preguntar nada, cuando la app lleva un rato cerrada. */
class InstalaSola(c: Context, p: WorkerParameters) : CoroutineWorker(c, p) {
    override suspend fun doWork(): Result {
        // Le tocaba hace rato y el televisor estaba dormido: lo acaban de prender y quizá van a abrir la app. Se cuentan
        // los minutos otra vez, con él despierto; abrir la app cancela este trabajo.
        val espera = BuildConfig.ESPERA_SOLA * 1000
        var tarde = System.currentTimeMillis() - inputData.getLong(TOCA, 0L) > espera
        var vueltas = 0
        while (tarde && vueltas++ < 2) {
            val desde = SystemClock.elapsedRealtime()
            delay(espera)
            tarde = SystemClock.elapsedRealtime() - desde > espera * 2
        }
        val listo = withContext(Dispatchers.IO) { Actualizacion.instalaSola(applicationContext) }
        return if (listo) Result.success() else Result.retry()
    }

    companion object {
        const val TOCA = "toca"
    }
}

/** Lo que contesta Android después de instalarla sola. */
class ContestaInstalador : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -999) == PackageInstaller.STATUS_SUCCESS) return Actualizacion.quedo(c)
        val id = i.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        runCatching { c.packageManager.packageInstaller.abandonSession(id) }
        Actualizacion.noSola(c)
    }
}

/** En qué va la versión nueva, para quien la buscó desde Ajustes. */
private class Avanza(a: Activity) : Dialog(a, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {
    private val hoja = Papel(a)

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(hoja, ViewGroup.LayoutParams(-1, -1))
        window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setLayout(-1, -1)
            setDimAmount(0f)
        }
    }

    fun pon(v: Actualizacion.Va) {
        hoja.va = v
        hoja.invalidate()
    }

    private class Papel(c: Context) : View(c) {
        var va: Actualizacion.Va = Actualizacion.Va.Pregunta
        private val cabeza = Marca.pluma(c, 600, 52f)
        private val dato = Marca.pluma(c, 400, 35f, Marca.DATO)
        private val pie = Marca.pluma(c, 400, 33f, Marca.SUAVE)
        private val fondo = Marca.relleno(Marca.NEGRO)

        override fun onDraw(l: Canvas) {
            val k = width / Marca.ANCHO
            l.scale(k, k)
            val h = height / k
            fondo.alpha = 158
            l.drawRect(0f, 0f, Marca.ANCHO, h, fondo)
            fondo.alpha = 255
            val izq = Marca.ANCHO - 880f
            l.drawRect(izq, 0f, Marca.ANCHO, h, fondo)
            val x = izq + 70f
            val v = va
            val t = when (v) {
                is Actualizacion.Va.Baja -> "Bajando la versión ${v.v.nombre}"
                Actualizacion.Va.Revisa -> "Revisando que llegó completa"
                else -> "Buscando una versión nueva"
            }
            var y = 84f
            Marca.parejos(t, cabeza, 740f, 2).forEach { l.drawText(it, x, y + Marca.base(62f, 52f), cabeza); y += 62f }
            if (v !is Actualizacion.Va.Baja) return
            y += 60f
            Marca.avance(l, x, y, 740f, v.van.toFloat() / v.v.peso, 5f, 10f)
            y += 34f
            l.drawText("${v.van / 1_000_000} de ${Actualizacion.megas(v.v.peso)}", x, y + Marca.base(48f, 35f), dato)
            y += 78f
            Marca.renglones("Con Atrás sigues en lo tuyo y ella sigue bajando.", pie, 740f, 2).forEach {
                l.drawText(it, x, y + Marca.base(46f, 33f), pie); y += 46f
            }
        }
    }
}
