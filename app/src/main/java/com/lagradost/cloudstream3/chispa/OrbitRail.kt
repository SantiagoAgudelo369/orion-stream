package com.lagradost.cloudstream3.chispa

import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.navigationrail.NavigationRailView
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.home.HomeChildItemAdapter
import com.lagradost.cloudstream3.ui.home.HomeFragment.Companion.loadHomepageList
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.result.workKeyOfSearch
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import com.lagradost.cloudstream3.ui.quicksearch.QuickSearchFragment

/** The Material rail owns all key events. Labels float above the catalog, so
 * moving in/out of the rail doesn't resize the rows or invalidate image sizes. */
internal object OrbitRail {
    private val ink = 0xff0a1422.toInt()
    private val mint = 0xff72f4d7.toInt()
    private val light = 0xffe2ecf7.toInt()
    private fun box(fill:Int, radius:Int) = GradientDrawable().apply {
        cornerRadius = radius.toPx.toFloat()
        setColor(fill)
    }
    private val slots = linkedMapOf(
        R.id.navigation_home to "Inicio",
        R.id.navigation_search to "Buscar",
        R.id.orbit_explore to "Explorar",
        R.id.orbit_charts to "Lo último",
        R.id.navigation_library to "Mi lista",
        R.id.navigation_downloads to "Descargas",
        R.id.navigation_settings to "Ajustes"
    )

    fun install(a:MainActivity, rail:NavigationRailView) {
        val root = a.findViewById<ViewGroup>(R.id.homeRoot) ?: return
        if (rail.findViewById<View>(R.id.orbit_explore) == null) return
        val drawer = FrameLayout(a).apply {
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(ink,ink,ink,ink,ink,ink,ink,ink,0xc409111e.toInt(),0x55070910))
            visibility = View.INVISIBLE
            elevation = 6.toPx.toFloat()
        }
        root.addView(drawer, FrameLayout.LayoutParams(200.toPx, -1, Gravity.START))
        val wordmark = android.widget.ImageView(a).apply {
            setImageResource(R.drawable.orion_wordmark)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        drawer.addView(wordmark,FrameLayout.LayoutParams(127.toPx,47.toPx).apply { topMargin=10.toPx })
        val buttons = slots.mapNotNull { (id,name) ->
            val view = rail.findViewById<View>(id) ?: return@mapNotNull null
            view.contentDescription = name
            val label = TextView(a).apply {
                text = name
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                textSize = 16f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12.toPx,0,0,0)
                setTextColor(light)
            }
            drawer.addView(label, FrameLayout.LayoutParams(140.toPx,39.toPx))
            view to label
        }
        buttons.forEachIndexed { n, pair ->
            val v = pair.first
            v.nextFocusUpId = buttons.getOrNull(n-1)?.first?.id ?: v.id
            v.nextFocusDownId = buttons.getOrNull(n+1)?.first?.id ?: v.id
        }
        val xy = IntArray(2)
        val origin = IntArray(2)
        // The icon remains selected even when the text panel folds back.
        val tuck = Runnable { if (rail.findFocus()?.id == R.id.navigation_home) drawer.visibility = View.INVISIBLE }
        fun paint() {
            drawer.removeCallbacks(tuck)
            val active = rail.findFocus()
            if (active == null || !rail.isShown || rail.width == 0) {
                drawer.visibility = View.INVISIBLE
                return
            }
            root.getLocationInWindow(origin)
            rail.getLocationInWindow(xy)
            drawer.translationX = (xy[0]-origin[0]+rail.width-1).toFloat()
            buttons.firstOrNull()?.first?.getLocationInWindow(xy)
            wordmark.visibility = if (xy[1]-origin[1]>57.toPx) View.VISIBLE else View.GONE
            buttons.forEach { (btn,label) ->
                btn.getLocationInWindow(xy)
                label.visibility = if (btn.isShown) View.VISIBLE else View.INVISIBLE
                label.translationY = (xy[1]-origin[1])+(btn.height-39.toPx)/2f
                label.background = if (btn.hasFocus()) box(mint,11) else null
                label.setTextColor(if (btn.hasFocus()) ink else light)
            }
            drawer.visibility = View.VISIBLE
            if (active.id == R.id.navigation_home) drawer.postDelayed(tuck,2000L)
        }
        rail.viewTreeObserver.addOnGlobalFocusChangeListener { prev, now ->
            if (buttons.any { it.first === prev || it.first === now } || drawer.visibility == View.VISIBLE) paint()
        }
        rail.addOnLayoutChangeListener { _,_,_,_,_,_,_,_,_ -> paint() }
        rail.post { paint() }
    }
    private fun choices(a:MainActivity, title:String, rows:List<Pair<String,()->Unit>>, note:String) {
        val sheet = Dialog(a)
        sheet.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val page = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.toPx,18.toPx,18.toPx,14.toPx)
            background = box(ink,18)
        }
        page.addView(TextView(a).apply {
            text = title
            textSize = 24f
            setTextColor(light)
            setTypeface(typeface,Typeface.BOLD)
            setPadding(10.toPx,0,0,12.toPx)
        })
        val options = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL }
        rows.forEach { (name, action) ->
            options.addView(TextView(a).apply {
                text = name
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
                textSize = 16f
                setTextColor(light)
                isFocusable = true
                gravity = Gravity.CENTER_VERTICAL
                setPadding(12.toPx,0,10.toPx,0)
                setOnFocusChangeListener { v,on ->
                    v.background = if (on) box(mint,11) else null
                    setTextColor(if (on) ink else light)
                }
                setOnClickListener {
                    sheet.dismiss()
                    action()
                }
            }, LinearLayout.LayoutParams(-1,45.toPx))
        }
        page.addView(ScrollView(a).apply { addView(options) },
            LinearLayout.LayoutParams(-1, minOf(rows.size,6)*45.toPx))
        page.addView(TextView(a).apply {
            text = note
            textSize = 12f
            setTextColor(0xffabc1d4.toInt())
            setPadding(10.toPx,14.toPx,8.toPx,4.toPx)
        })
        sheet.setContentView(page)
        sheet.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.START or Gravity.CENTER_VERTICAL)
            setDimAmount(0.64f)
            setLayout(minOf(390.toPx,a.resources.displayMetrics.widthPixels),-2)
        }
        sheet.show()
        options.getChildAt(0)?.requestFocus()
    }
    fun select(a:MainActivity, id:Int): Boolean {
        if (id == R.id.orbit_charts) {
            val groups=OrbitGuide.lists()
            if (groups.isEmpty()) {
                android.widget.Toast.makeText(a,"Actualizando las listas de Colombia…",android.widget.Toast.LENGTH_SHORT).show()
                androidx.lifecycle.ViewModelProvider(a)[HomeViewModel::class.java].refreshOrbit()
                return true
            }
            val actions=groups.map { group ->
                group.title to {
                    val entries=group.items.map { x ->
                        val prefix=if(x.rank>0) "%02d   ".format(x.rank) else x.date.drop(5).split("-").reversed().joinToString("/")+"   "
                        (prefix+x.title) to {
                            QuickSearchFragment.pushSearch(a,x.title.replace(Regex(""": (Season [0-9]+|Limited Series|Part [0-9]+)$"""),""))
                        }
                    }
                    choices(a, group.title,entries,if(group.items.first().rank>0)
                        "Top 10 semanal de Netflix Colombia  ·  OK para buscar" else
                        "TMDB  ·  Estrenos de los últimos 90 días con suscripción en Colombia según JustWatch  ·  OK para buscar")
                }
            }
            choices(a,"Lo último en Colombia",actions,"Netflix publica su Top 10 semanal. Cine y series recientes se ordenan por fecha de estreno.")
            return true
        }
        if (id != R.id.orbit_explore) return false
        val model = ViewModelProvider(a)[HomeViewModel::class.java]
        val sections = (model.page.value as? Resource.Success)?.value?.values.orEmpty()
        val catalog = sections.asSequence().flatMap { it.list.list.asSequence() }
            .filter { it.type != TvType.Live && it.type != TvType.NSFW }
            .distinctBy { workKeyOfSearch(it) }.toList()
        val options = mutableListOf<Pair<String,()->Unit>>()
        fun add(name:String, items:List<SearchResponse>) {
            if (items.isEmpty()) return
            options.add(("$name    ·    "+items.size) to {
                val feed = HomeViewModel.ExpandableHomepageList(HomePageList(name,items),1,false)
                if (a.findViewById<View>(R.id.home_master_recycler)?.isShown == true) model.popup(feed)
                else a.loadHomepageList(feed,dismissCallback = {})
            })
        }
        val main = catalog.filterNot { TrendingRanking.esAnime(it.type) }
        add("Películas",main.filter { workTypeClass(it.type) == "movie" })
        add("Series",main.filter { workTypeClass(it.type) == "tv" })
        add("Documentales",main.filter { it.type == TvType.Documentary })
        add("Mejor valoradas",main.mapNotNull { r -> OrbitGuide.stars(r)?.let { r to it } }
            .sortedByDescending { it.second }.map { it.first })
        val platforms = main.groupBy { OrbitGuide.peek(it)?.service }
        platforms.forEach { (service,items) -> if (!service.isNullOrBlank()) add(service,items) }
        add("Anime",catalog.filter { TrendingRanking.esAnime(it.type) })
        if (options.isEmpty()) options.add("Volver al inicio" to {
            a.findViewById<View>(R.id.navigation_home)?.performClick()
        })
        choices(a,"Explorar",options,"Catálogo cargado  ·  Calificaciones de TMDB y del catálogo\nDisponibilidad en Colombia según JustWatch")
        return true
    }
}
