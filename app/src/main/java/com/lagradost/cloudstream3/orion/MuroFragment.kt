package com.lagradost.cloudstream3.orion

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.utils.AppContextUtils.filterVideoProviders
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import com.lagradost.cloudstream3.utils.Coroutines.main
import kotlinx.coroutines.launch

/** Todo lo que existe y todo lo que hay en los sitios. */
class ExplorarFragment : MuroFragment("explorar")

/** Lo más visto y lo más nuevo. */
class UltimoFragment : MuroFragment("ultimo")

/** Lo que la persona guardó. */
class MiListaFragment : MuroFragment("lista")

abstract class MuroFragment(private val pantalla: String) : Fragment() {
    private lateinit var modelo: MuroModelo
    private var vista: MuroView? = null
    private var pestanas: List<Pestana> = emptyList()
    private var i = 0
    private var actual: Catalogo? = null

    private val lugar get() = modelo.lugar(pantalla)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val a = requireActivity()
        modelo = ViewModelProvider(a)[MuroModelo::class.java]
        val app = a.applicationContext
        modelo.sitios = { app.filterVideoProviders() }
        return MuroView(inflater.context).also {
            it.manos = manos
            vista = it
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        arma()
        if (pantalla == "ultimo") viewLifecycleOwner.lifecycleScope.launch {
            Guia.abre(requireContext())
            launch { Guia.renueva() }
            // Las listas entran apenas llegan. A quien ya está entre las carátulas no se le cambia la pestaña.
            Guia.listas.collect {
                if (modelo.ultimo().map { it.clave } == pestanas.map { it.clave }) return@collect
                if (lugar.enMuro) pestanas.getOrNull(i)?.let { lugar.pestana = it.clave }
                arma()
            }
        }
        // Al volver el internet sigue donde iba, sin que nadie tenga que oprimir nada.
        Internet.mira(requireContext())
        viewLifecycleOwner.lifecycleScope.launch {
            Internet.hay.collect { hay -> if (hay) actual?.takeIf { it.fallo }?.let { modelo.mas(it) } }
        }
        view.requestFocus()
    }

    private fun arma() {
        pestanas = when (pantalla) {
            "explorar" -> modelo.explorar()
            "ultimo" -> modelo.ultimo()
            else -> modelo.miLista()
        }
        i = pestanas.indexOfFirst { it.clave == lugar.pestana }.coerceAtLeast(0)
        pon(if (lugar.enMuro) MuroView.Zona.MURO else vista?.zona ?: MuroView.Zona.PESTANAS)
    }

    private fun sub(p: Pestana) = p.subs.indexOf(lugar.sub[p.clave]).coerceAtLeast(0)

    private fun pon(z: MuroView.Zona) {
        val v = vista ?: return
        val p = pestanas[i]
        val s = sub(p)
        actual?.alCambiar = null
        val c = modelo.catalogo(pantalla, p, s)
        actual = c
        c.alCambiar = { vista?.crecio() }
        v.pon(
            MuroView.Cabecera(
                pestanas.map { it.nombre }, i, if (pantalla == "explorar") pestanas.indexOfFirst { it.clave == "genero" } else -1,
                p.subs, s, if (p.subs.isEmpty()) p.nota else ""
            ), c, z
        )
        // Una lista que quedó vacía no tiene carátulas donde pararse: Atrás tiene que salir.
        lugar.enMuro = v.zona == MuroView.Zona.MURO
        atiendeAtras()
        if (c.tarjetas.isEmpty()) modelo.mas(c)
    }

    private val manos = object : MuroView.Manos {
        override fun abre(t: Tarjeta) {
            Abrir.tarjeta(activity as? MainActivity ?: return, vista ?: return, t)
        }

        override fun menu() {
            (activity as? MainActivity)?.abreMenu(vista)
        }

        override fun cambia(pestana: Int, sub: Int) {
            i = pestana
            val p = pestanas[i]
            lugar.pestana = p.clave
            p.subs.getOrNull(sub)?.let { lugar.sub[p.clave] = it }
            pon(vista?.zona ?: MuroView.Zona.PESTANAS)
        }

        /** En un sitio, OK deja escoger una sola de sus secciones. */
        override fun pulsa(pestana: Int, sub: Int): Boolean {
            val a = activity ?: return false
            val p = pestanas[pestana]
            if (p.clave != "sitio" || vista?.zona != MuroView.Zona.SUBS) return false
            val s = modelo.secciones(sub)
            if (s.size < 2) return false
            val k = "sitio/${p.subs[sub]}"
            val hoy = lugar.seccion[k]
            fun escoge(n: Int?) {
                if (n == null) lugar.seccion.remove(k) else lugar.seccion[k] = n
                pon(MuroView.Zona.SUBS)
            }
            Hoja(a, p.subs[sub], listOf(Hoja.Opcion("Todo su catálogo", marcada = hoy == null) { escoge(null) }) +
                s.mapIndexed { n, t -> Hoja.Opcion(t.ifBlank { "Portada" }, marcada = hoy == n) { escoge(n) } },
                inicial = (hoy ?: -1) + 1).muestra()
            return true
        }

        override fun mas() {
            actual?.let { modelo.mas(it) }
        }

        override fun reintenta() = mas()

        override fun miran(l: List<Tarjeta>) = modelo.confirma(l) { vista?.supo() }

        override fun zona(z: MuroView.Zona) {
            lugar.enMuro = z == MuroView.Zona.MURO
            atiendeAtras()
        }
    }

    /** Atrás desde las carátulas vuelve arriba; desde las pestañas sale a Inicio. */
    private fun atiendeAtras() {
        val a = activity ?: return
        if (lugar.enMuro && isResumed) a.attachBackPressedCallback(ATRAS) { vista?.sube() }
        else a.detachBackPressedCallback(ATRAS)
    }

    /** Los sitios terminan de cargar un momento después de abrir la aplicación. */
    @Suppress("UNUSED_PARAMETER")
    private fun recarga(aFuerza: Boolean) {
        main {
            if (view == null) return@main
            modelo.hayMasSitios()
            if (pantalla == "explorar") arma()
            actual?.let { modelo.mas(it) }
        }
    }

    override fun onResume() {
        super.onResume()
        afterPluginsLoadedEvent += ::recarga
        vista?.requestFocus()
        atiendeAtras()
        // El aviso pudo llegar mientras se estaba en otra pantalla.
        recarga(false)
    }

    override fun onPause() {
        afterPluginsLoadedEvent -= ::recarga
        activity?.detachBackPressedCallback(ATRAS)
        super.onPause()
    }

    override fun onDestroyView() {
        actual?.alCambiar = null
        actual = null
        vista = null
        super.onDestroyView()
    }

    private companion object {
        const val ATRAS = "MuroFragment"
    }
}
