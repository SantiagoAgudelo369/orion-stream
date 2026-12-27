package com.lagradost.cloudstream3.chispa

import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.result.normalizeWorkTitle
import com.lagradost.cloudstream3.ui.result.workTypeClass
import com.lagradost.cloudstream3.ui.result.yearOfSearchResponse
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import kotlin.math.roundToInt

/** Only public metadata. No playback URLs, profile info, session tokens or device history. */
internal object OrbitGuide {
    private const val HOUR = 3600000L
    private val zone = TimeZone.getTimeZone("America/Bogota")
    private fun fmt(pattern:String) = SimpleDateFormat(pattern, Locale.US).apply {
        timeZone = zone
        isLenient = false
    }
    fun day(t:Long = System.currentTimeMillis()):String = fmt("yyyy-MM-dd").format(Date(t))
    data class Fact(val stars:Double?, val service:String?, val until:Long)
    data class Listing(val title:String, val type:String, val aliases:Set<String>, val year:Int?=null,
                       val rating:Double?=null, val rank:Int=0, val date:String="", val service:String?=null)
    data class Shelf(val title:String, val items:List<Listing>, val until:Long)
    @Volatile private var saved = emptyList<Shelf>()
    fun lists() = saved.filter { it.until > System.currentTimeMillis() }
    private val facts = object:LinkedHashMap<String,Fact>(512,0.75f,true) {
        override fun removeEldestEntry(eldest:MutableMap.MutableEntry<String,Fact>?) = size > 640
    }
    private val limit = Semaphore(2)
    private val locks = Array(23) { kotlinx.coroutines.sync.Mutex() }
    private fun key(c:SearchResponse) = c.apiName + "|" + c.url
    private fun type(c:SearchResponse) = when(val t = workTypeClass(c.type)) {
        "documentary" -> "movie"
        "anime", "cartoon" -> "tv"
        else -> t
    }
    fun peek(c:SearchResponse) = synchronized(facts) { facts[key(c)]?.takeIf { it.until > System.currentTimeMillis() } }
    fun stars(c:SearchResponse):Double? = peek(c)?.stars ?: valid(c.score?.toDouble())
    private fun valid(n:Double?):Double? = n?.takeIf { it.isFinite() && it in 1.0..10.0 }
    fun format(n:Double?):String? = valid(n)?.let { (it*10).roundToInt() }?.let { "${it/10}.${it%10}" }
    private fun keep(c:SearchResponse,n:Double?,svc:String?,duration:Long) {
        synchronized(facts) {
            val previous = peek(c)
            facts[key(c)] = Fact(valid(n) ?: previous?.stars,svc ?: previous?.service,System.currentTimeMillis()+duration)
        }
    }
    private suspend fun get(path:String,params:Map<String,String>):JSONObject {
        val data = app.get("https://api.themoviedb.org/3/"+path,
            params=params + TrendingRanking.catalogParams(),cacheTime=120)
        return JSONObject(data.text)
    }
    private fun decode(j:JSONObject,kind:String):Listing? {
        val title = j.optString(if(kind=="tv") "name" else "title").trim()
        if (title.isBlank() || title=="null" || j.optBoolean("adult")) return null
        val date = j.optString(if(kind=="tv") "first_air_date" else "release_date")
        val alt = j.optString(if(kind=="tv") "original_name" else "original_title")
        val names = listOf(title,alt).map { normalizeWorkTitle(it) }.filter { it.isNotBlank() && it!="null" }.toSet()
        val stars = if (j.optInt("vote_count")>0) valid(j.optDouble("vote_average")) else null
        return Listing(title,kind,names,date.take(4).toIntOrNull(),stars,date=date)
    }
    private fun fits(x:Listing, title:String, kind:String,year:Int?):Boolean =
        title.isNotEmpty() && title in x.aliases && x.type==kind && (year==null || x.year==null || x.year==year)

    private val dated = Regex("""\s*\(((?:18|19|20)\d{2})\)\s*$""")
    private fun publicTitles(c:SearchResponse):Pair<List<String>,Int?> {
        // Some providers send both localized and original names with a year suffix.
        val raw=c.name.trim().take(155)
        val match=dated.find(raw)
        val year=yearOfSearchResponse(c)?.takeIf { it>0 } ?: match?.groupValues?.get(1)?.toIntOrNull()
        val names=raw.replace(dated,"").split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
        return names to year
    }

    /** Delay and limit lookups. A recycled view cancels before asking for a network slot. */
    suspend fun resolve(c:SearchResponse):Fact? {
        val kind = type(c)
        if (kind!="movie" && kind!="tv") return peek(c)
        val k = key(c)
        val lock = locks[(k.hashCode() and Int.MAX_VALUE)%locks.size]
        lock.lock()
        try {
            val hit = peek(c)
            if (hit != null && (hit.stars!=null && hit.service!=null || hit.until-System.currentTimeMillis()>2*HOUR)) return hit
            limit.withPermit {
                try {
                    withTimeoutOrNull(6500L) {
                        val (titles,year)=publicTitles(c)
                        val q=titles.lastOrNull()?.take(100) ?: return@withTimeoutOrNull
                        val aliases=titles.map { normalizeWorkTitle(it) }
                        val params=mutableMapOf("query" to q,"include_adult" to "false")
                        if(year!=null) params[if(kind=="movie") "year" else "first_air_date_year"]=year.toString()
                        val arr=get("search/"+kind,params).optJSONArray("results") ?: return@withTimeoutOrNull
                        val candidates = (0 until arr.length()).mapNotNull { i ->
                            val j=arr.optJSONObject(i) ?: return@mapNotNull null
                            val x=decode(j,kind) ?: return@mapNotNull null
                            if (aliases.any { fits(x,it,kind,year) }) x to j.optInt("id") else null
                        }
                        val found=candidates.singleOrNull()
                        if (found==null || found.second<=0) {
                            keep(c,null,null,3*HOUR)
                            return@withTimeoutOrNull
                        }
                        keep(c,found.first.rating,null,HOUR)
                        val provider=get(kind+"/"+found.second+"/watch/providers",emptyMap())
                            .optJSONObject("results")?.optJSONObject("CO")?.optJSONArray("flatrate")
                        val service=(0 until (provider?.length() ?: 0)).mapNotNull { i ->
                            provider?.optJSONObject(i)?.optString("provider_name")?.takeIf { it.isNotBlank() && it!="null" }
                        }.firstOrNull()?.let { short(it) }
                        keep(c,found.first.rating,service,12*HOUR)
                    }
                } catch(e:CancellationException) { throw e } catch(_:Exception) { /* The tile is useful offline. */ }
            }
            return peek(c)
        } finally { lock.unlock() }
    }
    fun short(s:String):String = when {
        s.contains("Prime Video",true) -> "Prime Video"
        s.contains("Apple TV",true) -> "Apple TV"
        s.contains("Disney",true) -> "Disney+"
        s.contains("Netflix",true) -> "Netflix"
        s.contains("HBO",true) || s=="Max" -> "HBO Max"
        s.startsWith("Paramount") -> "Paramount+"
        else -> s.substringBefore(" Amazon Channel").take(17)
    }
    fun isAnime(j:JSONObject):Boolean {
        val ids = j.optJSONArray("genre_ids") ?: return false
        return j.optString("original_language")=="ja" && (0 until ids.length()).any { ids.optInt(it)==16 }
    }
    private suspend fun releases(kind:String):Shelf? {
        val now=System.currentTimeMillis()
        val min=day(now-90*24*HOUR)
        val max=day(now)
        val field=if(kind=="movie") "primary_release_date" else "first_air_date"
        val json=get("discover/"+kind,mapOf("include_adult" to "false","watch_region" to "CO",
            "with_watch_monetization_types" to "flatrate","$field.gte" to min,"$field.lte" to max,
            "sort_by" to "popularity.desc","vote_count.gte" to "1"))
        val arr=json.optJSONArray("results") ?: return null
        val items=(0 until arr.length()).mapNotNull { i ->
            val j=arr.optJSONObject(i) ?: return@mapNotNull null
            if (isAnime(j)) return@mapNotNull null
            decode(j,kind)?.takeIf { it.date in min..max }
        }.sortedByDescending { it.date }
        if (items.isEmpty()) return null
        return Shelf(if(kind=="movie") "Cine reciente" else "Series recientes",items,now+8*HOUR)
    }

    /** El Top 10 publicado: títulos en su puesto (1 a 10) y la semana que mide. */
    data class Semana(val titulos:List<String>, val desde:Long, val hasta:Long)

    /** No generated positions. Reject a login page, an old week and a partial/malformed table. */
    suspend fun semana(path:String):Semana? {
        val doc = app.get("https://www.netflix.com/tudum/top10/colombia/"+path,
            headers=mapOf("Accept-Language" to "en-US"),cacheTime=120).document
        if (!doc.select("h1").text().contains("Colombia",true)) return null
        val week=doc.select("[data-uia=top10-filters-week-select-selected]").text()
        val dates=Regex("""\d{1,2}/\d{1,2}/\d{2,4}""").findAll(week).mapNotNull {
            fmt(if(it.value.substringAfterLast('/').length==4) "M/d/yyyy" else "M/d/yy").parse(it.value)
        }.toList()
        if (dates.size!=2 || dates[1].time-dates[0].time!=6*24*HOUR) return null
        val now=System.currentTimeMillis()
        if (now-dates[1].time !in 0L..11*24*HOUR) return null
        val rows=doc.select("table td[data-uia=top10-table-row-title]").mapNotNull { el ->
            val n=el.select(".rank").text().toIntOrNull() ?: return@mapNotNull null
            val title=el.select("button").text().trim()
            if(title.isEmpty() || title.length>155) null else n to title
        }
        if(rows.map { it.first } != (1..10).toList()) return null
        return Semana(rows.map { it.second },dates[0].time,dates[1].time)
    }
    private val season=Regex(""": (Season [0-9]+|Limited Series|Part [0-9]+)$""")
    fun sinTemporada(title:String)=title.replace(season,"").trim()

    private suspend fun chart(path:String):Shelf? {
        val week=semana(path) ?: return null
        val items=week.titulos.mapIndexed { i,title ->
            Listing(title,if(path=="tv") "tv" else "movie",setOf(normalizeWorkTitle(sinTemporada(title))),rank=i+1,service="Netflix")
        }
        val cat=if(path=="tv") "Series" else "Películas"
        val range=listOf(week.desde,week.hasta).joinToString("–") { fmt("dd/MM").format(Date(it)) }
        return Shelf("$cat · Netflix CO · $range",items,minOf(System.currentTimeMillis()+12*HOUR,week.hasta+11*24*HOUR))
    }
    private val refreshLock=kotlinx.coroutines.sync.Mutex()
    @Volatile private var lastUpdate=0L
    suspend fun refresh() = withContext(Dispatchers.IO) {
        if (!refreshLock.tryLock()) return@withContext
        try {
            if(System.currentTimeMillis()-lastUpdate in 1L..2*HOUR) return@withContext
            val old=lists()
            val limits=Semaphore(2)
            val jobs = listOf("films","tv","movie-new","tv-new").map { path ->
                async {
                    limits.withPermit {
                        try {
                            withTimeoutOrNull(if(path.endsWith("-new")) 6500L else 15000L) {
                                if(path.endsWith("-new")) releases(path.removeSuffix("-new")) else chart(path)
                            }
                        } catch(e:CancellationException) { throw e } catch(_:Exception) { null }
                    }
                }
            }
            val fresh=jobs.awaitAll().filterNotNull()
            if(fresh.isNotEmpty()) {
                saved=(fresh+old).distinctBy { it.title.substringBefore(" · ") }
                lastUpdate=System.currentTimeMillis()
            }
        } finally { refreshLock.unlock() }
    }
    /** The full ranking is browsable in the rail. In Home only show catalog matches. */
    fun match(items:List<SearchResponse>):List<Pair<String,List<SearchResponse>>> {
        val charts=lists()
        if (charts.isEmpty()) return emptyList()
        val byTitle=items.filterNot { TrendingRanking.esAnime(it.type) }
            .flatMap { c -> publicTitles(c).first.map { normalizeWorkTitle(it) to c } }
            .groupBy({it.first},{it.second})
        return charts.mapNotNull { chart ->
            val matches=chart.items.mapNotNull { x ->
                val options=x.aliases.flatMap { byTitle[it].orEmpty() }.filter {
                    type(it)==x.type && (x.year==null || publicTitles(it).second?.let { y -> y==x.year } != false)
                }
                if (options.mapNotNull { publicTitles(it).second }.distinct().size>1) return@mapNotNull null
                val r=options.firstOrNull() ?: return@mapNotNull null
                keep(r,x.rating,x.service,HOUR)
                r
            }.distinctBy { key(it) }
            val label=if(chart.items.first().rank>0) "En el Top 10 · "+chart.title else chart.title+" · 90 días · Colombia"
            if(matches.isEmpty()) null else label to matches
        }
    }
}
