package com.lagradost.cloudstream3.orion

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.LruCache
import coil3.SingletonImageLoader
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.size.Scale
import coil3.toBitmap
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.ImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Las fotos de Orión, listas para dibujar.
 *
 * Todo lo pesado (bajar, abrir, recortar, poner el velo negro) se hace antes, en hilos de poca
 * prioridad, y a la pantalla llega una imagen terminada. Moverse por las filas solo mueve imágenes.
 */
internal object Fotos {
    private const val BASE = "https://image.tmdb.org/t/p/"
    private const val PRESUPUESTO = 48 * 1024 * 1024
    private const val ESPERA_FALLO = 45_000L

    fun url(medida: String, ruta: String) = "$BASE$medida$ruta"

    private fun hilos(nombre: String, n: Int, prioridad: Int) = AtomicInteger().let { cuenta ->
        Executors.newFixedThreadPool(n) { r ->
            Thread({
                try {
                    Process.setThreadPriority(prioridad)
                } catch (_: Exception) {
                }
                r.run()
            }, "$nombre-${cuenta.incrementAndGet()}")
        }.asCoroutineDispatcher()
    }

    // 9 deja correr primero a la pantalla y no manda el hilo al grupo «de fondo», que casi no avanza.
    private val taller = hilos("orion-foto", 2, 9)
    private val entrada = hilos("orion-red", 4, 9)
    private val ambito = CoroutineScope(SupervisorJob() + taller)
    private val pantalla = Handler(Looper.getMainLooper())

    private val listas = object : LruCache<String, Bitmap>(PRESUPUESTO) {
        override fun sizeOf(key: String, value: Bitmap) = value.width * value.height * 4
    }

    // ── Encargos ───────────────────────────────────────────────────────────────────────────────
    class Encargo(val clave: String, val hace: suspend () -> Bitmap?)

    private val pendientes = LinkedHashMap<Any, List<Encargo>>()
    private val enCurso = HashSet<String>()
    private val fallas = HashMap<String, Long>()
    private val oidos = LinkedHashSet<(String) -> Unit>()

    fun lista(clave: String): Bitmap? = listas.get(clave)

    fun fallo(clave: String): Boolean = synchronized(this) { clave in fallas }

    fun oye(f: (String) -> Unit) {
        oidos.add(f)
    }

    fun calla(f: (String) -> Unit) {
        oidos.remove(f)
    }

    /** Lo que [quien] necesita ahora, de más a menos urgente. Reemplaza lo que había pedido antes. */
    fun quiere(quien: Any, encargos: List<Encargo>) {
        synchronized(this) {
            pendientes.remove(quien)
            if (encargos.isNotEmpty()) pendientes[quien] = encargos
        }
        reparte()
    }

    fun suelta(quien: Any) {
        synchronized(this) { pendientes.remove(quien) }
    }

    private fun siguiente(): Encargo? {
        val ahora = System.currentTimeMillis()
        // El último en pedir es la pantalla que se está viendo.
        for (l in pendientes.values.toList().asReversed()) for (e in l) {
            if (e.clave in enCurso || listas.get(e.clave) != null) continue
            val f = fallas[e.clave]
            if (f != null) {
                if (ahora - f < ESPERA_FALLO) continue
                fallas.remove(e.clave)
            }
            return e
        }
        return null
    }

    private fun reparte() {
        while (true) {
            val e = synchronized(this) {
                if (enCurso.size >= 4) return
                val s = siguiente() ?: return
                enCurso.add(s.clave)
                s
            }
            ambito.launch {
                var b: Bitmap? = null
                try {
                    b = withTimeoutOrNull(25_000L) { e.hace() }
                } catch (_: CancellationException) {
                } catch (t: Throwable) {
                    logError(t)
                }
                if (b != null) listas.put(e.clave, b)
                synchronized(this@Fotos) {
                    enCurso.remove(e.clave)
                    if (b == null) fallas[e.clave] = System.currentTimeMillis()
                }
                pantalla.post { oidos.toList().forEach { it(e.clave) } }
                reparte()
            }
        }
    }

    /** Al abrir el reproductor se devuelve la memoria: el video la necesita más. */
    fun aligera(dejar: Int = 0) = listas.trimToSize(dejar)

    @Volatile private var vigila = false
    fun vigila(c: Context) {
        if (vigila) return
        vigila = true
        c.applicationContext.registerComponentCallbacks(object : ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                when {
                    level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> aligera()
                    level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> aligera(PRESUPUESTO / 3)
                    level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> aligera(PRESUPUESTO / 3)
                }
            }

            override fun onConfigurationChanged(newConfig: Configuration) = Unit

            @Deprecated("Deprecated in Java")
            override fun onLowMemory() = aligera(PRESUPUESTO / 4)
        })
    }

    // ── Bajar ──────────────────────────────────────────────────────────────────────────────────
    private suspend fun trae(
        c: Context, url: String, cabeceras: Map<String, String>?, ancho: Int, alto: Int
    ): Bitmap? {
        val pedido = ImageRequest.Builder(c.applicationContext)
            .data(url)
            .size(ancho, alto)
            .scale(Scale.FILL)
            .precision(Precision.INEXACT)
            .allowHardware(false)
            .memoryCachePolicy(CachePolicy.DISABLED)
            .interceptorCoroutineContext(taller)
            .fetcherCoroutineContext(entrada)
            .decoderCoroutineContext(taller)
            .httpHeaders(NetworkHeaders.Builder().also { h ->
                h["User-Agent"] = USER_AGENT
                cabeceras?.forEach { (k, v) -> h[k] = v }
            }.build())
            .build()
        val r = SingletonImageLoader.get(c).execute(pedido)
        return (r as? SuccessResult)?.image?.toBitmap()
    }

    // ── Preparar ───────────────────────────────────────────────────────────────────────────────

    /** La deja en memoria de video, que es de donde la pantalla la pinta sin esfuerzo. */
    private fun terminada(b: Bitmap): Bitmap {
        if (Build.VERSION.SDK_INT >= 28 && !ImageLoader.hasPotentialBrokenHardware()) {
            try {
                b.copy(Bitmap.Config.HARDWARE, false)?.let {
                    b.recycle()
                    return it
                }
            } catch (t: Throwable) {
                logError(t)
            }
        }
        b.prepareToDraw()
        return b
    }

    private fun relleno(b: Bitmap, ancho: Float, alto: Float, x: Float = 0f, y: Float = 0f): Paint {
        val k = max(ancho / b.width, alto / b.height)
        val m = Matrix().apply {
            setScale(k, k)
            postTranslate(x + (ancho - b.width * k) / 2f, y + (alto - b.height * k) / 2f)
        }
        return Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply { setLocalMatrix(m) }
        }
    }

    /** Carátula recortada a su medida y con las esquinas ya redondas. */
    suspend fun afiche(
        c: Context, url: String, cabeceras: Map<String, String>?, ancho: Int, alto: Int, radio: Float
    ): Bitmap? {
        val b = trae(c, url, cabeceras, ancho, alto) ?: return null
        return withContext(taller) {
            val s = Bitmap.createBitmap(ancho, alto, Bitmap.Config.ARGB_8888)
            Canvas(s).drawRoundRect(
                RectF(0f, 0f, ancho.toFloat(), alto.toFloat()), radio, radio,
                relleno(b, ancho.toFloat(), alto.toFloat())
            )
            terminada(s)
        }
    }

    private fun negro(a: Float) = (a * 255).roundToInt() shl 24

    // Medidas del velo en el lienzo de 1920 x 1080; la foto va de x 300 a 1920 y de y 0 a 911.
    private val veloX = floatArrayOf(0f, .1111f, .3086f, .4383f, .5679f, .6667f, 1f)
    private val veloXa = intArrayOf(negro(1f), negro(.9f), negro(.7f), negro(.36f), negro(.1f), 0, 0)
    private val veloY = floatArrayOf(0f, .3513f, .4610f, .6696f, .8233f, .9967f, 1f)
    private val veloYa = intArrayOf(0, 0, negro(.1f), negro(.5f), negro(.9f), negro(1f), negro(1f))

    private fun velo(l: Canvas, w: Float, h: Float) {
        val p = Paint().apply { isDither = true }
        p.shader = LinearGradient(0f, 0f, w, 0f, veloXa, veloX, Shader.TileMode.CLAMP)
        l.drawRect(0f, 0f, w, h, p)
        p.shader = LinearGradient(0f, 0f, 0f, h, veloYa, veloY, Shader.TileMode.CLAMP)
        l.drawRect(0f, 0f, w, h, p)
    }

    /** La foto grande con el negro de la izquierda y de abajo ya puesto. */
    suspend fun fondo(c: Context, url: String, cabeceras: Map<String, String>? = null): Bitmap? {
        val b = trae(c, url, cabeceras, 1280, 720) ?: return null
        return withContext(taller) {
            val s = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
            val l = Canvas(s)
            l.drawRect(0f, 0f, 1280f, 720f, relleno(b, 1280f, 720f))
            velo(l, 1280f, 720f)
            s.setHasAlpha(false)
            terminada(s)
        }
    }

    /** Sin foto apaisada: la carátula entra por la derecha y se pierde en el negro. */
    suspend fun fondoDeAfiche(c: Context, url: String, cabeceras: Map<String, String>?): Bitmap? {
        val b = trae(c, url, cabeceras, 520, 780) ?: return null
        return withContext(taller) {
            val s = Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888)
            val l = Canvas(s)
            l.drawColor(Marca.NEGRO)
            val x = 660f
            val w = 520f
            l.drawRect(x, 0f, x + w, 720f, relleno(b, w, 780f, x, 0f))
            val p = Paint().apply { isDither = true }
            p.shader = LinearGradient(
                x, 0f, x + w, 0f, intArrayOf(negro(1f), negro(.25f), 0, 0, negro(1f)),
                floatArrayOf(0f, .28f, .45f, .72f, 1f), Shader.TileMode.CLAMP
            )
            l.drawRect(x - 1f, 0f, x + w + 1f, 720f, p)
            p.shader = LinearGradient(0f, 0f, 0f, 720f, veloYa, veloY, Shader.TileMode.CLAMP)
            l.drawRect(0f, 0f, 1280f, 720f, p)
            s.setHasAlpha(false)
            terminada(s)
        }
    }

    /** La foto que dé el sitio: apaisada llena la pantalla; parada entra por la derecha. */
    suspend fun fondoDeSitio(c: Context, url: String, cabeceras: Map<String, String>?): Bitmap? {
        val b = trae(c, url, cabeceras, 320, 180) ?: return null
        return if (b.width > b.height * 1.25f) fondo(c, url, cabeceras) else fondoDeAfiche(c, url, cabeceras)
    }

    private fun contenido(b: Bitmap): Rect? {
        val w = b.width
        val h = b.height
        val fila = IntArray(w)
        var x0 = w
        var x1 = -1
        var y0 = h
        var y1 = -1
        for (y in 0 until h) {
            b.getPixels(fila, 0, w, 0, y, w, 1)
            var a = -1
            var z = -1
            for (x in 0 until w) if ((fila[x] ushr 24) > 12) {
                if (a < 0) a = x
                z = x
            }
            if (a < 0) continue
            if (a < x0) x0 = a
            if (z > x1) x1 = z
            if (y < y0) y0 = y
            y1 = y
        }
        return if (x1 < x0 || y1 < y0) null else Rect(x0, y0, x1 + 1, y1 + 1)
    }

    /** Un logotipo oscuro no se ve sobre negro: ese se pinta blanco. */
    private fun oscuro(b: Bitmap, r: Rect): Boolean {
        var suma = 0.0
        var n = 0
        val pasoX = max(1, r.width() / 60)
        val pasoY = max(1, r.height() / 30)
        var y = r.top
        while (y < r.bottom) {
            var x = r.left
            while (x < r.right) {
                val p = b.getPixel(x, y)
                if ((p ushr 24) > 128) {
                    suma += .299 * ((p shr 16) and 255) + .587 * ((p shr 8) and 255) + .114 * (p and 255)
                    n++
                }
                x += pasoX
            }
            y += pasoY
        }
        return n > 0 && suma / n < 84
    }

    private fun pinturaLogo(b: Bitmap, r: Rect) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        if (oscuro(b, r)) colorFilter = PorterDuffColorFilter(Marca.TINTA, PorterDuff.Mode.SRC_IN)
    }

    /** Logotipo sin bordes vacíos, al tamaño en que se va a ver. */
    suspend fun logo(c: Context, ruta: String, area: Float, maxAncho: Float, maxAlto: Float): Bitmap? {
        val b = trae(c, url("w500", ruta), null, 500, 1) ?: return null
        return withContext(taller) {
            val r = contenido(b) ?: return@withContext null
            val (w, h) = Medida.logo(r.width(), r.height(), area, maxAncho, maxAlto).let { it[0] to it[1] }
            if (w < 8 || h < 8) return@withContext null
            val s = Bitmap.createBitmap(w.toInt(), h.toInt(), Bitmap.Config.ARGB_8888)
            Canvas(s).drawBitmap(b, r, RectF(0f, 0f, w, h), pinturaLogo(b, r))
            terminada(s)
        }
    }

    /** Tarjeta apaisada de «Seguir viendo»: otra foto del mismo título, con su logotipo o su nombre. */
    suspend fun tarjeta(
        c: Context, foto: String?, afiche: String?, cabeceras: Map<String, String>?, logo: String?, nombre: String
    ): Bitmap? {
        val w = 372
        val h = 209
        val b = foto?.let { trae(c, url("w780", it), null, w, h) }
            ?: afiche?.let { trae(c, it, cabeceras, w, h) } ?: return null
        val marca = if (foto == null) null else logo?.let { trae(c, url("w300", it), null, 300, 1) }
        return withContext(taller) {
            val s = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val l = Canvas(s)
            val caja = RectF(0f, 0f, w.toFloat(), h.toFloat())
            l.drawRoundRect(caja, 10f, 10f, relleno(b, w.toFloat(), h.toFloat()))
            val velo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                isDither = true
                shader = LinearGradient(
                    0f, h.toFloat(), 0f, 0f, intArrayOf(negro(.72f), negro(.34f), 0, 0),
                    floatArrayOf(0f, .48f, .82f, 1f), Shader.TileMode.CLAMP
                )
            }
            l.drawRoundRect(caja, 10f, 10f, velo)
            val r = marca?.let { contenido(it) }
            if (marca != null && r != null) {
                val (lw, lh) = Medida.logo(r.width(), r.height(), 15000f, 216f, 84f).let { it[0] to it[1] }
                l.drawBitmap(marca, r, RectF(20f, h - 18f - lh, 20f + lw, h - 18f), pinturaLogo(marca, r))
            } else {
                val p = Marca.pluma(c, 600, 36f)
                val renglones = Marca.renglones(nombre, p, w - 40f, 2)
                renglones.forEachIndexed { i, t ->
                    l.drawText(t, 20f, h - 22f - (renglones.size - 1 - i) * 40f, p)
                }
            }
            terminada(s)
        }
    }

    // ── Escoger ────────────────────────────────────────────────────────────────────────────────

    /** De las fotos oficiales, primero la que deja libre el lado del texto. Vacía si no se pudo ver ninguna. */
    suspend fun escoge(c: Context, rutas: List<String>): List<String> = coroutineScope {
        rutas.mapIndexed { i, ruta ->
            async(taller) {
                val b = try {
                    trae(c, url("w300", ruta), null, 160, 90)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: return@async null
                val s = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888)
                Canvas(s).drawBitmap(
                    b, null, RectF(0f, 0f, 160f, 90f), Paint(Paint.FILTER_BITMAP_FLAG)
                )
                val px = IntArray(160 * 90)
                s.getPixels(px, 0, 160, 0, 0, 160, 90)
                s.recycle()
                val (nota, luz) = Medida.libre(px)
                ruta to nota - .012 * i - if (luz < .055) .5 else 0.0
            }
        }.awaitAll().filterNotNull().sortedByDescending { it.second }.map { it.first }
    }
}
