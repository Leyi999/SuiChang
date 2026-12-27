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
    private val area = Path()
    private val wave = Path()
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
    private var waterfall = prefs.getBoolean("waterfall",false)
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
    private val spectra = Bitmap.createBitmap(490,160,Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(490 * 160)
    private val colors = IntArray(101) { i ->
        val palette = intArrayOf(0xff0d1625.toInt(),0xff18305a.toInt(),0xff2962ac.toInt(),
            0xff39c2e1.toInt(),SEA,0xffffd078.toInt(),0xffff9561.toInt())
        val f = i*.06f
        val n = f.toInt().coerceAtMost(5)
        interpolate(palette[n],palette[n+1],f-n)
    }

    private fun interpolate(a: Int, b: Int, f: Float): Int {
        fun part(x:Int,y:Int) = (x+(y-x)*f).roundToInt()
        return Color.rgb(part(Color.red(a),Color.red(b)),part(Color.green(a),Color.green(b)),
            part(Color.blue(a),Color.blue(b)))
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
        invalidate()
    }

    private fun follow(f: VoiceAnalysis.Frame?) {
        active = f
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
        val index = review.binarySearchBy(now) { it.timeMs }
        val at = if (index >= 0) index else (-index-1).coerceAtMost(review.lastIndex)
        follow(review.getOrNull(at))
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
        val readout = when { h<280 -> 0f; h<400 -> 49f; else -> 63f }
        rulerH=readout
        if (readout>0) drawReadout(c,w,readout)
        val chartSpace=h-readout
        split = when {
            focus==1 -> h
            focus==2 -> readout
            chartSpace<244 -> readout + chartSpace*.56f
            else -> readout+(chartSpace*ratio).coerceIn(138f,chartSpace-104f)
        }
        val left=34f
        val right=w-34f
        visibleWidth=right-left
        scaleX=visibleWidth/(seconds*1000)
        cursorX=left + visibleWidth * (if(input) .82f else .5f)
        if (focus!=2) drawPitch(c,w,readout,split,left,right)
        if (focus!=1) drawFrequency(c,w,split,h)
        if (focus==0) {
            fill(c,w/2-14,split-1.5f,w/2+14,split+1.5f,0xff5c6c7e.toInt(),2f)
        }
        c.restore()
    }

    private fun drawReadout(c:Canvas,w:Float,h:Float) {
        val f=active
        val valid=f!=null && f.hz>0
        val note=if (valid) names[VoiceAnalysis.midi(f!!.hz).roundToInt()] else "—"
        val cents=if(valid) VoiceAnalysis.cents(f!!.hz) else 0
        val mid=h*.5f
        val compact=w<350
        text(c,note,14f,mid+13,if(note.length>2) 31f else 39f,SEA,face=bold)
        val x=if(compact) 79f else 89f
        text(c,if(valid) decimal(f!!.hz)+" Hz" else "— Hz",x,mid-2,14f,INK)
        text(c,if(valid) (if(cents>0) "+" else "")+cents+" 音分" else "— 音分",x,mid+15,12f,
            if (!valid) SUBTLE else if (abs(cents)<=10) SEA else SUN)
        val left=if(compact) 161f else 181f
        val right=w-18
        val half=(right-left)/2
        val center=left+half
        if (half<25) return
        for(i in -10..10) {
            val xx=center+half*i/10
            val bar=when { i==0 -> 9f; i%5==0 -> 6f; else -> 3f }
            line(c,xx,mid-6-bar,xx,mid-6+bar,if(i==0)SEA else 0xff56687f.toInt(),if(i==0) 2f else 1.2f)
        }
        if (valid) {
            val xx=center+half*cents/50
            dot(c,xx,mid-6,8f,0x305be3bc)
            dot(c,xx,mid-6,4.3f,if(abs(cents)<=10)SEA else SUN)
        }
        text(c,"偏低",left-4,mid+16,10f,SUBTLE)
        text(c,"准",center,mid+16,10f,SEA,Paint.Align.CENTER)
        text(c,"偏高",right+4,mid+16,10f,SUBTLE,Paint.Align.RIGHT)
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
            dot(c,cursorX,cy,9f,0x4646e0bd); dot(c,cursorX,cy,4.7f,INK); dot(c,cursorX,cy,3.2f,SEA)
        }
        c.restore()
        fill(c,cursorX-26,y+3,cursorX+26,top-3,0xff3e3431.toInt(),6f)
        text(c,clock(now)+"."+(now/100%10),cursorX,y+16,11f,SUN,centered)
    }

    private var rulerH = 63f
    private var target = 0
    private var pathShader: Shader? = null
    private var shaderY = 0f
    private var shaderB = 0f
    private fun drawFrequency(c:Canvas,w:Float,y:Float,h:Float) {
        val left=34f
        val right=w-14
        val top=y+36
        val b=h-21
        val span=right-left
        if (b<=top+10) return
        fill(c,0f,y,w,h,DESK)
        line(c,0f,y,w,y,ACCENT)
        text(c,"频谱",14f,y+23,13f,INK)
        val anchor=right-40
        for(i in 0..1) {
            val on=waterfall==(i==1)
            val x=anchor-90+45*i
            fill(c,x,y+7,x+44,y+29,if(on)0xff22413f.toInt() else PIANO,6f)
            text(c,if(i==0)"频峰" else "声谱",x+22,y+22,11f,if(on)SEA else SUBTLE,Paint.Align.CENTER)
        }
        text(c,if(focus==2)"还原" else "全屏",right,y+22,11f,SEA,Paint.Align.RIGHT)
        val data=active
        val rms=data?.rmsDb ?: -120.0
        if (w>=326) text(c,if (rms<=-119) "−∞ dBFS" else db(rms)+" dBFS",
            55f,y+23,11f,if(data?.nearFull==true)RED else SUBTLE)
        fill(c,left,top,right,b,DARK,3f)
        val range=b-top
        if(waterfall) {
            // The waterfall uses the pitch trace's time axis with the same cursor.
            val edge=w-34f
            val start=now-((cursorX-left)/scaleX).roundToLong()
            val columns=(seconds*40).roundToInt().coerceIn(2,480)
            pixels.fill(colors[0],0,columns*160)
            val list:Iterable<VoiceAnalysis.Frame> = if(input) live else review
            for (frame in list) {
                val col=((frame.timeMs-start)/25f).roundToInt()
                if (col !in 0 until columns) continue
                for (i in 0..159) {
                    val t=((frame.spectrum[i]+83)*1.38f).toInt().coerceIn(0,100)
                    pixels[(159-i)*columns+col]=colors[t]
                }
            }
            spectra.setPixels(pixels,0,columns,0,0,columns,160)
            p.color=INK; p.isFilterBitmap=true
            c.drawBitmap(spectra,Rect(0,0,columns,160),RectF(left,top,edge,b),p)
            val n=if(range>104) 4 else 2
            for (i in 0..n) {
                val yy=b-range*i/n
                text(c,if(i==0)"0" else "${i*8/n}k",left-6,yy+4,10f,SUBTLE,Paint.Align.RIGHT)
                line(c,left,yy,edge,yy,0x205c6c85)
            }
            line(c,cursorX,top,cursorX,b,SUN,1f)
            text(c,"频率 / Hz",left,b+15,10f,SUBTLE)
            text(c,"弱",edge-112,b+15,10f,SUBTLE)
            for(i in 0..80) fill(c,edge-95+i,b+8,edge-94+i,b+13,colors[10+i])
            text(c,"强",edge,b+15,10f,SUBTLE,Paint.Align.RIGHT)
            return
        }
        fun dbY(level:Float)=top-level.coerceIn(-84f,0f)/84f*range
        // Expand the lowest two octaves of the visible kHz range to separate low partials.
        fun fx(hz:Float) = left + span * when {
            hz<1000 -> hz*.00033f
            hz<4000 -> .33f+(hz-1000)*.00013f
            else -> .72f+(hz-4000)*.00007f
        }
        for (db in if(range<100) listOf(0,-42,-84) else listOf(0,-21,-42,-63,-84)) {
            val yy=dbY(db.toFloat())
            text(c,db.toString(),left-6,yy+4,10f,SUBTLE,Paint.Align.RIGHT)
            line(c,left,yy,right,yy,GRID)
        }
        for(hz in intArrayOf(0,500,1000,2000,4000,6000,8000)) {
            val x=fx(hz.toFloat())
            val label=when { hz==0 -> "0 Hz"; hz<1000->"$hz"; else -> "${hz/1000}k" }
            line(c,x,top,x,b,GRID)
            text(c,label,x,b+15,10f,SUBTLE,when(hz){0->Paint.Align.LEFT;8000->Paint.Align.RIGHT;else->Paint.Align.CENTER})
        }
        if(data==null) return
        var lastLabel=0f
        wave.reset()
        for(i in data.spectrum.indices) {
            val x=fx((i+.5f)*50)
            val yy=dbY(data.spectrum[i])
            if(i==0) wave.moveTo(x,yy) else wave.lineTo(x,yy)
        }
        area.set(wave)
        area.lineTo(right,b); area.lineTo(left,b); area.close()
        if(top!=shaderY || b!=shaderB || pathShader==null) {
            shaderY=top; shaderB=b
            pathShader=LinearGradient(0f,top,0f,b,0xab54e4d1.toInt(),0x16549bff,Shader.TileMode.CLAMP)
        }
        p.color=INK; p.shader=pathShader; c.drawPath(area,p); p.shader=null
        p.style=Paint.Style.STROKE; p.color=0xff80d7fa.toInt(); p.strokeWidth=1.5f
        c.drawPath(wave,p); p.style=Paint.Style.FILL
        for(i in data.harmonics.indices) {
            val db=data.harmonics[i]
            val hz=data.hz.toFloat()*(i+1)
            if(db < -72 || hz>8000 || hz<=0) continue
            val x=fx(hz)
            val yy=dbY(db)
            val color=if(i==0) SEA else SUN
            line(c,x,yy,x,b,if(i==0)0x9955e6c0.toInt() else 0x65ffc889)
            dot(c,x,yy,if(i==0)3.2f else 2.3f,color)
            if(x-lastLabel>20 || (i%2==1 && x-lastLabel>14)) {
                text(c,"H${i+1}",x,maxOf(top+9,yy-6),10f,color,Paint.Align.CENTER)
                lastLabel=x
            }
        }
    }

    private val pinch = ScaleGestureDetector(context,object: ScaleGestureDetector.SimpleOnScaleGestureListener(){
        override fun onScaleBegin(detector:ScaleGestureDetector):Boolean {
            lastPinch=true
            target=if (detector.currentSpanX>detector.currentSpanY) 1 else 2
            return true
        }
        override fun onScale(detector:ScaleGestureDetector):Boolean {
            if (target==1) seconds=(seconds/detector.scaleFactor).coerceIn(2f,12f)
            else rows=(rows/detector.scaleFactor).coerceIn(10f,42f)
            invalidate()
            return true
        }
    })
    private val taps=GestureDetector(context,object: GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e:MotionEvent) = true
        override fun onDoubleTap(e:MotionEvent):Boolean {
            if (abs(e.y/d-split)<16 || e.y/d<rulerH+25) return false
            centered=false; pinned=false; rows=24f; seconds=6f; ratio=.59f
            follow(active); invalidate()
            return true
        }
    })

    override fun performClick():Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(e:MotionEvent):Boolean {
        val x=e.x/d
        val y=e.y/d
        val w=width/d
        val h=height/d
        if (e.actionMasked==MotionEvent.ACTION_DOWN) {
            fromMs=now; fromCenter=center; initX=x; initY=y
            lastPinch=false; moveMode=0
        }
        pinch.onTouchEvent(e)
        taps.onTouchEvent(e)
        if(e.actionMasked==MotionEvent.ACTION_MOVE && !lastPinch) {
            val dx=x-initX
            val dy=y-initY
            if(moveMode==0 && max(abs(dx),abs(dy))>5f) {
                moveMode=when {
                    focus==0 && abs(initY-split)<17 && abs(initX-w/2)<64 -> 1
                    abs(dx)>abs(dy) && !input -> 2
                    initY<split && abs(dy)>=abs(dx) -> 3
                    else->4
                }
            }
            when(moveMode) {
                1 -> ratio=((y-rulerH)/(h-rulerH)).coerceIn(.28f,.76f)
                2 -> if(total>0 && scaleX>0) seek?.invoke((fromMs-(dx/scaleX).roundToLong()).coerceIn(0L,total))
                3 -> { center=(fromCenter+dy/step).coerceIn(28f,90f); pinned=true }
            }
            invalidate()
        }
        if(e.actionMasked==MotionEvent.ACTION_UP) {
            if(moveMode==0 && !lastPinch) {
                when {
                    focus!=2 && y in (rulerH-4)..(rulerH+32) && x>w-50 -> focus=if(focus==1)0 else 1
                    focus!=1 && y in split..(split+34) && x>w-49 -> focus=if(focus==2)0 else 2
                    focus!=1 && y in split..(split+34) && x>w-147 -> waterfall=x>w-99
                    !input && total>0 && scaleX>0 && y<split && y>rulerH+20 ->
                        seek?.invoke((now+((x-cursorX)/scaleX).roundToLong()).coerceIn(0L,total))
                }
                performClick()
            }
            prefs.edit().putFloat("ratio",ratio).putBoolean("waterfall",waterfall)
                .putFloat("rows",rows).putFloat("seconds",seconds).apply()
            invalidate()
        }
        return true
    }

    init {
        contentDescription="人声音高与频谱。拖动查看，双指缩放，双击复位"
        isFocusable=true
    }
}
