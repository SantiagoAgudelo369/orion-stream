package com.lagradost.cloudstream3.orion

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.ui.result.getWatchProgress
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/** Cómo se llama cada episodio y cuánto le falta, igual en la ficha y dentro del reproductor. */
internal object Episodios {
    /** «Capítulo 01», «Episodio 3», «1x04»: no es un nombre. */
    private val SUELTO = Regex("(episodio|capitulo|episode|parte|cap|ep|e|t ?\\d+ e|\\d+ ?x) ?\\d+|\\d{1,3}")

    /** Lo que la guía sabe de cada temporada, por serie. Lo deja la ficha, que es la que sabe cuál es. */
    private val deLaGuia = ConcurrentHashMap<String, Map<Int, Guia.Capitulo>>()

    /** Sube cada vez que llegan nombres: el reproductor pudo abrirse antes. */
    val llegaron = MutableStateFlow(0)

    fun guarda(serie: Int, temporada: Int, c: Map<Int, Guia.Capitulo>) {
        deLaGuia["$serie/$temporada"] = c
        llegaron.value++
    }

    private fun capitulo(e: ResultEpisode) = deLaGuia["${e.parentId}/${e.season ?: 1}"]?.get(e.episode)

    /** El nombre de verdad, o null si nadie lo sabe. */
    fun nombre(e: ResultEpisode): String? = listOf(e.name, capitulo(e)?.nombre)
        .firstNotNullOfOrNull { n -> n?.trim()?.takeIf { it.isNotEmpty() && !SUELTO.matches(Frases.normal(it)) } }

    fun renglon(e: ResultEpisode, palabra: String = "Episodio"): Renglon {
        val de = capitulo(e)
        val visto = e.videoWatchState == VideoWatchState.Watched || (e.duration > 0 && e.getWatchProgress() >= .95f)
        val avance = if (visto || e.duration <= 0) 0f else e.position.toFloat() / e.duration
        val dato = when {
            visto -> "Visto"
            avance > .01f -> "Quedan " + Frases.duracion(((e.duration - e.position) / 60_000f).roundToInt().coerceAtLeast(1))
            (e.runTime ?: 0) >= 60 -> Frases.duracion(e.runTime!! / 60)
            de != null && de.minutos > 0 -> Frases.duracion(de.minutos)
            else -> ""
        }
        return Renglon(
            "e:${e.id}", if (e.episode > 0) "${e.episode}" else "", nombre(e) ?: "$palabra ${e.episode}", dato,
            if (avance > .01f) avance else 0f, e.description?.html()?.toString()?.trim().orEmpty().ifEmpty { de?.resena.orEmpty() }
        )
    }

    /** La lista que se abre encima de la película. */
    class Lista(
        private val todos: List<ResultEpisode>,
        private val actual: Int,
        private val alEscoger: (Int) -> Unit,
    ) : RecyclerView.Adapter<Lista.Fila>() {
        class Fila(v: View) : RecyclerView.ViewHolder(v) {
            val numero: TextView = v.findViewById(R.id.orion_rep_ep_numero)
            val nombre: TextView = v.findViewById(R.id.orion_rep_ep_nombre)
            val dato: TextView = v.findViewById(R.id.orion_rep_ep_dato)
        }

        override fun getItemCount() = todos.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Fila(LayoutInflater.from(parent.context).inflate(R.layout.orion_rep_episodio, parent, false))

        override fun onBindViewHolder(holder: Fila, position: Int) {
            val e = todos[position]
            // Lo que se vio desde que se abrió la serie no está en la lista que recibe el reproductor.
            val va = DataStoreHelper.getViewPos(e.id)
            val r = renglon(if (va == null) e else e.copy(position = va.position, duration = va.duration))
            holder.numero.text = r.uno
            holder.nombre.text = r.dos
            holder.dato.text = if (position == actual) "Aquí vas" else r.tres
            holder.itemView.setOnClickListener {
                holder.bindingAdapterPosition.takeIf { it != RecyclerView.NO_POSITION }?.let(alEscoger)
            }
        }
    }
}
