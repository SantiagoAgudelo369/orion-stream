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
import kotlin.math.max
import kotlin.math.min

/** Una pregunta con pocas respuestas: hoja negra a la derecha, la opción escogida en blanco. */
internal class Hoja(
    private val a: Activity,
    private val titulo: String,
    private val opciones: List<Opcion>,
    private val inicial: Int = 0,
    private val nota: String = "",
    private val ancho: Float = 880f,
    private val alCerrar: () -> Unit = {},
) {
    class Opcion(val nombre: String, val dato: String = "", val marcada: Boolean = false, val hace: () -> Unit)

    fun muestra(): Dialog? {
        if (opciones.isEmpty() || a.isFinishing || a.isDestroyed) return null
        val d = Dialog(a, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setContentView(Lista(a, d), ViewGroup.LayoutParams(-1, -1))
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setLayout(-1, -1)
            setDimAmount(0f)
        }
        d.setOnDismissListener { alCerrar() }
        d.show()
        return d
    }

    private inner class Lista(c: Context, private val d: Dialog) : View(c) {
        private var i = inicial.coerceIn(0, opciones.lastIndex)
        private val letra = Marca.pluma(c, 500, 41f)
        private val dato = Marca.pluma(c, 400, 33f)
        private val cabeza = Marca.pluma(c, 600, 52f)
        private val pie = Marca.pluma(c, 400, 33f, Marca.SUAVE)
        private val fondo = Marca.relleno(Marca.NEGRO)
        private val barra = Marca.relleno(Marca.TINTA)
        private val caja = RectF()

        init {
            isFocusable = true
            isFocusableInTouchMode = true
            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            nombra()
        }

        private fun nombra() {
            contentDescription = opciones[i].let { (it.nombre + " " + it.dato).trim() }
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            requestFocus()
        }

        override fun onKeyDown(codigo: Int, e: KeyEvent): Boolean = when (codigo) {
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_UP -> {
                val n = (i + if (codigo == KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1).coerceIn(0, opciones.lastIndex)
                if (n != i) {
                    i = n
                    nombra()
                    playSoundEffect(SoundEffectConstants.NAVIGATION_DOWN)
                    invalidate()
                }
                true
            }

            KeyEvent.KEYCODE_DPAD_LEFT -> {
                d.dismiss()
                true
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> true
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) e.startTracking()
                true
            }

            else -> super.onKeyDown(codigo, e)
        }

        override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean {
            val ok = codigo == KeyEvent.KEYCODE_DPAD_CENTER || codigo == KeyEvent.KEYCODE_ENTER ||
                codigo == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (!ok) return super.onKeyUp(codigo, e)
            // Se decide al soltar, y solo si la tecla se hundió aquí: el OK sostenido que abrió la hoja no cuenta.
            if (e.isTracking && !e.isCanceled) {
                playSoundEffect(SoundEffectConstants.CLICK)
                d.dismiss()
                opciones[i].hace()
            }
            return true
        }

        override fun onDraw(l: Canvas) {
            val k = width / Marca.ANCHO
            l.scale(k, k)
            val h = height / k
            fondo.alpha = 158
            l.drawRect(0f, 0f, Marca.ANCHO, h, fondo)
            fondo.alpha = 255
            val izq = Marca.ANCHO - ancho
            l.drawRect(izq, 0f, Marca.ANCHO, h, fondo)
            val renglones = Marca.parejos(titulo, cabeza, ancho - 140f, 3)
            var y = 84f
            renglones.forEach { l.drawText(it, izq + 70f, y + Marca.base(62f, 52f), cabeza); y += 62f }
            if (nota.isNotEmpty()) {
                y += 14f
                Marca.renglones(nota, pie, ancho - 140f, if (opciones.size == 1) 14 else if (opciones.size <= 3) 7 else 4).forEach {
                    l.drawText(it, izq + 70f, y + Marca.base(46f, 33f), pie); y += 46f
                }
            }
            y += 40f
            val caben = max(1, ((h - 60f - y) / FILA).toInt())
            val primera = min(max(0, i - caben / 2), max(0, opciones.size - caben))
            for (j in primera until min(opciones.size, primera + caben)) {
                val o = opciones[j]
                val foco = j == i
                if (foco) {
                    caja.set(izq + 44f, y, Marca.ANCHO - 44f, y + FILA)
                    l.drawRoundRect(caja, 10f, 10f, barra)
                }
                letra.color = if (foco) Marca.NEGRO else Marca.TINTA
                dato.color = if (foco) 0xFF3C3C39.toInt() else 0xFFB0B0AB.toInt()
                var x = izq + 70f
                if (opciones.any { it.marcada }) {
                    if (o.marcada) l.drawCircle(x + 8f, y + FILA / 2f, 8f, if (foco) fondo else barra)
                    x += 38f
                }
                val cabe = Marca.ANCHO - 70f - x
                val anchoDato = if (o.dato.isEmpty()) 0f else dato.measureText(o.dato) + 24f
                l.drawText(Marca.unRenglon(o.nombre, letra, cabe - anchoDato), x, y + Marca.base(FILA, 41f), letra)
                if (o.dato.isNotEmpty())
                    l.drawText(o.dato, Marca.ANCHO - 70f - anchoDato + 24f, y + Marca.base(FILA, 41f), dato)
                y += FILA
            }
        }
    }

    private companion object {
        const val FILA = 88f
    }
}
