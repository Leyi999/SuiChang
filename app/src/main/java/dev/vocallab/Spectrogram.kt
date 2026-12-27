package dev.vocallab

import android.graphics.*
import kotlin.math.roundToInt

/** Same 160 frequency bins and dB palette for the practice screen and exported movies. */
internal class Spectrogram {
    private val image=Bitmap.createBitmap(480,160,Bitmap.Config.ARGB_8888)
    private val pixels=IntArray(480*160)
    private val paint=Paint(Paint.FILTER_BITMAP_FLAG)
    private val src=Rect()
    private val dst=RectF()
    private val palette=intArrayOf(0xff0d1625.toInt(),0xff18305a.toInt(),0xff2962ac.toInt(),
        0xff39c2e1.toInt(),SEA,0xffffd078.toInt(),0xffff9561.toInt())
    val colors=IntArray(101) { i ->
        val f=i*.06f
        val n=f.toInt().coerceAtMost(5)
        interpolate(palette[n],palette[n+1],f-n)
    }

    private fun interpolate(a:Int,b:Int,f:Float):Int {
        fun part(x:Int,y:Int)=(x+(y-x)*f).roundToInt()
        return Color.rgb(part(Color.red(a),Color.red(b)),part(Color.green(a),Color.green(b)),
            part(Color.blue(a),Color.blue(b)))
    }

    fun draw(c:Canvas, frames:Iterable<VoiceAnalysis.Frame>, startMs:Long, fps:Int, columns:Int,
             left:Float, top:Float, right:Float, bottom:Float) {
        pixels.fill(colors[0],0,columns*160)
        for (frame in frames) {
            val col=((frame.timeMs-startMs)*fps/1000f).roundToInt()
            if (col !in 0 until columns) continue
            for (i in 0..159) {
                val t=((frame.spectrum[i]+83)*1.38f).toInt().coerceIn(0,100)
                pixels[(159-i)*columns+col]=colors[t]
            }
        }
        image.setPixels(pixels,0,columns,0,0,columns,160)
        src.set(0,0,columns,160)
        dst.set(left,top,right,bottom)
        c.drawBitmap(image,src,dst,paint)
    }
}
