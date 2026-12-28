package com.lagradost.cloudstream3.orion

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.MainActivity.Companion.afterPluginsLoadedEvent
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.search.SearchFragment
import com.lagradost.cloudstream3.utils.AppContextUtils.filterVideoProviders
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.attachBackPressedCallback
import com.lagradost.cloudstream3.utils.BackPressedCallbackHelper.detachBackPressedCallback
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import kotlinx.coroutines.launch

/** Buscar en el televisor. */
class BuscarFragment : Fragment() {
    private lateinit var modelo: BuscarModelo
    private var vista: BuscarView? = null
    private var enResultados = false

    private val oido = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { modelo.escribe(it.lowercase()) }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        modelo = ViewModelProvider(this)[BuscarModelo::class.java]
        val app = requireActivity().applicationContext
        modelo.sitios = { app.filterVideoProviders() }
        return BuscarView(inflater.context).also { v ->
            v.conVoz = SpeechRecognizer.isRecognitionAvailable(app)
            v.manos = manos
            vista = v
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        vista?.conecta(modelo)
        val pedido = arguments?.getString(SearchFragment.SEARCH_QUERY)?.takeIf { it.isNotBlank() } ?: MainActivity.nextSearchQuery
        if (!pedido.isNullOrBlank()) {
            arguments?.remove(SearchFragment.SEARCH_QUERY)
            MainActivity.nextSearchQuery = null
            modelo.escribe(pedido)
        }
        viewLifecycleOwner.lifecycleScope.launch {
            Guia.abre(requireContext())
            Guia.listas.collect { modelo.sugiere() }
        }
        view.requestFocus()
    }

    private val manos = object : BuscarView.Manos {
        override fun abre(t: Tarjeta) {
            Abrir.tarjeta(activity as? MainActivity ?: return, vista ?: return, t)
        }

        override fun menu() {
            (activity as? MainActivity)?.abreMenu(vista)
        }

        override fun voz() {
            try {
                oido.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-CO")
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Di el nombre de la película o la serie")
                })
            } catch (t: Throwable) {
                logError(t)
            }
        }

        override fun enResultados(si: Boolean) {
            enResultados = si
            atiendeAtras()
        }
    }

    private fun atiendeAtras() {
        val a = activity ?: return
        if (enResultados && isResumed) a.attachBackPressedCallback(ATRAS) { vista?.alTeclado() }
        else a.detachBackPressedCallback(ATRAS)
    }

    /** Los sitios terminan de cargar un momento después de abrir la aplicación. */
    @Suppress("UNUSED_PARAMETER")
    private fun recarga(aFuerza: Boolean) {
        main { if (view != null) modelo.hayMasSitios() }
    }

    override fun onResume() {
        super.onResume()
        afterPluginsLoadedEvent += ::recarga
        vista?.requestFocus()
        atiendeAtras()
    }

    override fun onPause() {
        afterPluginsLoadedEvent -= ::recarga
        activity?.detachBackPressedCallback(ATRAS)
        super.onPause()
    }

    override fun onDestroyView() {
        modelo.alCambiar = null
        vista = null
        super.onDestroyView()
    }

    companion object {
        private const val ATRAS = "BuscarFragment"

        /** Abre Buscar con algo ya escrito; Atrás vuelve a donde se estaba. */
        fun con(a: Activity?, texto: String) {
            a.navigate(R.id.navigation_search, Bundle().apply { putString(SearchFragment.SEARCH_QUERY, texto) })
        }
    }
}
