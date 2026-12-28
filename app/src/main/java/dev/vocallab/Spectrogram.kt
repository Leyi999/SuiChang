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

    fun draw(c:Canvas, frames:Iterable<VoiceAnalysis.Frame>, startMs:Long, fps:Int, columns:Int,
             left:Float, top:Float, right:Float, bottom:Float, options:SpectrumOptions) {
        val rows=options.bins
        pixels.fill(SpectrogramPalette[0],0,columns*rows)
        for (frame in frames) {
            val col=((frame.timeMs-startMs)*fps/1000f).roundToInt()
            if (col !in 0 until columns) continue
            for (i in 0 until rows) {
                val t=((frame.spectrum[i]+83+options.gain)*1.38f).toInt().coerceIn(0,100)
                pixels[(rows-1-i)*columns+col]=SpectrogramPalette[t]
            }
        }
        image.setPixels(pixels,0,columns,0,0,columns,rows)
        src.set(0,0,columns,rows)
        dst.set(left,top,right,bottom)
        c.drawBitmap(image,src,dst,paint)
    }
}
