package com.lagradost.cloudstream3.orion

import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.annotation.OptIn
import androidx.core.graphics.createBitmap
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.lagradost.cloudstream3.ui.player.PlayerResize
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Qué parte del cuadro tiene imagen, de 0 a 1. Lo demás son franjas negras que vienen pegadas en el video. */
internal data class Marco(val izquierda: Float, val arriba: Float, val derecha: Float, val abajo: Float) {
    val ancho get() = derecha - izquierda
    val alto get() = abajo - arriba

    /** Lo que alguna vez tuvo imagen: una escena oscura parece tener franjas más grandes de lo que son. */
    fun junto(o: Marco) = Marco(
        min(izquierda, o.izquierda), min(arriba, o.arriba), max(derecha, o.derecha), max(abajo, o.abajo)
    )

    val entero: Boolean get() = ancho > .985f && alto > .985f

    companion object {
        val TODO = Marco(0f, 0f, 1f, 1f)
        private const val NEGRO = 22
        private const val LUZ = 44

        /**
         * Mide las franjas en una foto chica del video. [luz] va por filas, de 0 a 255. Devuelve null si la escena es
         * tan oscura que no se puede saber: una franja de verdad termina de golpe en la imagen y es igual a los dos lados.
         */
        fun mide(luz: IntArray, w: Int, h: Int): Marco? {
            // Un logotipo del sitio dentro de la franja no la vuelve imagen: se perdonan unos pocos puntos.
            fun negra(cuantos: Int, valor: (Int) -> Int): Boolean {
                var claros = 0
                for (i in 0 until cuantos) if (valor(i) > NEGRO && ++claros > cuantos / 24) return false
                return true
            }

            fun columna(x: Int) = negra(h) { luz[it * w + x] }
            fun fila(y: Int) = negra(w) { luz[y * w + it] }
            var a = 0
            while (a < w / 2 && columna(a)) a++
            var b = 0
            while (b < w / 2 && columna(w - 1 - b)) b++
            var c = 0
            while (c < h / 2 && fila(c)) c++
            var d = 0
            while (d < h / 2 && fila(h - 1 - d)) d++
            if (a >= w / 2 || c >= h / 2) return null
            // Iguales a los dos lados; si no, es una sombra de la escena.
            if (abs(a - b) > max(2, w / 80) || abs(c - d) > max(2, h / 45)) return null
            fun clara(cuantos: Int, valor: (Int) -> Int) = (0 until cuantos).count { valor(it) > LUZ } * 5 >= cuantos
            // Apenas acaba la franja tiene que haber imagen de verdad.
            if (a > 1 && !clara(h) { luz[it * w + min(w - 1, a + 2)] } && !clara(h) { luz[it * w + max(0, w - 3 - b)] }) return null
            if (c > 1 && !clara(w) { luz[min(h - 1, c + 1) * w + it] } && !clara(w) { luz[max(0, h - 2 - d) * w + it] }) return null
            val lado = min(a, b).let { if (it <= 1) 0 else it }
            val borde = min(c, d).let { if (it <= 1) 0 else it }
            return Marco(lado / w.toFloat(), borde / h.toFloat(), 1f - lado / w.toFloat(), 1f - borde / h.toFloat())
        }

        /**
         * Cuánto agrandar el video, a lo ancho y a lo alto, para que la imagen sin franjas llene una pantalla de
         * [sw] x [sh]. [vw] x [vh] es lo que hoy ocupa el video completo.
         */
        fun ajuste(modo: PlayerResize, m: Marco, vw: Float, vh: Float, sw: Float, sh: Float): Pair<Float, Float> {
            if (modo == PlayerResize.Fit || vw <= 1f || vh <= 1f) return 1f to 1f
            // Un pelo más, para que no quede una línea negra en el borde.
            val x = sw / (vw * m.ancho) * if (m.ancho < 1f) 1.006f else 1f
            val y = sh / (vh * m.alto) * if (m.alto < 1f) 1.006f else 1f
            return if (modo == PlayerResize.Fill) x to y else max(x, y).let { it to it }
        }
    }
}

/**
 * El botón «Pantalla». Media3 solo sabe acomodar el cuadro completo, y muchos videos traen las franjas negras adentro:
 * para ella ya están llenando la pantalla, y el botón no hacía nada. Aquí se mide dónde está la imagen y se agranda.
 */
@OptIn(UnstableApi::class)
internal class Encuadre(private val pantalla: () -> PlayerView?) {
    private val mano = Handler(Looper.getMainLooper())
    private var modo = PlayerResize.Fit
    private var marco: Marco? = null
    private var medidas = 0
    private var intentos = 0
    private var avisa: ((Boolean) -> Unit)? = null
    private val foto: Bitmap by lazy { createBitmap(ANCHO, ALTO) }
    private val puntos = IntArray(ANCHO * ALTO)

    /** Cambia el modo. [alSaber] dice, una sola vez, si había algo que llenar. */
    fun pon(nuevo: PlayerResize, alSaber: ((Boolean) -> Unit)? = null) {
        modo = nuevo
        avisa = alSaber
        intentos = 0
        aplica()
        mano.removeCallbacks(mira)
        if (nuevo != PlayerResize.Fit) mano.post(mira)
    }

    /** Otro video: sus franjas son otras. */
    fun otroVideo() {
        marco = null
        medidas = 0
        intentos = 0
        aplica()
        mano.removeCallbacks(mira)
        if (modo != PlayerResize.Fit) mano.postDelayed(mira, 1_500L)
    }

    /** El cuadro cambió de tamaño: la misma película, con otra calidad. */
    fun acomoda() = aplica()

    fun suelta() {
        mano.removeCallbacks(mira)
        avisa = null
    }

    private val mira = Runnable { fotografia() }

    private fun sigue() {
        mano.removeCallbacks(mira)
        if (modo == PlayerResize.Fit) return
        intentos++
        // Al principio seguido, para acertar rápido; después de vez en cuando, por si la película cambia de formato.
        mano.postDelayed(mira, if (medidas < 4) 350L else if (medidas < 12) 4_000L else 20_000L)
        if (avisa != null && (medidas >= 3 || intentos > 12)) {
            avisa?.invoke(medidas == 0 || marco?.entero == false || !llenaSola())
            avisa = null
        }
    }

    /** El cuadro completo ya tiene la forma de la pantalla: sin franjas adentro no hay nada que cambiar. */
    private fun llenaSola(): Boolean {
        val p = pantalla() ?: return false
        val v = p.videoSurfaceView ?: return false
        return abs(v.width - p.width) <= 4 && abs(v.height - p.height) <= 4
    }

    private fun fotografia() {
        val v = pantalla()?.videoSurfaceView
        if (v == null || !v.isAttachedToWindow || v.width <= 1) return sigue()
        try {
            when {
                v is TextureView -> {
                    v.getBitmap(foto)
                    midio()
                }

                v is SurfaceView && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && v.holder.surface?.isValid == true ->
                    PixelCopy.request(v, foto, { r -> if (r == PixelCopy.SUCCESS) midio() else sigue() }, mano)

                else -> sigue()
            }
        } catch (_: IllegalArgumentException) {
            sigue()
        }
    }

    private fun midio() {
        foto.getPixels(puntos, 0, ANCHO, 0, 0, ANCHO, ALTO)
        for (i in puntos.indices) puntos[i].let { c ->
            puntos[i] = ((c shr 16 and 255) * 54 + (c shr 8 and 255) * 183 + (c and 255) * 19) shr 8
        }
        Marco.mide(puntos, ANCHO, ALTO)?.let { m ->
            val antes = marco
            medidas++
            marco = antes?.junto(m) ?: m
            if (marco != antes) aplica()
        }
        sigue()
    }

    private fun aplica() {
        val p = pantalla() ?: return
        val v: View = p.videoSurfaceView ?: return
        // El modo de media3 acomoda el cuadro completo; la medida se toma cuando ya se acomodó.
        p.post {
            val m = marco?.takeIf { !it.entero && modo != PlayerResize.Fit }
            if (m == null) {
                if (puso) {
                    v.scaleX = 1f
                    v.scaleY = 1f
                    v.translationX = 0f
                    v.translationY = 0f
                    puso = false
                }
                return@post
            }
            val (x, y) = Marco.ajuste(modo, m, v.width.toFloat(), v.height.toFloat(), p.width.toFloat(), p.height.toFloat())
            v.scaleX = x
            v.scaleY = y
            v.translationX = -((m.izquierda + m.derecha) / 2f - .5f) * v.width * x
            v.translationY = -((m.arriba + m.abajo) / 2f - .5f) * v.height * y
            puso = true
        }
    }

    private var puso = false

    private companion object {
        const val ANCHO = 320
        const val ALTO = 180
    }
}
