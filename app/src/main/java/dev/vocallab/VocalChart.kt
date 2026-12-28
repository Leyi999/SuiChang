package dev.vocallab

import android.graphics.*
import kotlin.math.*

/** Draws the off-screen video chart without an Activity or View. */
internal class VocalChart(private val fps:Int, private val waterfall:Boolean, private val options:SpectrumOptions) {
    private val plot=FrequencyPlot()
    private val history = ArrayDeque<VoiceAnalysis.Frame>()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val trace = PitchTrace()
    private var current: VoiceAnalysis.Frame? = null
    private var latest = 0L
    private val axis = PitchAxis()
    private val timesLabel = arrayOf("−6 s","−4 s","−2 s","现在")

    fun reset() {
        history.clear()
        current = null
    }
    fun add(frame: VoiceAnalysis.Frame) {
        if (frame.timeMs < latest || frame.timeMs - latest > 300) reset()
        current = frame
        history.addLast(frame)
        while (history.size>6*fps) history.removeFirst()
        latest = frame.timeMs
    }

    fun draw(canvas: Canvas, width: Float, height: Float, d: Float) {
        if (width <= 60*d || height <= 100*d) return
        val spectrumHeight = minOf(height * .35f, 110*d)
        val left = PitchRange.GUTTER*d
        val right = width - left
        val top = 12*d
        val bottom = height - 42*d - spectrumHeight
        val scale = options.pitchScale
        val step = (bottom-top)/scale.rows
        val mid = (bottom+top)/2
        val center = scale.center
        canvas.save()
        canvas.scale(d,d)
        axis.draw(canvas,width/d,top/d,bottom/d,center,scale.rows)
        canvas.restore()
        line.textSize = 9.6f*d
        line.strokeWidth = .7f*d
        for (i in 0..3) {
            val x = left + i*(right-left)/3
            line.color = SURFACE
            canvas.drawLine(x,top,x,bottom,line)
            line.color = SILVER
            line.textAlign = when (i) { 0 -> Paint.Align.LEFT; 3 -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            canvas.drawText(timesLabel[i],x,bottom+16*d,line)
        }
        canvas.save()
        canvas.clipRect(left,top-2*d,right+2*d,bottom+2*d)
        trace.draw(canvas,history,latest,right,(right-left)/6000f,mid,center,step,1f*d,options,fps)
        current?.takeIf { it.hz>0 }?.let {
            val y = mid - (VoiceAnalysis.midi(it.hz).toFloat()-center)*step
            line.color = RED
            canvas.drawCircle(right,y,d,line)
        }
        canvas.restore()
        canvas.save()
        canvas.scale(d,d)
        val y=bottom/d+28
        val base=height/d-24
        if (waterfall) {
            plot.waterfall(canvas,history,latest-6000+1000/fps,fps,6*fps,left/d,y,right/d,base,options)
        } else {
            val profile=ToneProfile.at(history,history.lastIndex,options.averageMs,false)
            plot.peaks(canvas,current,profile,options,34f,y,right/d,base)
        }
        canvas.restore()
        val level = current?.rmsDb ?: -120.0
        val peak = current?.peakDb ?: -120.0
        val segment = width/48f
        for (i in 0 until 48) {
            val db = -60 + 60.0*i/48
            line.color = when {
                db > level && (db > peak || db + 1.25 < peak) -> SURFACE
                db > -3 -> RED
                db > -12 -> BRIGHT
                else -> SILVER
            }
            canvas.drawRoundRect(segment*i,height-9*d,segment*(i+1)-1.7f*d,
                height-1*d,d,d,line)
        }
    }
}
