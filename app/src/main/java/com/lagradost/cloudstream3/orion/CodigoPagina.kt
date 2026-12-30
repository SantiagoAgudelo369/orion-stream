package com.lagradost.cloudstream3.orion

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import android.view.ViewGroup
import android.view.Window
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Las dos puntas del mismo camino: en el televisor que ya tiene los sitios salen seis números, y en el nuevo se escriben.
 * El símbolo de Orión tiene seis líneas: se prende una con cada número.
 */
internal class CodigoPagina(
    private val a: Activity,
    /** Un televisor que se estrena: se llama cuando ya tiene sitios o cuando escogen seguir sin ellos. */
    private val alEstrenar: (() -> Unit)? = null,
) {
    private var pusoAlgo = false
    private val ambito = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var d: Dialog

    private fun abre(v: View): Dialog? {
        if (a.isFinishing || a.isDestroyed) return null
        d = Dialog(a, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(v, ViewGroup.LayoutParams(-1, -1))
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Marca.NEGRO))
            setLayout(-1, -1)
        }
        d.setOnDismissListener {
            ambito.cancel()
            // Con los sitios recién puestos la app arranca de nuevo, para que todas las pantallas cuenten con ellos.
            if (pusoAlgo && !a.isFinishing && !a.isDestroyed) a.recreate()
        }
        d.show()
        return d
    }

    /** «Ponerla en otro televisor»: los tres pasos y los números de este. */
    fun muestra(): Dialog? {
        val v = Muestra(a)
        ambito.launch {
            val m = withContext(Dispatchers.IO) { Codigo.deEste(a) }
            v.codigo = if (m.cuantos == 0) "" else Codigo.mio(a, m)
            v.listo = true
            v.invalidate()
        }
        return abre(v)
    }

    /** «Trae tus sitios»: donde se escriben. */
    fun pide(): Dialog? {
        val v = Pide(a, alEstrenar != null, {
            alEstrenar?.invoke()
            d.dismiss()
        }) { v, codigo -> ambito.launch { trae(v, codigo) } }
        return abre(v)
    }

    private suspend fun trae(v: Pide, codigo: String) {
        v.di("Buscando esos sitios…")
        val m = when (val r = Codigo.abre(codigo)) {
            is Codigo.Respuesta.Hay -> r.maleta
            Codigo.Respuesta.NoExiste -> return v.falla("Ningún televisor tiene esos números. Míralos otra vez.")
            Codigo.Respuesta.SinInternet -> return v.falla("No se pudo preguntar. Revisa el internet y escríbelos otra vez.")
        }
        // Se dice de quién son: así se nota si un número mal escrito cayó en los de otra persona.
        val quienes = m.cajas.joinToString(" y ") { it.nombre }
        var sigue = true
        d.setCancelable(false)
        val r = withTimeoutOrNull(CUATRO_MINUTOS) {
            Codigo.trae(a, m) { van, de -> v.post { if (sigue && de > 0) v.di("Poniendo $quienes, van $van de $de") } }
        }
        sigue = false
        if (a.isFinishing || a.isDestroyed) return
        d.setCancelable(true)
        if (r == null || r.puestos > 0) pusoAlgo = true
        when {
            r == null -> v.falla("Se demoró demasiado. Revisa el internet y escríbelos otra vez.")
            r.puestos == 0 -> v.falla("No se dejaron bajar. Intenta otra vez en un momento.")
            r.faltan > 0 -> v.falla("Quedaron ${r.puestos} de ${r.puestos + r.faltan}. Escríbelos otra vez para traer los demás.")
            else -> {
                alEstrenar?.invoke()
                v.di("Listo, ya quedaron puestos")
                delay(1_300)
                if (!a.isFinishing && !a.isDestroyed) d.dismiss()
            }
        }
    }

    private abstract class Pagina(c: Context) : View(c) {
        protected val titulo = Marca.pluma(c, 650, 74f).apply { letterSpacing = -0.015f }
        protected val texto = Marca.pluma(c, 400, 39f, Marca.RESENA)
        protected val teclas = Teclas(c)

        init {
            isFocusable = true
            isFocusableInTouchMode = true
            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            setBackgroundColor(Marca.NEGRO)
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            requestFocus()
        }

        final override fun onDraw(l: Canvas) {
            val k = width / Marca.ANCHO
            l.scale(k, k)
            pinta(l)
        }

        abstract fun pinta(l: Canvas)

        /** Los números van repartidos en seis puestos iguales; el puesto vacío es una estrella. */
        protected fun numeros(l: Canvas, t: String, y: Float, alto: Float, grueso: Float, paso: Float, aqui: Int = -1) {
            for (i in 0 until Codigo.LARGO) {
                val x = IZQ + i * paso
                val n = t.getOrNull(i)?.digitToIntOrNull()
                if (n != null) Marca.numero(l, n, x + (paso * 0.72f - Marca.anchoNumero(n, alto, grueso)) / 2f, y, alto, grueso)
                else {
                    estrella.color = if (i == aqui) Marca.TINTA else Marca.LINEA
                    l.drawCircle(x + paso * 0.36f, y + alto / 2f, if (i == aqui) 12f else 8f, estrella)
                }
            }
        }

        protected fun parrafo(l: Canvas, t: String, x: Float, y: Float, ancho: Float, maximo: Int): Float {
            var ya = y
            Marca.renglones(t, texto, ancho, maximo).forEach { l.drawText(it, x, ya + Marca.base(56f, 39f), texto); ya += 56f }
            return ya
        }

        private val estrella = Marca.relleno()
    }

    private class Muestra(c: Context) : Pagina(c) {
        /** null = no se pudo hacer; vacío = este televisor no tiene sitios que llevar. */
        var codigo: String? = ""
        var listo = false
        private val direccion = Marca.pluma(c, 600, 39f)

        override fun pinta(l: Canvas) {
            l.drawText("Ponerla en otro televisor", IZQ, 104f + Marca.base(82f, 74f), titulo)
            val hay = codigo
            paso(l, 1, 226f, "En la tienda de ese televisor instala Downloader, la naranja.")
            paso(l, 2, 300f, "Ábrela, escribe ", DESCARGA, " y dale OK.")
            paso(l, 3, 374f, "Si pide permiso, préndeselo a Downloader, vuelve y dale Instalar.")
            paso(l, 4, 448f, if (listo && hay == "") "Abre Orión Stream allá." else "Abre Orión Stream allá y escribe estos seis números:")
            when {
                !listo -> parrafo(l, "Preparando los números…", IZQ + 74f, 590f, 1000f, 1)
                hay == null -> parrafo(l, "No se pudieron hacer. Revisa el internet y vuelve a entrar.", IZQ + 74f, 590f, 1090f, 2)
                hay.isEmpty() -> parrafo(l, "Este televisor todavía no tiene sitios para llevarle.", IZQ + 74f, 590f, 1090f, 2)
                else -> {
                    numeros(l, hay, 566f, 214f, 14f, 194f)
                    parrafo(l, "Le llevan tus mismos sitios. Después esa app se actualiza sola.", IZQ, 836f, 1260f, 2)
                }
            }
            Marca.simboloAMedias(l, 1470f, 210f, 560f, if (hay.isNullOrEmpty()) 0 else 6)
            teclas.pinta(l, IZQ, 986f, listOf(Tecla(Tecla.Cual.ATRAS, "volver")))
        }

        /** Un paso con su número. Lo segundo es lo que hay que escribir: va más grueso. */
        private fun paso(l: Canvas, n: Int, y: Float, vararg t: String) {
            Marca.numero(l, n, IZQ, y + 9f, 38f, 4f, Marca.SUAVE)
            var x = IZQ + 74f
            t.forEachIndexed { i, s ->
                val p = if (i == 1) direccion else texto
                l.drawText(s, x, y + Marca.base(56f, 39f), p)
                x += p.measureText(s)
            }
        }
    }

    private class Pide(
        c: Context, private val primeraVez: Boolean, private val cierra: () -> Unit, private val alCompletar: (Pide, String) -> Unit
    ) : Pagina(c) {
        private var t = ""
        private var aviso = ""
        private var ocupada = false

        /** 0 a 9 son los números en el orden del teclado, 10 es Borrar y 11 la salida. */
        private var i = 0
        private var arriba = 0
        private val letra = Marca.pluma(c, 500, 52f)
        private val ancha = Marca.pluma(c, 500, 39f)
        private val dice = Marca.pluma(c, 500, 38f)
        private val barra = Marca.relleno(Marca.TINTA)
        private val caja = RectF()
        private val salida = if (primeraVez) "Entrar sin sitios" else "Dejarlo así"

        init {
            nombra()
        }

        fun di(que: String) {
            ocupada = true
            aviso = que
            contentDescription = que
            invalidate()
        }

        fun falla(que: String) {
            ocupada = false
            t = ""
            aviso = que
            contentDescription = que
            i = 0
            invalidate()
        }

        private fun nombra() {
            contentDescription = when (i) {
                in 0..9 -> NUMEROS[i].toString()
                10 -> "Borrar"
                else -> salida
            }
        }

        private fun pon(n: Char) {
            if (ocupada || t.length >= Codigo.LARGO) return
            t += n
            aviso = ""
            playSoundEffect(SoundEffectConstants.CLICK)
            invalidate()
            if (t.length == Codigo.LARGO) alCompletar(this, t)
        }

        private fun borra() {
            if (ocupada || t.isEmpty()) return
            t = t.dropLast(1)
            playSoundEffect(SoundEffectConstants.CLICK)
            invalidate()
        }

        override fun onKeyDown(codigo: Int, e: KeyEvent): Boolean {
            if (codigo == KeyEvent.KEYCODE_BACK) return super.onKeyDown(codigo, e)
            if (ocupada) return true
            val antes = i
            when (codigo) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> if (e.repeatCount == 0) pon('0' + (codigo - KeyEvent.KEYCODE_0))
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> if (e.repeatCount == 0) pon('0' + (codigo - KeyEvent.KEYCODE_NUMPAD_0))
                KeyEvent.KEYCODE_DEL -> borra()
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (i < 10) i++ else if (i == 10) i = 0
                KeyEvent.KEYCODE_DPAD_LEFT -> if (i in 1..10) i-- else if (i == 0) i = 10
                KeyEvent.KEYCODE_DPAD_DOWN -> if (i != 11) { arriba = i; i = 11 }
                KeyEvent.KEYCODE_DPAD_UP -> if (i == 11) i = arriba
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (e.repeatCount == 0) e.startTracking()
                    return true
                }

                else -> return super.onKeyDown(codigo, e)
            }
            if (i != antes) {
                nombra()
                playSoundEffect(SoundEffectConstants.NAVIGATION_RIGHT)
                invalidate()
            }
            return true
        }

        override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean {
            val ok = codigo == KeyEvent.KEYCODE_DPAD_CENTER || codigo == KeyEvent.KEYCODE_ENTER ||
                codigo == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (!ok) return super.onKeyUp(codigo, e)
            // Cuenta solo si la tecla se hundió aquí: el OK que abrió la página no escribe nada.
            if (e.isTracking && !e.isCanceled && !ocupada) when (i) {
                in 0..9 -> pon(NUMEROS[i])
                10 -> borra()
                else -> {
                    playSoundEffect(SoundEffectConstants.CLICK)
                    cierra()
                }
            }
            return true
        }

        override fun pinta(l: Canvas) {
            l.drawText("Trae tus sitios", IZQ, 104f + Marca.base(82f, 74f), titulo)
            parrafo(
                l, if (primeraVez) "Orión Stream llega sin sitios. En el televisor que ya los tiene entra a Ajustes y abre «Ponerla en otro " +
                    "televisor». Escribe aquí los seis números que salen."
                else "En el televisor que ya los tiene entra a Ajustes y abre «Ponerla en otro televisor». Escribe aquí los seis números que salen.",
                IZQ, 214f, 1160f, 4
            )
            numeros(l, t, 470f, 150f, 11f, 156f, if (ocupada) -1 else t.length)
            if (aviso.isNotEmpty()) l.drawText(Marca.unRenglon(aviso, dice, 1240f), IZQ, 656f + Marca.base(56f, 38f), dice)
            if (!ocupada) {
                for (j in 0..10) {
                    val x = IZQ - 22f + j * 104f
                    val w = if (j == 10) 190f else 100f
                    val p = if (j == 10) ancha else letra
                    val s = if (j == 10) "Borrar" else NUMEROS[j].toString()
                    if (i == j) {
                        caja.set(x, 748f, x + w, 848f)
                        l.drawRoundRect(caja, 10f, 10f, barra)
                    }
                    p.color = if (i == j) Marca.NEGRO else Marca.TINTA
                    l.drawText(s, x + (w - p.measureText(s)) / 2f, 748f + Marca.base(100f, p.textSize), p)
                }
                ancha.color = if (i == 11) Marca.NEGRO else Marca.DATO
                if (i == 11) {
                    caja.set(IZQ - 22f, 884f, IZQ + 22f + ancha.measureText(salida), 964f)
                    l.drawRoundRect(caja, 10f, 10f, barra)
                }
                l.drawText(salida, IZQ, 884f + Marca.base(80f, 39f), ancha)
            }
            Marca.simboloAMedias(l, 1470f, 210f, 560f, t.length)
        }
    }

    companion object {
        /** Lo que se escribe en Downloader para bajar la app. Lleva siempre a la última versión publicada. */
        const val DESCARGA = "is.gd/orionstream"
        private const val CUATRO_MINUTOS = 240_000L
        private const val NUMEROS = "1234567890"
        private const val IZQ = 150f
    }
}
