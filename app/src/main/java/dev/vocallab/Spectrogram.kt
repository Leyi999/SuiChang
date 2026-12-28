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
    // Luminance increases with energy, including the strongest bins.
    private val palette=intArrayOf(0xff121316.toInt(),0xff282b31.toInt(),0xff454a54.toInt(),
        STEEL,0xff989fac.toInt(),SILVER,BRIGHT)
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
             left:Float, top:Float, right:Float, bottom:Float, options:SpectrumOptions) {
        val rows=options.bins
        pixels.fill(colors[0],0,columns*rows)
        for (frame in frames) {
            val col=((frame.timeMs-startMs)*fps/1000f).roundToInt()
            if (col !in 0 until columns) continue
            for (i in 0 until rows) {
                val t=((frame.spectrum[i]+83+options.gain)*1.38f).toInt().coerceIn(0,100)
                pixels[(rows-1-i)*columns+col]=colors[t]
            }
        }
        image.setPixels(pixels,0,columns,0,0,columns,rows)
        src.set(0,0,columns,rows)
        dst.set(left,top,right,bottom)
        c.drawBitmap(image,src,dst,paint)
    }
}
