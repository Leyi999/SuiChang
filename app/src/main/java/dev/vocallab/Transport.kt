package dev.vocallab

import android.content.Context
import android.graphics.*
import android.view.MotionEvent
import android.view.View
import kotlin.math.*

internal enum class Symbol { LIBRARY, SETTINGS, SOURCE, PLAY, PAUSE, MIX, SHARE, LOGO, RECORD, STOP, CANCEL, RESET, SAVE }

/** Buttons share a single stroke weight at all display densities. */
internal class Key @JvmOverloads constructor(context: Context, symbol: Symbol = Symbol.PLAY, private val caption: Boolean = false) : View(context) {
    var text:CharSequence=""
        set(value) { field=value; invalidate() }
    private var labelColor=SUBTLE
    fun setTextColor(color:Int) { labelColor=color; invalidate() }
    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"
    var symbol = symbol
        set(value) { field=value; invalidate() }
    var lit = false
        set(value) { field=value; invalidate() }
    private val d = resources.displayMetrics.density
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap=Paint.Cap.ROUND; strokeJoin=Paint.Join.ROUND }
    private val path = Path()
    private val rim by lazy {
        SweepGradient(0f,0f,intArrayOf(STEEL,SILVER,EDGE,STEEL,BRIGHT,STEEL,EDGE,SILVER,STEEL),null)
    }
    private val cap by lazy {
        LinearGradient(-9f,-26f,10f,26f,intArrayOf(BRIGHT,SILVER,0xff949aa5.toInt()),
            floatArrayOf(0f,.54f,1f),Shader.TileMode.CLAMP)
    }

    init {
        isFocusable=true
        importantForAccessibility=IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    override fun onDraw(c:Canvas) {
        super.onDraw(c)
        if(caption) {
            pen.style=Paint.Style.FILL
            pen.textAlign=Paint.Align.CENTER
            pen.color=if(lit) INK else labelColor
            pen.textSize=11.5f*d
            c.drawText(text.toString(),width/2f,height-9*d,pen)
        }
        c.save()
        c.translate(width/2f, height/2f - (if (caption) 9*d else 0f))
        val pressed=if (isPressed) .91f else 1f
        val size = d * pressed
        c.scale(size,size)
        pen.strokeWidth=1.65f
        pen.color=if (lit) BRIGHT else SILVER
        pen.style=Paint.Style.STROKE
        fun line(x:Float,y:Float,x2:Float,y2:Float)=c.drawLine(x,y,x2,y2,pen)
        fun rect(x:Float,y:Float,x2:Float,y2:Float,r:Float)=c.drawRoundRect(x,y,x2,y2,r,r,pen)
        fun dot(x:Float,y:Float,r:Float) = c.drawCircle(x,y,r,pen)
        path.reset()
        when(symbol) {
            Symbol.LIBRARY -> {
                rect(-9f,-5f,9f,9f,3f)
                line(-6f,-9f,6f,-9f)
                line(-4f,1f,-4f,3f);line(0f,-1.2f,0f,5.2f);line(4f,.3f,4f,3.7f)
            }
            Symbol.SETTINGS, Symbol.MIX -> {
                if(symbol==Symbol.MIX) c.rotate(-90f)
                for(i in -1..1) {
                    val x=if (i==0) 4f else -3f
                    val y=i*6.8f
                    line(-9f,y,x-2.3f,y); line(x+2.3f,y,9f,y);dot(x,y,2.15f)
                }
            }
            Symbol.SOURCE -> {
                path.moveTo(-3f,5f);path.lineTo(-3f,-7.2f);path.lineTo(8f,-9.5f);path.lineTo(8f,2.8f)
                c.drawPath(path,pen)
                line(-3f,-4f,8f,-6.3f)
                pen.style=Paint.Style.FILL
                c.drawOval(-9.5f,3f,-2f,9.5f,pen);c.drawOval(1.5f,.8f,9f,7.3f,pen)
            }
            Symbol.SHARE -> {
                line(0f,3f,0f,-10f);line(-4.6f,-5.6f,0f,-10f);line(0f,-10f,4.6f,-5.6f)
                path.moveTo(-9f,0f);path.lineTo(-9f,6f);path.quadTo(-9f,9f,-6f,9f)
                path.lineTo(6f,9f);path.quadTo(9f,9f,9f,6f);path.lineTo(9f,0f)
                c.drawPath(path,pen)
            }
            Symbol.RESET -> {
                c.drawArc(-8.5f,-8.5f,8.5f,8.5f,205f,297f,false,pen)
                line(-8.5f,-9f,-8.5f,-3f);line(-8.5f,-3f,-2.5f,-3f)
            }
            Symbol.SAVE -> {
                path.moveTo(-7f,-8f);path.lineTo(-7f,9f);path.lineTo(0f,4.6f)
                path.lineTo(7f,9f);path.lineTo(7f,-8f);path.quadTo(7f,-10f,5f,-10f)
                path.lineTo(-5f,-10f);path.quadTo(-7f,-10f,-7f,-8f)
                c.drawPath(path,pen)
                if (lit) { line(-3f,-3f,0f,.2f);line(0f,.2f,3.5f,-4.5f) }
            }
            Symbol.PLAY -> {
                pen.style=Paint.Style.FILL_AND_STROKE
                path.moveTo(-6f,-8f);path.lineTo(8f,0f);path.lineTo(-6f,8f);path.close();c.drawPath(path,pen)
            }
            Symbol.PAUSE -> {
                pen.style=Paint.Style.FILL
                rect(-7f,-9f,-2f,9f,1.5f);rect(2f,-9f,7f,9f,1.5f)
            }
            Symbol.LOGO -> {
                // Five slanted bars mirror the launcher glyph.
                c.skew(-.23f,0f)
                pen.strokeCap=Paint.Cap.BUTT
                pen.strokeWidth=3.2f
                pen.color=SILVER
                line(-10f,-3f,-10f,4f); line(-5f,-8f,-5f,9f)
                line(5f,-6f,5f,6f); line(10f,-4f,10f,2f)
                pen.color=RED
                line(0f,-12f,0f,12f)
            }
            else -> {
                val s=min(1f,minOf(height,width)/(68f*d))
                c.scale(s,s)
                pen.shader=rim
                pen.strokeWidth=1.25f
                dot(0f,0f,31.5f)
                pen.style=Paint.Style.FILL
                pen.shader=cap
                dot(0f,0f,27.5f)
                pen.shader=null
                pen.color=if (symbol==Symbol.STOP) RED else DESK
                when (symbol) {
                    Symbol.CANCEL -> { pen.strokeWidth=2.8f;line(-7f,-7f,7f,7f);line(7f,-7f,-7f,7f) }
                    Symbol.STOP -> rect(-10f,-10f,10f,10f,2f)
                    else -> {
                        rect(-5f,-13f,5f,4f,5f)
                        pen.style=Paint.Style.STROKE
                        pen.strokeWidth=2.3f
                        c.drawArc(-9f,-9f,9f,9f,0f,180f,false,pen)
                        line(0f,9f,0f,13f);line(-4f,13f,4f,13f)
                    }
                }
            }
        }
        c.restore()
    }
}

internal class TakeWave(context: Context): View(context) {
    private val p=Paint(Paint.ANTI_ALIAS_FLAG)
    private val d=resources.displayMetrics.density
    var samples=FloatArray(0)
    var cursor=0L
    var duration=0L
    var seek: ((Long)->Unit)?=null
    init { contentDescription="整段录音波形，拖动定位" }
    override fun onDraw(c:Canvas) {
        val h=height/2f
        val w=width.toFloat()
        if (w<4*d) return
        val at=if (duration==0L) 0f else cursor*w/duration
        p.strokeWidth=1.8f*d
        p.strokeCap=Paint.Cap.ROUND
        val size=(w/(d*3)).toInt()
        for (i in 0 until size) {
            val x=(i+.5f)*w/size
            val n=(i*samples.size)/size
            val s=(samples.getOrNull(n) ?: 0f).coerceIn(0f,1f)
            val y=h*(.06f+.66f*sqrt(s))
            p.color=if(x<at) INK else STEEL
            c.drawLine(x,h-y,x,h+y,p)
        }
        p.color=RED
        c.drawLine(at,3*d,at,height-3*d,p)
    }
    override fun onTouchEvent(event:MotionEvent):Boolean {
        if (!isEnabled || duration==0L) return false
        if(event.actionMasked!=MotionEvent.ACTION_CANCEL) seek?.invoke((event.x/width).coerceIn(0f,1f).times(duration).roundToLong())
        if(event.actionMasked==MotionEvent.ACTION_UP) performClick()
        return true
    }
    override fun performClick():Boolean { super.performClick();return true }
}
