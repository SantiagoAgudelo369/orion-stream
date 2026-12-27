package com.lagradost.cloudstream3.orion

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window

/** Mientras se juntan los enlaces: cuántos van y, si ya hay alguno, la opción de no esperar más. */
internal class Espera(a: Activity, private val titulo: String, private val alCancelar: () -> Unit) :
    Dialog(a, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen) {
    private var van = 0
    private var salta: () -> Unit = {}
    private var listo = false
    private val hoja = Hojita(a)

    init {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(hoja, ViewGroup.LayoutParams(-1, -1))
        window?.apply {
            setBackgroundDrawable(ColorDrawable(0))
            setLayout(-1, -1)
            setDimAmount(0f)
        }
        setOnDismissListener { if (!listo) alCancelar() }
    }

    fun lleva(n: Int, sinEsperar: () -> Unit) {
        van = n
        salta = sinEsperar
        hoja.invalidate()
    }

    /** Se cierra porque terminó: eso no cancela nada. */
    override fun hide() {
        listo = true
        super.hide()
    }

    private inner class Hojita(c: Context) : View(c) {
        private val cabeza = Marca.pluma(c, 600, 52f)
        private val dato = Marca.pluma(c, 400, 35f, Marca.DATO)
        private val letra = Marca.pluma(c, 500, 41f)
        private val fondo = Marca.relleno(Marca.NEGRO)
        private val barra = Marca.relleno(Marca.TINTA)
        private val caja = RectF()

        init {
            isFocusable = true
            isFocusableInTouchMode = true
            if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            contentDescription = titulo
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            requestFocus()
        }

        override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean {
            if (codigo != KeyEvent.KEYCODE_DPAD_CENTER && codigo != KeyEvent.KEYCODE_ENTER) return super.onKeyUp(codigo, e)
            if (van > 0) salta()
            return true
        }

        override fun onDraw(l: Canvas) {
            val k = width / Marca.ANCHO
            l.scale(k, k)
            val h = height / k
            fondo.alpha = 158
            l.drawRect(0f, 0f, Marca.ANCHO, h, fondo)
            fondo.alpha = 255
            val izq = Marca.ANCHO - 880f
            l.drawRect(izq, 0f, Marca.ANCHO, h, fondo)
            l.drawText(titulo, izq + 70f, 84f + Marca.base(62f, 52f), cabeza)
            val cuantos = when (van) {
                0 -> "Preguntando en los servidores…"
                1 -> "Va 1 encontrado"
                else -> "Van $van encontrados"
            }
            l.drawText(cuantos, izq + 70f, 164f + Marca.base(48f, 35f), dato)
            if (van > 0) {
                caja.set(izq + 44f, 252f, Marca.ANCHO - 44f, 340f)
                l.drawRoundRect(caja, 10f, 10f, barra)
                letra.color = Marca.NEGRO
                l.drawText("Seguir con lo que hay", izq + 70f, 252f + Marca.base(88f, 41f), letra)
            }
        }
    }
}
