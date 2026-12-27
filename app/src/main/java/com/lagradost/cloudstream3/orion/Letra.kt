package com.lagradost.cloudstream3.orion

import android.content.Context
import android.content.res.Configuration
import android.view.ContextThemeWrapper
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.Globals.updateTv

/**
 * Letra más grande en Ajustes, Descargas, los avisos y el reproductor, pensada para leerse desde lejos en
 * un televisor de 32 pulgadas. Las pantallas de Orión ya traen su propia medida.
 *
 * Se llama en attachBaseContext, antes de que la pantalla lea sus recursos.
 */
internal object Letra {
    private const val CUANTO = 1.25f

    fun agranda(pantalla: ContextThemeWrapper, base: Context) {
        base.updateTv()
        if (!isLayout(TV)) return
        val suya = base.resources.configuration.fontScale.takeIf { it > 0f } ?: 1f
        pantalla.applyOverrideConfiguration(Configuration().apply { fontScale = maxOf(suya, CUANTO) })
    }
}
