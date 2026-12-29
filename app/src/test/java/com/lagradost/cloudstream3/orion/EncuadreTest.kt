package com.lagradost.cloudstream3.orion

import com.lagradost.cloudstream3.ui.player.PlayerResize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** El botón Pantalla: las franjas negras que vienen pegadas en el video se miden y se quitan. */
class EncuadreTest {
    private val w = 320
    private val h = 180
    private fun cuadro(luz: (Int, Int) -> Int) = IntArray(w * h) { luz(it % w, it / w) }

    @Test
    fun `Digger trae franjas a los lados y se miden`() {
        // En el televisor: 1280 de ancho, con imagen de la columna 100 a la 1181.
        val m = Marco.mide(cuadro { x, _ -> if (x in 25..294) 90 else 3 }, w, h)!!
        assertEquals(25f / w, m.izquierda, .004f)
        assertEquals(295f / w, m.derecha, .004f)
        assertEquals(0f, m.arriba, 0f)
        val (x, y) = Marco.ajuste(PlayerResize.Fill, m, 1920f, 1080f, 1920f, 1080f)
        assertEquals(1.19f, x, .02f)
        assertEquals(1f, y, 0f)
        // Acercada no deforma: crece igual a lo ancho y a lo alto.
        val (a, b) = Marco.ajuste(PlayerResize.Zoom, m, 1920f, 1080f, 1920f, 1080f)
        assertEquals(a, b, 0f)
        assertEquals(1.19f, a, .02f)
    }

    @Test
    fun `franjas arriba y abajo`() {
        val m = Marco.mide(cuadro { _, y -> if (y in 23..156) 120 else 0 }, w, h)!!
        assertEquals(23f / h, m.arriba, .006f)
        assertEquals(0f, m.izquierda, 0f)
        val (x, y) = Marco.ajuste(PlayerResize.Fill, m, 1920f, 1080f, 1920f, 1080f)
        assertEquals(1f, x, 0f)
        assertEquals(1.35f, y, .02f)
    }

    @Test
    fun `una escena oscura no se confunde con franjas`() {
        assertNull(Marco.mide(cuadro { _, _ -> 6 }, w, h))
        // Una sombra que se va aclarando desde los dos lados.
        assertNull(Marco.mide(cuadro { x, _ -> minOf(x, w - 1 - x) / 3 }, w, h))
        // La mitad izquierda en sombra y la derecha con luz.
        assertNull(Marco.mide(cuadro { x, _ -> if (x < 90) 5 else 100 }, w, h))
    }

    @Test
    fun `si alguna vez hubo imagen ahi, no es franja`() {
        val estrecho = Marco(.2f, 0f, .8f, 1f)
        val ancho = Marco(.08f, 0f, .92f, 1f)
        assertEquals(ancho, estrecho.junto(ancho))
    }

    @Test
    fun `una imagen completa no se toca`() {
        val m = Marco.mide(cuadro { x, y -> 60 + (x + y) % 80 }, w, h)!!
        assertTrue(m.entero)
    }

    @Test
    fun `el logotipo del sitio dentro de la franja no la vuelve imagen`() {
        val m = Marco.mide(cuadro { x, y -> if (x in 25..294) 90 else if (x in 5..18 && y in 4..8) 200 else 3 }, w, h)!!
        assertEquals(25f / w, m.izquierda, .004f)
    }

    @Test
    fun `normal no agranda nada`() {
        assertEquals(1f to 1f, Marco.ajuste(PlayerResize.Fit, Marco(.1f, 0f, .9f, 1f), 1920f, 1080f, 1920f, 1080f))
    }
}
