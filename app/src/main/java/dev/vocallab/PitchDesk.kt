package dev.vocallab

import android.content.Context
import android.graphics.*
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.*

private const val GRID = 0xff2d2f35.toInt()
private const val CONTROL = 0xff202226.toInt()

/** All coordinates in dp. A single time mapping drives the trace, scrub gestures and waterfall. */
internal class PitchDesk(context: Context) : View(context) {
    private val prefs = context.getSharedPreferences("desk", Context.MODE_PRIVATE)
    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val timeFace = Typeface.create("sans-serif-condensed-medium", Typeface.NORMAL)
    private val names = Array(128) { VoiceAnalysis.note(it) }
    private val trace = PitchTrace()
    private val axis = PitchAxis()
    private val live = ArrayDeque<VoiceAnalysis.Frame>()
    private var review = emptyList<VoiceAnalysis.Frame>()
    private var now = 0L
    private var total = 0L
    private var input = false
    private var active: VoiceAnalysis.Frame? = null
    private var seconds = prefs.getFloat("seconds",6f).coerceIn(2f,12f)
    private var manualAxis = prefs.contains("viewRows")
    private var initialPreview = !manualAxis
    private var view = PitchViewport(
        prefs.getFloat("viewCenter",60f).coerceIn(34f,88f),
        prefs.getFloat("viewRows",32f).coerceIn(10f,65f)
    )
    private var dragStart = view
    private var noteAbove = true
    val exportOptions get() = options.copy(viewport=view)
    var waterfall = prefs.getBoolean("showSpectrogram",true)
        private set
    private var focus = 0
    private var ratio = prefs.getFloat("ratio",.66f).coerceIn(.28f,.76f)
    private var split = 0f
    private var visibleWidth = 1f
    private var step = 15f
    private var cursorX = 0f
    private var scaleX = 0f
    private var lastPinch = false
    private var moveMode = 0
    private var fromMs = 0L
    private var pinchY = 0f
    private var doubleTap = false
    private var initX = 0f
    private var initY = 0f
    var seek: ((Long)->Unit)? = null
    private val plot = FrequencyPlot()
    var options = SpectrumOptions(prefs.getInt("ceiling",5000),prefs.getInt("gain",0),prefs.getInt("average",200),
        prefs.getBoolean("pitchBackdrop",false))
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
            .putInt("average",value.averageMs).putBoolean("pitchBackdrop",value.pitchBackdrop).apply()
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
        initialPreview = !recording && !manualAxis
        noteAbove=true
        active = null
        profile=null
        probe=false
        invalidate()
    }

    private fun showFrame(f: VoiceAnalysis.Frame?) {
        active = f
        updateProfile()
    }

    fun add(f: VoiceAnalysis.Frame) {
        input = true
        now = f.timeMs
        live.addLast(f)
        while (live.isNotEmpty() && now-live.first().timeMs>12200) live.removeFirst()
        showFrame(f)
        postInvalidateOnAnimation()
    }

    fun display(window: ReviewTrack.Window) {
        input = false
        review = window.frames
        now = window.cursorMs
        total = window.duration
        if (initialPreview && review.isNotEmpty()) {
            initialPreview=false
            fitPhrase()
        }
        showFrame(review.getOrNull(position(review,now)))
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
        val left=PitchRange.GUTTER
        val right=w-left
        visibleWidth=right-left
        scaleX=visibleWidth/(seconds*1000)
        cursorX=left + visibleWidth * cursorFraction
        if (focus!=2) drawPitch(c,w,0f,split,left,right)
        if (focus!=1) drawFrequency(c,w,split,h)
        if (focus==0) {
            fill(c,w/2-14,split-1.5f,w/2+14,split+1.5f,STEEL,1f)
        }
        c.restore()
    }

    private fun drawPitchHeader(c:Canvas,w:Float,y:Float,top:Float) {
        text(c,"居中",7f,y+19,11f,INK)
        text(c,if(focus==1)"还原" else "全屏",w-7f,y+19,11f,INK,Paint.Align.RIGHT)
        text(c,clock(now)+"."+(now/100%10),cursorX,y+19,12f,INK,Paint.Align.CENTER,timeFace)
        fill(c,cursorX-4,top-2,cursorX+4,top,RED)
    }

    // Live: the area directly ahead of the cursor is free. In review, choose the
    // less obstructed side of the upcoming trace, keeping the same side on ties.
    private fun drawNote(c:Canvas,pitch:Float,cy:Float,top:Float,bottom:Float,right:Float) {
        val name=names[pitch.roundToInt()]
        val x=cursorX+10
        p.typeface=Typeface.DEFAULT
        p.textSize=36f
        val size=minOf(36f,(bottom-top)*.39f,36f*(right-x-3)/p.measureText(name))
        if (size<10f) return
        p.textSize=size
        val half=size*.39f
        val edge=half+3
        val y=cy.coerceIn(top+edge,bottom-edge)
        var labelY=y
        if (!input && cy in top..bottom) {
            val offset=half+8
            val upper=y-offset
            val lower=y+offset
            val end=now+((x+p.measureText(name)+3-cursorX)/scaleX).toLong()
            var above=0
            var below=0
            for (i in position(review,now) until review.size) {
                val f=review[i]
                if (f.timeMs>end) break
                if (f.hz<=0 || (f.timeMs-now)*scaleX<6) continue
                val yy=cy+(pitch-VoiceAnalysis.midi(f.hz).toFloat())*step
                if (abs(yy-upper)<half+4) above++
                if (abs(yy-lower)<half+4) below++
            }
            noteAbove=when {
                upper<top+edge -> false
                lower>bottom-edge -> true
                above>below+1 -> false
                below>above+1 -> true
                else -> noteAbove
            }
            labelY=(if(noteAbove) upper else lower).coerceIn(top+edge,bottom-edge)
        }
        if (cy !in top..bottom) {
            // The marker points towards off-screen notes, without moving the grid.
            val up=cy<top
            val tip=if(up) top+2 else bottom-2
            val base=tip+if(up) 5 else -5
            line(c,cursorX-4,base,cursorX,tip,RED,2f)
            line(c,cursorX,tip,cursorX+4,base,RED,2f)
        }
        val baseline=labelY+size*.35f
        p.style=Paint.Style.STROKE
        p.strokeWidth=2.6f
        text(c,name,x,baseline,size,0xc0101113.toInt(),face=Typeface.DEFAULT)
        p.style=Paint.Style.FILL
        text(c,name,x,baseline,size,BRIGHT,face=Typeface.DEFAULT)
    }

    private fun tip(c:Canvas,w:Float,y:Float,value:String) {
        p.textSize=12f; p.typeface=medium
        val half=p.measureText(value)*.5f+10
        fill(c,w/2-half,y,w/2+half,y+25,SURFACE,4f)
        text(c,value,w/2,y+17,12f,INK,Paint.Align.CENTER)
    }

    private fun drawPitch(c: Canvas,w:Float,y:Float,b:Float,left:Float,right:Float) {
        val top=y+30
        val bottom=b-5
        if (bottom-top<20) return
        val mid=(top+bottom)*.5f
        val (center,rows)=view
        step=(bottom-top)/rows
        val pitch=active?.hz?.takeIf { it>0 }?.let { VoiceAnalysis.midi(it).toFloat() }
        fill(c,0f,y,w,top,PANEL)
        axis.draw(c,w,top,bottom,center,rows)
        val interval = if (seconds<=7) 1000L else 2000L
        val start=(now-(cursorX-left)/scaleX).toLong().coerceAtLeast(0)
        val end=(now+(right-cursorX)/scaleX).toLong()
        val centered = Paint.Align.CENTER
        c.save()
        c.clipRect(left,y,right,bottom)
        for (i in start/interval..end/interval+1) {
            val x=cursorX + (i*interval-now)*scaleX
            if (!input && total>0 && i*interval>total) break
            line(c,x,top,x,bottom,0x33a4a9b2,.45f)
            line(c,x,top-3,x,top,STEEL)
            if(w>=300 && abs(x-cursorX)>44f && x>49f && x<w-48f) {
                val label=if(i*interval<60000) (i*interval/1000).toString()+"s" else clock(i*interval)
                text(c,label,x,y+19,9.6f,SUBTLE,centered)
            }
        }
        c.restore()
        drawPitchHeader(c,w,y,top)
        c.save()
        c.clipRect(left,top,right,bottom)
        trace.draw(c,frames,now,cursorX,scaleX,mid,center,step,1.55f,options,40)
        line(c,cursorX,top,cursorX,bottom,PLAYHEAD,.95f)
        if(pitch!=null) {
            val cy=mid-(pitch-center)*step
            if(cy in top..bottom) {
                line(c,left,cy,right,cy,0x75c8cdd5,.55f)
                dot(c,cursorX,cy,4.4f,DESK); dot(c,cursorX,cy,3.5f,BRIGHT); dot(c,cursorX,cy,2.55f,RED)
            }
            drawNote(c,pitch,cy,top,bottom,right)
        }
        c.restore()
        if (probe && initY<split) {
            val hz=active?.hz ?: 0.0
            val info=if(hz>0) {
                val cents=VoiceAnalysis.cents(hz)
                decimal(hz)+" Hz    "+(if(cents>0) "+" else "")+cents+" 音分"
            } else "未检测到稳定音高"
            val low = pitch!=null && mid-(pitch-center)*step<top+58
            tip(c,w,if(low) bottom-31 else top+6,info)
        }
    }

    private fun fitPhrase(manual:Boolean=false) {
        val extent=PitchExtent()
        val span=seconds*1000f
        val start=now-(span*cursorFraction).toLong()
        val end=if(input) now else start+span.toLong()
        for (f in frames) if (f.timeMs in start..end) extent.add(f)
        if (manual) moveAxis(extent.fitted()) else view=extent.fitted()
    }

    private val cursorFraction get() = if(input) .66f else .5f
    private val pitchHeight get() = (split-35f).coerceAtLeast(1f)
    private fun fraction(y:Float) = (y-30f)/pitchHeight

    private fun moveAxis(value:PitchViewport) {
        manualAxis=true
        initialPreview=false
        view=value
        invalidate()
    }

    private var target = 0
    private fun tabSize(w:Float)=minOf(48f,(w-121f)/3f)
    private fun drawFrequency(c:Canvas,w:Float,y:Float,h:Float) {
        val l=if(waterfall) PitchRange.GUTTER else 34f
        val top=y+43
        val b=h-24
        val slot=tabSize(w)
        fill(c,0f,y,w,h,DESK)
        line(c,0f,y,w,y,EDGE)
        if(analysis) {
            drawAnalysis(c,w,h)
            fill(c,0f,y,w,y+40,DESK)
        }
        val selected=when { analysis -> 2; waterfall -> 0; else -> 1 }
        for(i in 0..2) {
            val x=8+slot*i
            if(selected==i) fill(c,x+slot/2-11,y+31,x+slot/2+11,y+33,RED)
            text(c,when(i){0->"声谱";1->"频峰";else->"分析"},x+slot/2,y+24,13f,
                if(selected==i)BRIGHT else SUBTLE,Paint.Align.CENTER,medium)
        }
        if(reference!=null) dot(c,3*slot+2,y+13,2.6f,RED)
        text(c,khz(options.ceiling)+" kHz  ▾",w-82,y+25,12f,INK,Paint.Align.CENTER)
        text(c,if(focus==2)"还原" else "全屏",w-13,y+25,12f,INK,Paint.Align.RIGHT)
        if(analysis || b<=top+8) return
        val r=if(waterfall) w-l else w-14
        if(waterfall) {
            val start=now-((cursorX-l)/scaleX).roundToLong()
            val columns=(seconds*40).roundToInt().coerceIn(2,480)
            plot.waterfall(c,frames,start,40,columns,l,top,r,b,options)
            line(c,cursorX,top,cursorX,b,PLAYHEAD,.95f)
            plot.legend(c,r,b)
            text(c,"2–4 kHz",l,b+17,10f,INK)
            val v=profile?.takeIf { it.voiced && it.second.isFinite() }
            text(c,if (v==null) "—" else percent(v.second),l+49,b+17,11f,INK)
        } else {
            plot.peaks(c,active,profile,options,l,top,r,b)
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
        text(c,"频峰对比",14f,63f,14f,INK,face=medium)
        text(c,"峰值对齐 · 相对 dB",w-14,63f,11f,SUBTLE,end)
        plot.peaks(c,active,current,options,34f,t,w-16,b,true,a)
        val yy=b+28
        actionY=yy-analysisScroll
        fill(c,12f,yy,w*.51f-4,yy+36,if(current==null) CONTROL else SURFACE,5f)
        text(c,if(a==null)"设为 A" else "更新 A",w*.255f+4,yy+23,13f,
            if(current==null) SUBTLE else INK,middle)
        fill(c,w*.51f+4,yy,w-12,yy+36,CONTROL,5f)
        text(c,"清除 A",w*.755f-4,yy+23,13f,if(a==null)SUBTLE else INK,middle)
        val start=yy+59
        text(c,if(options.averageMs==0)"单帧" else "${options.averageMs} ms 平均",16f,start,11f,SUBTLE)
        fun stamp(ms:Long)=clock(ms)+"."+(ms/100%10)
        text(c,if(a==null)"A  参考" else "A  "+stamp(referenceTime),xA,start,12f,ALERT,end)
        text(c,"B  "+stamp(now),xB,start,12f,INK,end)
        fun metric(i:Int,name:String,format:(ToneProfile)->String) {
            val pos=start+row*(i+1)
            line(c,16f,pos-row*.69f,w-16,pos-row*.69f,GRID)
            text(c,name,16f,pos,12f,SILVER)
            text(c,if(a==null)"—" else format(a),xA,pos,12.5f,if(a==null) SUBTLE else ALERT,end)
            text(c,if(current==null)"—" else format(current),xB,pos,12.5f,if(current==null) SUBTLE else INK,end)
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
            else "A 仅在本次练习中保留。B 跟随当前音轨。",w*.5f,panel-26,11f,SILVER,middle)
        if (a!=null && referenceAverage!=options.averageMs) {
            text(c,"A 使用 ${referenceAverage} ms，B 使用 ${options.averageMs} ms。可重新设定 A。",w*.5f,panel-9,10.5f,ALERT,middle)
        } else text(c,"建议同音高、同元音、相近响度下比较。",w*.5f,panel-9,10.5f,SUBTLE,middle)
        c.restore()
    }

    private val pinch = ScaleGestureDetector(context,object: ScaleGestureDetector.SimpleOnScaleGestureListener(){
        override fun onScaleBegin(detector:ScaleGestureDetector):Boolean {
            lastPinch=true
            pinchY=detector.focusY/d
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
                2 -> {
                    val y=detector.focusY/d
                    moveAxis(view.transform(fraction(pinchY),fraction(y),detector.scaleFactor))
                    pinchY=y
                }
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
    }).apply { isQuickScaleEnabled=false }
    private var scaleLimit=5000f
    private val taps=GestureDetector(context,object: GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e:MotionEvent) = true
        override fun onLongPress(e:MotionEvent) {
            if(analysis || lastPinch || moveMode!=0 || (initY<split && initY<30) ||
                (initY>=split && initY<split+40)) return
            probe=true
            probeX=initX; probeY=initY
            if (!input && initY<split) seekFrom(initX)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            invalidate()
        }
        override fun onDoubleTap(e:MotionEvent):Boolean {
            // Wait for UP. A second horizontal drag must never reset the viewport.
            doubleTap=!analysis && initY>30 && initY !in (split-8)..(split+40)
            return doubleTap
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
            focus!=2 && y<30 && x<44 -> fitPhrase(manual=true)
            focus!=2 && y<30 && x>w-40 -> focus=if(focus==1)0 else 1
            focus!=1 && y in split..(split+40) -> when {
                x>w-49 -> { focus=if(focus==2)0 else 2; analysis=false }
                x>w-123 -> openOptions?.invoke()
                x<8+3*tabSize(w) -> selectTab(((x-8)/tabSize(w)).toInt().coerceIn(0,2))
            }
            analysis && y in actionY..(actionY+36) -> {
                if(x>=w*.51f) reference=null
                else profile?.takeIf { it.voiced }?.let { reference=it;referenceTime=now;referenceAverage=options.averageMs }
            }
            !analysis && y<split && y>30 -> seekFrom(x)
        }
    }

    override fun onTouchEvent(e:MotionEvent):Boolean {
        val x=e.x/d
        val y=e.y/d
        val w=width/d
        val h=height/d
        if (e.actionMasked==MotionEvent.ACTION_DOWN) {
            fromMs=now; initX=x; initY=y; doubleTap=false
            dragStart=view
            lastPinch=false; moveMode=0
            previousScroll=analysisScroll
        }
        if (e.actionMasked==MotionEvent.ACTION_POINTER_DOWN) {
            lastPinch=true
            probe=false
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
                    // Wait through small diagonal starts, then keep one direction until lift.
                    initY in 30f..split && abs(dy)>abs(dx)*1.25f -> if(abs(dy)>=12f) 3 else 0
                    initY in 30f..split && !input -> 2
                    abs(dx)>abs(dy) && !input -> 2
                    else -> 4
                }
            }
            when(moveMode) {
                1 -> ratio=(y/h).coerceIn(.28f,.76f)
                2 -> if(total>0 && scaleX>0) seek?.invoke((fromMs-(dx/scaleX).roundToLong()).coerceIn(0L,total))
                3 -> moveAxis(dragStart.transform(fraction(initY),fraction(y)))
                5 -> analysisScroll=(previousScroll-dy).coerceIn(0f,measureHeight(h)-h)
            }
            invalidate()
        }
        if(e.actionMasked==MotionEvent.ACTION_UP) {
            if(moveMode==0 && !lastPinch && !probe && max(abs(x-initX),abs(y-initY))<=5f) {
                if (doubleTap && initY<split) {
                    fitPhrase(manual=true)
                } else if (doubleTap) configure(options.copy(ceiling=5000))
                else tap(x,y,w)
                performClick()
            }
            prefs.edit().putFloat("ratio",ratio).putBoolean("showSpectrogram",waterfall)
                .putFloat("seconds",seconds)
                .also { if (manualAxis) it.putFloat("viewRows",view.rows).putFloat("viewCenter",view.center) }
                .apply()
        }
        if (e.actionMasked==MotionEvent.ACTION_UP || e.actionMasked==MotionEvent.ACTION_CANCEL) {
            probe=false
            invalidate()
        }
        return true
    }

    init {
        contentDescription="人声音高与频谱。点居中显示当前曲线，上下拖动音区，左右拖动回听，双指缩放，长按读数，点分析进行 A/B 对比"
        isFocusable=true
    }
}
