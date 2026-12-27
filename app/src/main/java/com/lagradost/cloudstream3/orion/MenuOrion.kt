package com.lagradost.cloudstream3.orion

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.SoundEffectConstants
import android.view.View
import androidx.activity.ComponentActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import java.lang.ref.WeakReference
import kotlin.math.min

/**
 * El menú: cerrado son siete iconos sobre la foto; abierto, una hoja negra con los nombres.
 * Va encima de todas las pantallas. Cerrado no recibe el foco ni tapa nada.
 */
internal class MenuOrion @JvmOverloads constructor(c: Context, a: AttributeSet? = null) : View(c, a) {
    enum class Lugar(val id: Int, val nombre: String, val icono: Marca.Icono) {
        INICIO(R.id.navigation_home, "Inicio", Marca.Icono.INICIO),
        BUSCAR(R.id.navigation_search, "Buscar", Marca.Icono.BUSCAR),
        EXPLORAR(R.id.orbit_explore, "Explorar", Marca.Icono.EXPLORAR),
        ULTIMO(R.id.orbit_charts, "Lo último", Marca.Icono.ULTIMO),
        LISTA(R.id.navigation_library, "Mi lista", Marca.Icono.LISTA),
        DESCARGAS(R.id.navigation_downloads, "Descargas", Marca.Icono.DESCARGAS),
        AJUSTES(R.id.navigation_settings, "Ajustes", Marca.Icono.AJUSTES),
    }

    var alElegir: (Lugar) -> Unit = {}

    /** Atrás con el menú abierto. Devuelve true si la pantalla ya se encargó. */
    var alSalir: () -> Boolean = { false }

    /** Dónde está la persona; null esconde el menú (reproductor). */
    var lugar: Lugar? = null
        set(v) {
            if (field == v) return
            field = v
            if (v == null) cierra(false)
            invalidate()
        }

    var abierto = false
        private set
    private var i = 0
    private var desde = 0L
    private var previo: WeakReference<View>? = null

    private val letra = Marca.pluma(c, 500, 44f)
    private val fondo = Marca.relleno(Marca.NEGRO)
    private val barra = Marca.relleno(Marca.TINTA)
    private val caja = RectF()
    private val tenue = (0x80 shl 24) or (Marca.TINTA and 0xFFFFFF)

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        tag = c.getString(R.string.tv_no_focus_tag)
        setTag(R.id.orbit_card, true)
        contentDescription = "Menú"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (android.os.Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
    }

    private fun actividad() = generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
        .firstOrNull { it is ComponentActivity } as? ComponentActivity

    fun abre(quien: View?, en: Lugar? = lugar) {
        if (abierto || lugar == null) return
        previo = quien?.let { WeakReference(it) }
        i = (en ?: Lugar.INICIO).ordinal
        abierto = true
        desde = SystemClock.uptimeMillis()
        isFocusable = true
        isFocusableInTouchMode = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        nombra()
        requestFocus()
        actividad()?.attachBackPressedCallback(ATRAS) { if (!alSalir()) cierra(true) }
        invalidate()
    }

    fun cierra(devuelve: Boolean) {
        if (!abierto) return
        abierto = false
        actividad()?.detachBackPressedCallback(ATRAS)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val v = previo?.get()
        previo = null
        if (devuelve && v != null && v.isAttachedToWindow) v.requestFocus()
        isFocusable = false
        isFocusableInTouchMode = false
        invalidate()
    }

    private fun nombra() {
        contentDescription = Lugar.entries[i].nombre
    }

    private fun mueve(d: Int): Boolean {
        val n = (i + d).coerceIn(0, Lugar.entries.size - 1)
        if (n != i) {
            i = n
            nombra()
            playSoundEffect(if (d > 0) SoundEffectConstants.NAVIGATION_DOWN else SoundEffectConstants.NAVIGATION_UP)
            invalidate()
        }
        return true
    }

    override fun onKeyDown(codigo: Int, e: KeyEvent): Boolean {
        if (!abierto) return super.onKeyDown(codigo, e)
        return when (codigo) {
            KeyEvent.KEYCODE_DPAD_DOWN -> mueve(1)
            KeyEvent.KEYCODE_DPAD_UP -> mueve(-1)
            KeyEvent.KEYCODE_DPAD_LEFT -> true
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                cierra(true)
                true
            }

            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount == 0) {
                    playSoundEffect(SoundEffectConstants.CLICK)
                    val l = Lugar.entries[i]
                    // Al mismo sitio solo se cierra; a otro, la pantalla nueva pone su foco.
                    cierra(l == lugar)
                    alElegir(l)
                }
                true
            }

            else -> super.onKeyDown(codigo, e)
        }
    }

    override fun onKeyUp(codigo: Int, e: KeyEvent): Boolean = when (codigo) {
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> true
        else -> super.onKeyUp(codigo, e)
    }

    override fun onFocusChanged(gana: Boolean, direccion: Int, previo: Rect?) {
        super.onFocusChanged(gana, direccion, previo)
        // Si otra cosa se queda con el foco, el menú no puede seguir abierto a medias.
        if (!gana && abierto) post { if (abierto && !hasFocus()) cierra(false) }
    }

    override fun onDraw(l: Canvas) {
        super.onDraw(l)
        val aqui = lugar ?: return
        val k = width / Marca.ANCHO
        val n = l.save()
        l.scale(k, k)
        if (!abierto) {
            Marca.simbolo(l, 69f, 58f, 38f, 66f)
            Lugar.entries.forEachIndexed { j, x ->
                Marca.icono(l, x.icono, 67f, 196f + j * 90f, 42f, if (x == aqui) Marca.TINTA else tenue)
            }
        } else {
            val t = min(1f, (SystemClock.uptimeMillis() - desde) / 130f)
            val h = height / k
            fondo.alpha = (158 * t).toInt()
            l.drawRect(0f, 0f, Marca.ANCHO, h, fondo)
            fondo.alpha = 255
            val corre = -(1f - t) * (1f - t) * 70f
            l.drawRect(0f, 0f, 590f + corre, h, fondo)
            l.translate(corre, 0f)
            Marca.nombre(l, 66f, 58f, 74f)
            Lugar.entries.forEachIndexed { j, x ->
                val y = 190f + j * 100f
                val color = if (j == i) Marca.NEGRO else Marca.TINTA
                if (j == i) {
                    caja.set(40f, y, 550f, y + 100f)
                    l.drawRoundRect(caja, 10f, 10f, barra)
                }
                Marca.icono(l, x.icono, 67f, y + 29f, 42f, color)
                letra.color = color
                l.drawText(x.nombre, 144f, y + Marca.base(100f, 44f), letra)
            }
            if (t < 1f) postInvalidateOnAnimation()
        }
        l.restoreToCount(n)
    }

    private companion object {
        const val ATRAS = "MenuOrion"
    }
}
