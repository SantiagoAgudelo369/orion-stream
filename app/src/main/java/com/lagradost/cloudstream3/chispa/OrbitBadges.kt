package com.lagradost.cloudstream3.chispa

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.widget.FrameLayout
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.*

/** Both labels share a non-focusable surface. Updating it never resizes the row. */
internal class OrbitBadges(context:Context):View(context) {
    private val d=resources.displayMetrics.density
    private val p=Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface=Typeface.DEFAULT_BOLD }
    private var card:SearchResponse?=null
    private var value:String?=null
    private var platform:String?=null
    private var request:Job?=null
    private fun render(c:SearchResponse) {
        val f=OrbitGuide.peek(c)
        val next=OrbitGuide.format(f?.stars ?: c.score?.toDouble())
        if (next==value && f?.service==platform) return
        value=next
        platform=f?.service
        invalidate()
    }
    fun bind(c:SearchResponse) {
        request?.cancel()
        card=c
        render(c)
        if (isAttachedToWindow) hydrate()
    }
    private fun hydrate() {
        val c=card ?: return
        if ((value!=null && platform!=null) || c is DataStoreHelper.ResumeWatchingResult) return
        val owner = findViewTreeLifecycleOwner() ?: return
        request?.cancel()
        request=owner.lifecycleScope.launch {
            delay(430L)
            if (!isShown || width==0 || !getGlobalVisibleRect(android.graphics.Rect())) return@launch
            withContext(Dispatchers.IO) { OrbitGuide.resolve(c) }
            if (card===c && isAttachedToWindow) render(c)
        }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        hydrate()
    }
    override fun onDetachedFromWindow() {
        request?.cancel()
        request=null
        super.onDetachedFromWindow()
    }
    override fun onDraw(canvas:Canvas) {
        val gap=3f*d
        val h=16.5f*d
        value?.let { score ->
            p.textSize=11.5f*d
            val text="★ $score"
            val end=width-gap
            val start=end-p.measureText(text)-8*d
            p.color=0xf0081220.toInt()
            canvas.drawRoundRect(start,gap,end,gap+h,4*d,4*d,p)
            p.color=0xffffdb82.toInt()
            canvas.drawText(text,start+4*d,gap+h/2-(p.ascent()+p.descent())/2,p)
        }
        platform?.let { label ->
            val bottom=height-5*d
            p.textSize=10.5f*d
            val maxWidth=width-2*gap-13*d
            if(maxWidth <= 0) return@let
            if(p.measureText(label)>maxWidth) p.textSize*=maxWidth/p.measureText(label)
            val end=gap+p.measureText(label)+13*d
            p.color=0xee061321.toInt()
            canvas.drawRoundRect(gap,bottom-h,end,bottom,4*d,4*d,p)
            p.color=when(label) {
                "Netflix" -> 0xffff364e.toInt()
                "Prime Video" -> 0xff36bbff.toInt()
                "Disney+" -> 0xff01e9e4.toInt()
                "HBO Max" -> 0xffac8bff.toInt()
                "Apple TV" -> 0xfff9f9f9.toInt()
                else -> 0xff74efd7.toInt()
            }
            canvas.drawRoundRect(gap+3*d,bottom-h+3*d,gap+5.5f*d,bottom-3*d,d,d,p)
            p.color=0xffffffff.toInt()
            canvas.drawText(label,gap+9*d,bottom-h/2-(p.ascent()+p.descent())/2,p)
        }
    }
    companion object {
        fun applyTo(bg:FrameLayout,c:SearchResponse) {
            val badges=(bg.getTag(R.id.orbit_badges) as? OrbitBadges) ?: OrbitBadges(bg.context).also {
                it.isFocusable=false
                it.isClickable=false
                it.importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_NO
                bg.setTag(R.id.orbit_badges,it)
                bg.addView(it,FrameLayout.LayoutParams(-1,-1))
            }
            badges.bind(c)
        }
    }
}
