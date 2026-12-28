package dev.vocallab

import android.content.Context
import android.graphics.*
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.*

internal const val DESK = 0xff0a101c.toInt()
internal const val SUBTLE = 0xff93a6bc.toInt()
internal const val SEA = 0xff55e6c0.toInt()
internal const val ICE = 0xff83bcff.toInt()
internal const val SUN = 0xffffc889.toInt()
internal const val RED = 0xffff686f.toInt()
private const val GRID = 0xff233142.toInt()
private const val DARK = 0xff0e1726.toInt()
private const val ACCENT = 0xff324459.toInt()
private const val PIANO = 0xff141f30.toInt()

/** All coordinates in dp. A single time mapping drives the trace, scrub gestures and waterfall. */
internal class PitchDesk(context: Context) : View(context) {
    private val prefs = context.getSharedPreferences("desk", Context.MODE_PRIVATE)
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val names = Array(128) { VoiceAnalysis.note(it) }
    private val trace = Path()
    private val live = ArrayDeque<VoiceAnalysis.Frame>()
    private var review = emptyList<VoiceAnalysis.Frame>()
    private var now = 0L
    private var total = 0L
    private var input = false
    private var active: VoiceAnalysis.Frame? = null
    private var center = 60f
    private var centered = false
    private var pinned = false
    private var seconds = prefs.getFloat("seconds",6f).coerceIn(2f,12f)
    private var rows = prefs.getFloat("rows",24f).coerceIn(10f,42f)
    var waterfall = prefs.getBoolean("showSpectrogram",true)
        private set
    private var focus = 0
    private var ratio = prefs.getFloat("ratio",.59f).coerceIn(.28f,.76f)
    private var split = 0f
    private var visibleWidth = 1f
    private var step = 15f
    private var cursorX = 0f
    private var scaleX = 0f
    private var lastPinch = false
    private var moveMode = 0
    private var fromMs = 0L
    private var fromCenter = 60f
    private var initX = 0f
    private var initY = 0f
    var seek: ((Long)->Unit)? = null
    private val plot = FrequencyPlot()
    var options = SpectrumOptions(prefs.getInt("ceiling",5000),prefs.getInt("gain",0),prefs.getInt("average",200))
        private set
    var openOptions: (() -> Unit)? = null
    private var profile: ToneProfile? = null
    private var reference: ToneProfile? = null
    private var referenceTime=0L
    private var referenceAverage=0
    private var analysis=false
    private var analysisScroll=0f
    private var previousScroll=0f
    private var actionY=0f
    private var probe=false
    private var probeX=0f
    private var probeY=0f
    private val frames:List<VoiceAnalysis.Frame> get() = if(input) live else review

    fun configure(value:SpectrumOptions) {
        options=value
        prefs.edit().putInt("ceiling",value.ceiling).putInt("gain",value.gain)
            .putInt("average",value.averageMs).apply()
        updateProfile()
        invalidate()
    }

    private fun updateProfile() {
        profile=if(active==null) null else ToneProfile.at(frames,position(frames,now),options.averageMs,analysis)
    }

    private fun position(list:List<VoiceAnalysis.Frame>,ms:Long):Int {
        val index=list.binarySearchBy(ms) { it.timeMs }
        return if(index>=0) index else (-index-2).coerceAtLeast(0)
    }

    fun reset(recording: Boolean = false) {
        live.clear()
        review = emptyList()
        now = 0
        total = 0
        input = recording
        centered = false
        pinned = false
        center = 60f
        active = null
        profile=null
        probe=false
        invalidate()
    }

    private fun follow(f: VoiceAnalysis.Frame?) {
        active = f
        updateProfile()
        if (pinned || f == null || f.hz <= 0) return
        val value = VoiceAnalysis.midi(f.hz).toFloat()
        if (!centered) {
            center = (value/3).roundToInt()*3f
            centered = true
        } else if (abs(value-center) > rows*.41f) {
            center += sign(value-center) * ceil(abs(value-center)-rows*.27f)
        }
    }

    fun add(f: VoiceAnalysis.Frame) {
        input = true
        now = f.timeMs
        live.addLast(f)
        while (live.isNotEmpty() && now-live.first().timeMs>12200) live.removeFirst()
        follow(f)
        postInvalidateOnAnimation()
    }

    fun display(window: ReviewTrack.Window) {
        input = false
        review = window.frames
        now = window.cursorMs
        total = window.duration
        follow(review.getOrNull(position(review,now)))
        postInvalidateOnAnimation()
    }

    private fun line(c: Canvas,x:Float,y:Float,r:Float,b:Float,color:Int,width:Float=.7f) {
        p.color=color; p.strokeWidth=width
        c.drawLine(x,y,r,b,p)
    }
    private fun text(c: Canvas,s:String,x:Float,y:Float,size:Float,color:Int,
                     align:Paint.Align=Paint.Align.LEFT, face:Typeface=medium) {
        p.textSize=size; p.color=color; p.typeface=face; p.textAlign=align
        c.drawText(s,x,y,p)
    }
    private fun fill(c:Canvas,x:Float,y:Float,r:Float,b:Float,color:Int,rad:Float=0f) {
        p.color=color
        if(rad==0f) c.drawRect(x,y,r,b,p) else c.drawRoundRect(x,y,r,b,rad,rad,p)
    }
    private fun dot(c:Canvas,x:Float,y:Float,r:Float,color:Int) {
        p.color=color; c.drawCircle(x,y,r,p)
    }

    override fun onDraw(c:Canvas) {
        val w=width/d
        val h=height/d
        if (w<180 || h<125) return
        c.save()
        c.scale(d,d)
        c.drawColor(DESK)
        split = when {
            focus==1 -> h
            focus==2 -> 0f
            h<248 -> h*.49f
            else -> (h*ratio).coerceIn(124f,h-124f)
        }
        val left=34f
        val right=w-34f
        visibleWidth=right-left
        scaleX=visibleWidth/(seconds*1000)
        cursorX=left + visibleWidth * (if(input) .66f else .5f)
        if (focus!=2) drawPitch(c,w,0f,split,left,right)
        if (focus!=1) drawFrequency(c,w,split,h)
        if (focus==0) {
            fill(c,w/2-14,split-1.5f,w/2+14,split+1.5f,0xff5c6c7e.toInt(),2f)
        }
        c.restore()
    }

    private fun drawNote(c:Canvas, midi:Int, y:Float, top:Float, bottom:Float, right:Float) {
        if(y !in top..bottom) return
        val name=names[midi]
        val x=cursorX+12
        p.typeface=bold
        p.textSize=40f
        val size=minOf(40f,40f*(right-x-3)/p.measureText(name),(bottom-top)*.42f)
        if (size<12) return
        // A live note uses the empty area ahead of the trace. In review, leave room for the next note.
        val baseline=(y+size*.34f + if(input) 0f else if(y>top+size*1.25f) -.77f*size else .77f*size)
            .coerceIn(top+size*.85f,bottom-size*.18f)
        p.strokeWidth=3.5f
        p.style=Paint.Style.STROKE
        text(c,name,x,baseline,size,0xe808111e.toInt(),face=bold)
        p.style=Paint.Style.FILL
        text(c,name,x,baseline,size,Color.WHITE,face=bold)
    }

    private fun tip(c:Canvas,w:Float,y:Float,value:String) {
        p.textSize=12f; p.typeface=medium
        val half=p.measureText(value)*.5f+10
        fill(c,w/2-half,y,w/2+half,y+25,0xf22a4055.toInt(),8f)
        text(c,value,w/2,y+17,12f,INK,Paint.Align.CENTER)
    }

    private fun drawPitch(c: Canvas,w:Float,y:Float,b:Float,left:Float,right:Float) {
        val top=y+25
        val bottom=b-5
        if (bottom-top<20) return
        val mid=(top+bottom)*.5f
        step=(bottom-top)/rows
        val pitch=active?.hz?.takeIf { it>0 }?.let { VoiceAnalysis.midi(it).toFloat() }
        val note=pitch?.roundToInt()
        fill(c,0f,y,w,top,0xff121e2e.toInt())
        fill(c,0f,top,w,bottom,DARK)
        fill(c,0f,top,left,bottom,PIANO)
        fill(c,right,top,w,bottom,PIANO)
        c.save()
        c.clipRect(0f,top,w,bottom)
        val first=maxOf(0,(center-rows/2-1).toInt())
        val last=minOf(127,(center+rows/2+1).toInt())
        for (midi in first..last) {
            val cy=mid-(midi-center)*step
            val sharp='♯' in names[midi]
            val white=midi%12==0
            val activeRow = midi==note
            val barTop=cy-step/2
            val barBottom=cy+step/2
            if (sharp) {
                fill(c,left,barTop,right,barBottom,0xff0b1321.toInt())
                fill(c,0f,barTop,left-7,barBottom,0xff07101b.toInt(),1.7f)
                fill(c,right+7,barTop,w,barBottom,0xff07101b.toInt(),1.7f)
            }
            if(activeRow) fill(c,0f,barTop,w,barBottom,0x2832dcb8)
            line(c,left,cy,right,cy,when {activeRow->0x987ce7ca.toInt();white->ACCENT;sharp->0xff152131.toInt();else->GRID},if(white) .9f else .55f)
            val show = activeRow || (!sharp && (step>=10 || white || step>=6 && midi%12 in listOf(4,7)))
            if (show && cy>top+6 && cy<bottom-6 && (!sharp || activeRow) && (activeRow || note==null || abs(midi-note)*step>10f)) {
                val size=if(activeRow) 12f else if(white) 11.5f else 10.5f
                val color=if(activeRow)SEA else if(white)INK else SUBTLE
                if(activeRow) {
                    fill(c,0f,cy-7,left-1,cy+7,0xff183f40.toInt(),3f)
                    fill(c,right+1,cy-7,w,cy+7,0xff183f40.toInt(),3f)
                }
                text(c,names[midi],left/2,cy+size*.34f,size,color,Paint.Align.CENTER)
                text(c,names[midi],w-left/2,cy+size*.34f,size,color,Paint.Align.CENTER)
            }
        }
        c.restore()
        line(c,left,top,left,bottom,ACCENT)
        line(c,right,top,right,bottom,ACCENT)
        val interval = if (seconds<=7) 1000L else 2000L
        val start=(now-(cursorX-left)/scaleX).toLong().coerceAtLeast(0)
        val end=(now+(right-cursorX)/scaleX).toLong()
        val centered = Paint.Align.CENTER
        c.save()
        c.clipRect(left,y,right,bottom)
        for (i in start/interval..end/interval+1) {
            val x=cursorX + (i*interval-now)*scaleX
            if (!input && total>0 && i*interval>total) break
            line(c,x,top,x,bottom,GRID)
            line(c,x,top-4,x,top,0xff495f79.toInt())
            if(abs(x-cursorX)>43f && x>left+16f && x<right-16f) text(c,clock(i*interval),x,y+16,10.2f,SUBTLE,centered)
        }
        c.restore()
        text(c,"音高",left*.5f,y+16,10.5f,INK,centered)
        text(c,if(focus==1)"还原" else "全屏",w-left*.5f,y+16,10.5f,SEA,centered)
        c.save()
        c.clipRect(left,top,right,bottom)
        trace.reset()
        var prev=0f
        var lastMs=0L
        val frames:Iterable<VoiceAnalysis.Frame> = if(input) live else review
        for(f in frames) {
            if (f.timeMs<start-80 || f.timeMs>end+80) continue
            if(f.hz<=0) { prev=0f; continue }
            val v=VoiceAnalysis.midi(f.hz).toFloat()
            val x=cursorX+(f.timeMs-now)*scaleX
            val yy=mid-(v-center)*step
            if(prev>0 && abs(prev-v)<4.5 && f.timeMs-lastMs<90) trace.lineTo(x,yy)
            else trace.moveTo(x,yy)
            prev=v
            lastMs=f.timeMs
        }
        p.style=Paint.Style.STROKE
        p.color=0x2547dec9; p.strokeWidth=6f; c.drawPath(trace,p)
        p.color=SEA; p.strokeWidth=2.4f; c.drawPath(trace,p)
        p.style=Paint.Style.FILL
        line(c,cursorX,top,cursorX,bottom,0xcaffc889.toInt(),1.1f)
        if(pitch!=null) {
            val cy=mid-(pitch-center)*step
            drawNote(c,pitch.roundToInt(),cy,top,bottom,right)
            dot(c,cursorX,cy,9f,0x4646e0bd); dot(c,cursorX,cy,4.7f,INK); dot(c,cursorX,cy,3.2f,SEA)
        }
        c.restore()
        if (probe && initY<split) {
            val hz=active?.hz ?: 0.0
            val info=if(hz>0) {
                val cents=VoiceAnalysis.cents(hz)
                decimal(hz)+" Hz    "+(if(cents>0) "+" else "")+cents+" 音分"
            } else "未检测到稳定音高"
            tip(c,w,top+6,info)
        }
        fill(c,cursorX-26,y+3,cursorX+26,top-3,0xff3e3431.toInt(),6f)
        text(c,clock(now)+"."+(now/100%10),cursorX,y+16,11f,SUN,centered)
    }

    private var target = 0
    private fun tabSize(w:Float)=minOf(48f,(w-121f)/3f)
    private fun drawFrequency(c:Canvas,w:Float,y:Float,h:Float) {
        val l=34f
        val top=y+43
        val b=h-24
        val slot=tabSize(w)
        fill(c,0f,y,w,h,DESK)
        line(c,0f,y,w,y,ACCENT)
        if(analysis) {
            drawAnalysis(c,w,h)
            fill(c,0f,y,w,y+40,DESK)
        }
        val selected=when { analysis -> 2; waterfall -> 0; else -> 1 }
        fill(c,8f,y+7,8+3*slot,y+35,PIANO,9f)
        for(i in 0..2) {
            val x=8+slot*i
            if(selected==i) fill(c,x,y+7,x+slot,y+35,0xff20433f.toInt(),8f)
            text(c,when(i){0->"声谱";1->"频峰";else->"分析"},x+slot/2,y+25,12f,
                if(selected==i)SEA else SUBTLE,Paint.Align.CENTER)
        }
        if(reference!=null) dot(c,3*slot+2,y+13,2.6f,SUN)
        text(c,khz(options.ceiling)+" kHz  ▾",w-82,y+25,12f,INK,Paint.Align.CENTER)
        text(c,if(focus==2)"还原" else "全屏",w-13,y+25,12f,SEA,Paint.Align.RIGHT)
        if(analysis || b<=top+8) return
        val r=if(waterfall) w-34f else w-14
        if(waterfall) {
            val start=now-((cursorX-l)/scaleX).roundToLong()
            val columns=(seconds*40).roundToInt().coerceIn(2,480)
            plot.waterfall(c,frames,start,40,columns,l,top,r,b,options)
            line(c,cursorX,top,cursorX,b,SUN,1f)
            plot.legend(c,r,b)
            text(c,"2–4 kHz",l,b+17,10f,SEA)
            val v=profile?.takeIf { it.voiced && it.second.isFinite() }
            text(c,if (v==null) "—" else percent(v.second),l+49,b+17,11f,INK)
        } else {
            plot.peaks(c,active,profile,options,l,top,r,b)
            if(w>316) text(c,"包络",8+slot*3+13,y+25,10f,SEA)
        }
        if(probe && initY>y+38) {
            val fx=probeX.coerceIn(l,r)
            val fy=probeY.coerceIn(top,b)
            val ratio=if(waterfall) (b-fy)/(b-top) else (fx-l)/(r-l)
            val bin=(ratio*options.bins).toInt().coerceIn(0,options.bins-1)
            val level=if(waterfall) {
                val ms=now+((fx-cursorX)/scaleX).roundToLong()
                val f=frames.getOrNull(position(frames,ms))
                line(c,l,fy,r,fy,INK,1f)
                line(c,fx,top,fx,b,INK,1f)
                if(f!=null && abs(f.timeMs-ms)<30) f.spectrum[bin] else null
            } else {
                line(c,fx,top,fx,b,INK,1f)
                profile?.peaks?.get(bin)
            }
            val volume=if(level==null || level<=-119f) "—" else decimal(level.toDouble())+" dBFS"
            tip(c,w,if(fy>(top+b)/2) top+3 else b-28,"${bin*50}–${bin*50+50} Hz    $volume")
        }
    }

    private fun percent(value: Double):String=when {
        !value.isFinite() -> "—"
        value<.01 -> "<0.01%"
        value<1 -> String.format(java.util.Locale.ROOT,"%.2f%%",value)
        else -> decimal(value)+"%"
    }

    private fun measureHeight(h:Float)=h.coerceAtLeast(488f)

    private fun drawAnalysis(c:Canvas,w:Float,h:Float) {
        val panel=measureHeight(h)
        val t=80f
        val b=(panel*.39f).coerceIn(174f,panel-310f)
        val row=(panel-b-137f)/9
        val a=reference
        val current=profile?.takeIf { it.voiced }
        val middle=Paint.Align.CENTER
        val end=Paint.Align.RIGHT
        val xA=w*.62f
        val xB=w-17
        c.save()
        c.clipRect(0f,40f,w,h)
        analysisScroll=analysisScroll.coerceIn(0f,panel-h)
        c.translate(0f,-analysisScroll)
        text(c,"频谱包络",14f,63f,14f,INK,face=bold)
        text(c,"峰值对齐 · 相对 dB",w-14,63f,11f,SUBTLE,end)
        plot.peaks(c,active,current,options,34f,t,w-16,b,true,a)
        val yy=b+28
        actionY=yy-analysisScroll
        fill(c,12f,yy,w*.51f-4,yy+36,if(current==null) PIANO else 0xff45382e.toInt(),10f)
        text(c,if(a==null)"设为 A" else "更新 A",w*.255f+4,yy+23,13f,
            if(current==null) SUBTLE else SUN,middle)
        fill(c,w*.51f+4,yy,w-12,yy+36,PIANO,10f)
        text(c,"清除 A",w*.755f-4,yy+23,13f,if(a==null)SUBTLE else INK,middle)
        val start=yy+59
        text(c,if(options.averageMs==0)"单帧" else "${options.averageMs} ms 平均",16f,start,11f,SUBTLE)
        fun stamp(ms:Long)=clock(ms)+"."+(ms/100%10)
        text(c,if(a==null)"A  参考" else "A  "+stamp(referenceTime),xA,start,12f,SUN,end)
        text(c,"B  "+stamp(now),xB,start,12f,SEA,end)
        fun metric(i:Int,name:String,format:(ToneProfile)->String) {
            val pos=start+row*(i+1)
            line(c,16f,pos-row*.69f,w-16,pos-row*.69f,GRID)
            text(c,name,16f,pos,12f,MUTED)
            text(c,if(a==null)"—" else format(a),xA,pos,12.5f,if(a==null) SUBTLE else SUN,end)
            text(c,if(current==null)"—" else format(current),xB,pos,12.5f,if(current==null) SUBTLE else SEA,end)
        }
        fun number(v:Double,unit:String)=if(v.isFinite()) decimal(v)+unit else "—"
        metric(0,"音高") { names[VoiceAnalysis.midi(it.pitch).roundToInt()]+"  "+it.pitch.roundToInt()+" Hz" }
        metric(1,"1–3 kHz 占比") { percent(it.first) }
        metric(2,"2–4 kHz 占比") { percent(it.second) }
        metric(3,"高低频比 · 2k 分界") { number(it.balance," dB") }
        metric(4,"频谱倾斜度") { number(it.tilt," dB/oct") }
        for(i in 0..2) metric(5+i,"F${i+1} 估计") { v ->
            v.formants?.hz?.get(i)?.let { "$it Hz" } ?: "—"
        }
        metric(8,"共振峰可信度") {
            when(it.formants?.stable) { true->"较稳定";false->"仅供参考";null->"不足" }
        }
        text(c,if(a==null)"选择有声片段设为 A，拖动回听或再唱一遍对比。"
            else "A 仅在本次练习中保留。B 跟随当前人声。",w*.5f,panel-26,11f,MUTED,middle)
        if (a!=null && referenceAverage!=options.averageMs) {
            text(c,"A 使用 ${referenceAverage} ms，B 使用 ${options.averageMs} ms。可重新设定 A。",w*.5f,panel-9,10.5f,SUN,middle)
        } else text(c,"建议同音高、同元音、相近响度下比较。",w*.5f,panel-9,10.5f,SUBTLE,middle)
        c.restore()
    }

    private val pinch = ScaleGestureDetector(context,object: ScaleGestureDetector.SimpleOnScaleGestureListener(){
        override fun onScaleBegin(detector:ScaleGestureDetector):Boolean {
            lastPinch=true
            probe=false
            target=when {
                analysis -> 0
                initY>split && (!waterfall || detector.currentSpanY>detector.currentSpanX) -> 3
                detector.currentSpanX>detector.currentSpanY -> 1
                else -> 2
            }
            scaleLimit=options.ceiling.toFloat()
            return true
        }
        override fun onScale(detector:ScaleGestureDetector):Boolean {
            when(target) {
                1 -> seconds=(seconds/detector.scaleFactor).coerceIn(2f,12f)
                2 -> rows=(rows/detector.scaleFactor).coerceIn(10f,42f)
                3 -> {
                    scaleLimit=(scaleLimit/detector.scaleFactor).coerceIn(3000f,8000f)
                    options=options.copy(ceiling=(scaleLimit/500).roundToInt()*500)
                }
            }
            invalidate()
            return true
        }
        override fun onScaleEnd(detector:ScaleGestureDetector) {
            if(target==3) configure(options)
        }
    })
    private var scaleLimit=5000f
    private val taps=GestureDetector(context,object: GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e:MotionEvent) = true
        override fun onLongPress(e:MotionEvent) {
            if(analysis || lastPinch || moveMode!=0 || (initY<split && initY<25) ||
                (initY>=split && initY<split+40)) return
            probe=true
            probeX=initX; probeY=initY
            if (!input && initY<split) seekFrom(initX)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            invalidate()
        }
        override fun onDoubleTap(e:MotionEvent):Boolean {
            if (analysis || e.y/d<25 || e.y/d in (split-8)..(split+40)) return false
            moveMode=4
            if (e.y/d>split) configure(options.copy(ceiling=5000))
            else {
                centered=false; pinned=false; rows=24f; seconds=6f; ratio=.59f
                follow(active)
            }
            invalidate()
            return true
        }
    })

    private fun seekFrom(x:Float) {
        if(!input && total>0 && scaleX>0)
            seek?.invoke((fromMs+((x-cursorX)/scaleX).roundToLong()).coerceIn(0L,total))
    }

    override fun performClick():Boolean {
        super.performClick()
        return true
    }

    private fun selectTab(i:Int) {
        if(i==2) {
            analysis=true
            analysisScroll=0f
            focus=2
        } else {
            if(analysis) focus=0
            analysis=false
            waterfall=i==0
        }
        updateProfile()
    }

    private fun tap(x:Float,y:Float,w:Float) {
        when {
            focus!=2 && y<32 && x>w-50 -> focus=if(focus==1)0 else 1
            focus!=1 && y in split..(split+40) -> when {
                x>w-49 -> { focus=if(focus==2)0 else 2; analysis=false }
                x>w-123 -> openOptions?.invoke()
                x<8+3*tabSize(w) -> selectTab(((x-8)/tabSize(w)).toInt().coerceIn(0,2))
            }
            analysis && y in actionY..(actionY+36) -> {
                if(x>=w*.51f) reference=null
                else profile?.takeIf { it.voiced }?.let { reference=it;referenceTime=now;referenceAverage=options.averageMs }
            }
            !analysis && y<split && y>24 -> seekFrom(x)
        }
    }

    override fun onTouchEvent(e:MotionEvent):Boolean {
        val x=e.x/d
        val y=e.y/d
        val w=width/d
        val h=height/d
        if (e.actionMasked==MotionEvent.ACTION_DOWN) {
            fromMs=now; fromCenter=center; initX=x; initY=y
            lastPinch=false; moveMode=0
            previousScroll=analysisScroll
        }
        pinch.onTouchEvent(e)
        taps.onTouchEvent(e)
        if(e.actionMasked==MotionEvent.ACTION_MOVE && !lastPinch) {
            val dx=x-initX
            val dy=y-initY
            if(probe) {
                probeX=x;probeY=y
                if(initY<split) seekFrom(x)
                invalidate()
                return true
            }
            if(moveMode==0 && max(abs(dx),abs(dy))>5f) {
                moveMode=when {
                    focus==0 && abs(initY-split)<14 && abs(initX-w/2)<64 -> 1
                    analysis && abs(dy)>=abs(dx) -> 5
                    abs(dx)>abs(dy) && !input -> 2
                    initY<split && abs(dy)>=abs(dx) -> 3
                    else -> 4
                }
            }
            when(moveMode) {
                1 -> ratio=(y/h).coerceIn(.28f,.76f)
                2 -> if(total>0 && scaleX>0) seek?.invoke((fromMs-(dx/scaleX).roundToLong()).coerceIn(0L,total))
                3 -> { center=(fromCenter+dy/step).coerceIn(28f,90f); pinned=true }
                5 -> analysisScroll=(previousScroll-dy).coerceIn(0f,measureHeight(h)-h)
            }
            invalidate()
        }
        if(e.actionMasked==MotionEvent.ACTION_UP) {
            if(moveMode==0 && !lastPinch && !probe) {
                tap(x,y,w)
                performClick()
            }
            prefs.edit().putFloat("ratio",ratio).putBoolean("showSpectrogram",waterfall)
                .putFloat("rows",rows).putFloat("seconds",seconds).apply()
        }
        if (e.actionMasked==MotionEvent.ACTION_UP || e.actionMasked==MotionEvent.ACTION_CANCEL) {
            probe=false
            invalidate()
        }
        return true
    }

    init {
        contentDescription="人声音高与频谱。拖动查看，双指缩放，长按读数，点分析进行 A/B 对比"
        isFocusable=true
    }
}
