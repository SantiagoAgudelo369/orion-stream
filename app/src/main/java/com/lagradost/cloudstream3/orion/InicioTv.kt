package com.lagradost.cloudstream3.orion

import androidx.core.view.isVisible
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.FragmentHomeBinding
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.ui.home.HomeFragment
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_LOAD
import com.lagradost.cloudstream3.ui.search.SEARCH_ACTION_PLAY_FILE
import com.lagradost.cloudstream3.ui.search.SearchClickCallback
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import kotlinx.coroutines.launch

/** Conecta la pantalla de Inicio del televisor con los datos de la aplicación. */
internal object InicioTv {
    fun monta(p: HomeFragment, b: FragmentHomeBinding, home: HomeViewModel, alCargar: (Map<String, HomeViewModel.ExpandableHomepageList>) -> Unit) {
        val a = p.activity as? MainActivity ?: return
        val vista = b.root.findViewById<InicioView>(R.id.orion_inicio) ?: return
        listOf(
            b.homeLoading, b.homeLoadingError, b.homeMasterRecycler, b.homeApiHolder, b.homeApiFab, b.homeRandom
        ).forEach { it.isVisible = false }
        b.homeClock.isVisible = PreferenceManager.getDefaultSharedPreferences(a)
            .getBoolean(a.getString(R.string.tv_layout_clock_key), false)
        val modelo = ViewModelProvider(a)[InicioModelo::class.java]
        vista.manos = object : InicioView.Manos {
            override fun abre(fila: Fila, t: Tarjeta) = Abrir.tarjeta(a, vista, t)
            override fun menu() = a.abreMenu(vista)
            override fun masDe(nombre: String) {
                home.expand(nombre)
            }

            override fun reintenta() {
                modelo.renueva()
                modelo.guardado()
                // Volver a intentar no es escoger ese sitio: con fromUI quedaba fijo como único.
                home.loadAndCancel(DataStoreHelper.currentHomePage, forceReload = true)
            }

            override fun opciones(fila: Fila, t: Tarjeta) {
                val carta = t.carta
                val r = t.retoma
                val l = ArrayList<Hoja.Opcion>()
                if (r != null) l += Hoja.Opcion("Seguir viendo") { Abrir.tarjeta(a, vista, t) }
                l += Hoja.Opcion("Ver la ficha") {
                    if (carta != null) Abrir.carta(vista, carta, t.obra, SEARCH_ACTION_LOAD) else Abrir.tarjeta(a, vista, t)
                }
                t.obra?.takeIf { !it.soloNombre }?.let { o ->
                    l += Hoja.Opcion("Reseña, reparto y más") { Informacion(a, o, null, abre = { otra -> Abrir.obra(a, otra) }).muestra() }
                }
                if (r != null) l += Hoja.Opcion("Quitar de Seguir viendo") {
                    modelo.iguales(t).forEach { DataStoreHelper.removeLastWatched(it.retoma?.parentId) }
                    modelo.guardado()
                    home.reloadStored()
                }
                Hoja(a, t.obra?.titulo ?: t.nombre, l).muestra()
            }
        }
        vista.isVisible = true
        vista.conecta(modelo)
        p.observe(modelo.filas) { vista.pon(it) }
        p.observe(home.page) { r ->
            if (r is Resource.Success) {
                modelo.deSitios(r.value)
                alCargar(r.value)
            }
        }
        modelo.arranca(a)
        p.viewLifecycleOwner.lifecycleScope.launch {
            var falto = false
            Internet.hay.collect { hay ->
                if (!hay) falto = true
                else if (falto) {
                    falto = false
                    // Volvió el internet: si Inicio quedó a medias se arma solo.
                    if (modelo.filas.value.isNullOrEmpty() || home.page.value !is Resource.Success) vista.manos?.reintenta()
                    else modelo.renueva()
                }
            }
        }
        vista.requestFocus()
    }
}

/** Todo lo que abre un título pasa por aquí. */
internal object Abrir {
    private val obras = android.util.LruCache<String, Obra>(80)

    fun recuerda(k: String, o: Obra) {
        obras.put(k, o)
    }

    fun obraDe(k: String?): Obra? = k?.takeIf { it.isNotEmpty() }?.let { obras[it] ?: Guia.guardada(it) }

    fun tarjeta(a: MainActivity, vista: android.view.View, t: Tarjeta) {
        val carta = t.carta
        val obra = t.obra
        when {
            carta != null -> carta(vista, carta, obra, if (t.retoma != null) SEARCH_ACTION_PLAY_FILE else SEARCH_ACTION_LOAD)
            obra != null -> obra(a, obra)
        }
    }

    fun carta(
        vista: android.view.View, carta: com.lagradost.cloudstream3.SearchResponse, obra: Obra?,
        accion: Int = SEARCH_ACTION_LOAD
    ) {
        if (obra != null) recuerda(carta.url, obra)
        com.lagradost.cloudstream3.ui.search.SearchHelper.handleSearchClickCallback(
            SearchClickCallback(accion, vista, 0, carta)
        )
    }

    fun obra(a: MainActivity, obra: Obra) {
        recuerda(obra.clave, obra)
        val datos = com.lagradost.cloudstream3.ui.result.ResultFragment.newInstance("", "", obra.titulo)
        datos.putString(FichaFragment.OBRA, obra.clave)
        a.navigate(R.id.global_to_navigation_ficha, datos)
    }
}
