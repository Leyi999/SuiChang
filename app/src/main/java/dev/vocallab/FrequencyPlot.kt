package dev.vocallab

import android.graphics.*
import kotlin.math.*

internal fun khz(hz:Int):String = if (hz%1000==0) "${hz/1000}" else "${hz/1000}.5"

/** Draw in logical dp on the desk and in the same coordinate system on the video canvas. */
internal class FrequencyPlot {
    private val ink=Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface=Typeface.create("sans-serif-medium",Typeface.NORMAL)
        strokeJoin=Paint.Join.ROUND
    }
    private val path=Path()
    private val tags=Array(Spectrum.HARMONICS) { RectF() }
    private val area=Path()
    private val spectra=Spectrogram()
    private var gradient:LinearGradient?=null
    private var lastTop=-1f
    private var lastBottom=-1f

    private fun line(c:Canvas,x:Float,y:Float,x2:Float,y2:Float,color:Int,width:Float=.7f) {
        ink.color=color; ink.strokeWidth=width
        c.drawLine(x,y,x2,y2,ink)
    }
    private fun label(c:Canvas,value:String,x:Float,y:Float,color:Int,align:Paint.Align=Paint.Align.CENTER,size:Float=10f) {
        ink.color=color; ink.textAlign=align; ink.textSize=size
        c.drawText(value,x,y,ink)
    }
    private fun shade(c:Canvas,x:Float,y:Float,x2:Float,y2:Float) {
        ink.color=0x1055e6c0
        c.drawRect(x,y,x2,y2,ink)
    }
    private fun axis(hz:Int) = if (hz==0) "0" else if (hz==500) "500" else khz(hz)+"k"

    fun waterfall(c:Canvas, frames:Iterable<VoiceAnalysis.Frame>, start:Long, fps:Int, columns:Int,
                  l:Float,t:Float,r:Float,b:Float,options:SpectrumOptions) {
        spectra.draw(c,frames,start,fps,columns,l,t,r,b,options)
        val cap=options.ceiling
        fun y(hz:Int)=b-(b-t)*hz/cap
        shade(c,l,y(min(4000,cap)),r,y(2000))
        val interval=when {
            (b-t)*500/cap>=12 -> 500
            (b-t)*1000/cap>=12 -> 1000
            else -> 2000
        }
        for (hz in 0..cap step 500) {
            val pos=y(hz)
            val edge=hz==2000 || hz==4000
            val major=hz%1000==0
            line(c,l,pos,r,pos,when {edge->0x6655e6c0;major->0x355b7998;else->0x1b5b7998})
            if (hz==cap || (hz%interval==0 && pos-t>=11f))
                label(c,axis(hz),l-5,pos+3.3f,if(edge) SEA else SUBTLE,Paint.Align.RIGHT)
        }
    }

    fun legend(c:Canvas,r:Float,b:Float) {
        label(c,"弱",r-108,b+16,SUBTLE)
        for(i in 0..80) {
            ink.color=spectra.colors[10+i]
            c.drawRect(r-94+i,b+9,r-92+i,b+14,ink)
        }
        label(c,"强",r,b+16,SUBTLE,Paint.Align.RIGHT)
    }

    /** Peak trace in dBFS. Comparison curves use a separate 0 dB maximum for each snapshot. */
    fun peaks(c:Canvas, frame:VoiceAnalysis.Frame?, profile:ToneProfile?, options:SpectrumOptions,
              l:Float,t:Float,r:Float,b:Float, compare:Boolean=false, reference:ToneProfile?=null) {
        val cap=options.ceiling
        val span=r-l
        val height=b-t
        fun x(hz:Float)=l+hz*span/cap
        fun y(db:Float)=t-db.coerceIn(-84f,0f)*height/84f
        ink.color=0xff0e1726.toInt()
        c.drawRect(l,t,r,b,ink)
        shade(c,x(2000f),t,x(min(4000,cap).toFloat()),b)
        for (db in 0 downTo -84 step if(height<104) 42 else 21) {
            val pos=y(db.toFloat())
            label(c,db.toString(),l-5,pos+3.5f,SUBTLE,Paint.Align.RIGHT)
            line(c,l,pos,r,pos,0xff263447.toInt())
        }
        val stride=if(span*500/cap>=24) 500 else if(span*1000/cap>=24) 1000 else 2000
        for(hz in 0..cap step 500) {
            val pos=x(hz.toFloat())
            val edge=hz==2000 || hz==4000
            line(c,pos,t,pos,b,if(edge)0x6555e6c0 else 0x8830445c.toInt())
            if (hz==cap || hz%stride==0 && pos<r-24)
                label(c,axis(hz),pos,b+15,if(edge) SEA else SUBTLE,when(hz){
                    0->Paint.Align.LEFT; cap->Paint.Align.RIGHT; else->Paint.Align.CENTER })
        }
        fun trace(values:FloatArray,offset:Float,color:Int,width:Float,fill:Boolean) {
            path.reset()
            for(i in 0 until options.bins) {
                val px=x((i+.5f)*50)
                val py=y(values[i]-offset)
                if(i==0) path.moveTo(px,py) else path.lineTo(px,py)
            }
            if(fill) {
                area.set(path)
                area.lineTo(r,b); area.lineTo(l,b); area.close()
                if (gradient==null || lastTop!=t || lastBottom!=b) {
                    gradient=LinearGradient(0f,t,0f,b,0x996dd6ff.toInt(),0x0a649cff,Shader.TileMode.CLAMP)
                    lastTop=t; lastBottom=b
                }
                ink.color=INK; ink.shader=gradient
                c.drawPath(area,ink)
                ink.shader=null
            }
            ink.style=Paint.Style.STROKE
            ink.color=color; ink.strokeWidth=width
            c.drawPath(path,ink)
            ink.style=Paint.Style.FILL
        }
        if (compare) {
            if (reference!=null) trace(reference.envelope,reference.maximum,SUN,1.65f,false)
            if (profile!=null && profile.voiced) trace(profile.envelope,profile.maximum,SEA,1.8f,false)
            return
        }
        if (profile==null || frame==null) return
        trace(profile.peaks,0f,ICE,1.2f,true)
        if (profile.voiced) trace(profile.envelope,0f,SEA,1.75f,false)
        if (frame.hz<=0) return
        var count=0
        ink.textSize=9.5f
        for(i in frame.harmonics.indices) {
            val level=frame.harmonics[i]
            val freq=frame.hz.toFloat()*(i+1)
            if (freq>=cap) break
            if (level < -72) continue
            val px=x(freq)
            val py=y(level)
            val color=if(i==0) SEA else SUN
            val name="H${i+1}"
            val half=ink.measureText(name)*.5f
            val labelY=max(t+10,py-6)
            val tx=px.coerceIn(l+half,r-half)
            val box=tags[count]
            box.set(tx-half-2,labelY-10,tx+half+2,labelY+3)
            var show=true
            for(j in count-1 downTo 0) {
                if (tags[j].right<box.left-30) break
                if (RectF.intersects(box,tags[j])) { show=false; break }
            }
            if (show) {
                count++
                line(c,px,py,px,b,0x46ffc889)
                ink.strokeWidth=2.5f
                ink.style=Paint.Style.STROKE
                label(c,name,tx,labelY,0xe5091220.toInt(),size=9.5f)
                ink.style=Paint.Style.FILL
                label(c,name,tx,labelY,color,size=9.5f)
            }
            ink.color=color
            c.drawCircle(px,py,if(i==0)3.0f else if(show)2.1f else 1.3f,ink)
        }
    }
}
