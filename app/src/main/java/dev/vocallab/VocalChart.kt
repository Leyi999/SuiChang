package dev.vocallab

import android.graphics.*
import kotlin.math.*

internal const val MIDNIGHT = 0xFF0B131D.toInt()
internal const val PANEL = 0xFF152230.toInt()
internal const val SURFACE = 0xFF223448.toInt()
internal const val MINT = 0xFF5BE3BC.toInt()
internal const val INK = 0xFFF4F7FB.toInt()
internal const val MUTED = 0xFFA6B9CB.toInt()
internal const val WARM = 0xFFFFB782.toInt()
internal const val CORAL = 0xFFFF817F.toInt()


/** Draws the off-screen video chart without an Activity or View. */
internal class VocalChart(private val fps:Int, waterfall:Boolean) {
    private val waterfallImage = if (waterfall) Spectrogram() else null
    private val history = ArrayDeque<VoiceAnalysis.Frame>()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val labels = arrayOf("0", "2", "4", "6", "8 kHz")
    private val harmonicLabels = Array(8) { "H" + (it+1) }
    private val silhouette = Path()
    private val times = LongArray(400)
    private val pitches = FloatArray(times.size)
    private var next = 0
    private var size = 0
    private var center = 60
    private var current: VoiceAnalysis.Frame? = null
    private var latest = 0L
    private var started = false
    private val noteNames = Array(128) { VoiceAnalysis.note(it) }
    private val timesLabel = arrayOf("−6 s","−4 s","−2 s","现在")

    fun reset() {
        history.clear()
        next = 0
        size = 0
        latest = 0
        center = 60
        current = null
        started = false
    }
    fun add(frame: VoiceAnalysis.Frame) {
        if (frame.timeMs < latest || frame.timeMs - latest > 300) reset()
        current = frame
        if (waterfallImage!=null) {
            history.addLast(frame)
            while (history.size>6*fps) history.removeFirst()
        }
        latest = frame.timeMs
        val midi = if (frame.hz > 0) VoiceAnalysis.midi(frame.hz).toFloat() else 0f
        if (midi > 0 && (!started || abs(midi-center) > 7.5f)) {
            center = (midi/3).roundToInt()*3
            started = true
        }
        times[next] = latest
        pitches[next] = midi
        next = (next+1) % times.size
        size = min(times.size,size+1)
    }
    fun draw(canvas: Canvas, width: Float, height: Float, d: Float) {
        if (width <= 60*d || height <= 100*d) return
        val spectrumHeight = minOf(height * .35f, 110*d)
        val left = 32*d
        val right = width - 6*d
        val top = 12*d
        val bottom = height - 42*d - spectrumHeight
        val step = (bottom-top)/18
        val mid = (bottom+top)/2
        line.textSize = 10.5f*d
        line.strokeWidth = d
        line.textAlign = Paint.Align.LEFT
        for (i in -3..3) {
            val y = mid - 3*i*step
            line.color = if (i==0) 0xFF3E5969.toInt() else SURFACE
            canvas.drawLine(left,y,right,y,line)
            line.color = MUTED
            canvas.drawText(noteNames[center+3*i],0f,y+3.6f*d,line)
        }
        for (i in 0..3) {
            val x = left + i*(right-left)/3
            line.color = SURFACE
            canvas.drawLine(x,top,x,bottom,line)
            line.color = MUTED
            line.textAlign = when (i) { 0 -> Paint.Align.LEFT; 3 -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            canvas.drawText(timesLabel[i],x,bottom+16*d,line)
        }
        canvas.save()
        canvas.clipRect(left-4*d,top-5*d,right+5*d,bottom+5*d)
        line.color = MINT
        line.strokeWidth = 2.5f*d
        var prev = 0f
        var prevX = 0f
        var prevY = 0f
        for (i in 0 until size) {
            val at = (next-size+i+times.size)%times.size
            val age = latest-times[at]
            if (age > 6000) continue
            val value = pitches[at]
            if (value > 0) {
                val x = right-(right-left)*age/6000f
                val y = mid-(value-center)*step
                if (prev > 0 && abs(prev-value) < 5) canvas.drawLine(prevX,prevY,x,y,line)
                else canvas.drawPoint(x,y,line)
                if (age == 0L) {
                    line.color = 0x405BE3BC
                    canvas.drawCircle(x,y,8*d,line)
                    line.color = MINT
                    canvas.drawCircle(x,y,4*d,line)
                }
                prevX = x
                prevY = y
            }
            prev = value
        }
        canvas.restore()
        if (waterfallImage!=null) {
            val y=bottom+28*d
            val base=height-24*d
            waterfallImage.draw(canvas,history,latest-6000+1000/fps,fps,6*fps,left,y,right,base)
            line.textAlign=Paint.Align.LEFT
            line.textSize=9.3f*d
            line.strokeWidth=.6f*d
            for (i in 0..2) {
                val at=base-(base-y)*i/2
                line.color=MUTED
                canvas.drawText(if (i==0) "0" else "${4*i}k",0f,at+3*d,line)
                line.color=0x425b7694
                canvas.drawLine(left,at,right,at,line)
            }
        } else drawSpectrum(canvas,width,bottom+24*d,height-21*d,d)
        val level = current?.rmsDb ?: -120.0
        val peak = current?.peakDb ?: -120.0
        val segment = width/48f
        for (i in 0 until 48) {
            val db = -60 + 60.0*i/48
            line.color = when {
                db > level && (db > peak || db + 1.25 < peak) -> SURFACE
                db > -3 -> CORAL
                db > -12 -> WARM
                else -> MINT
            }
            canvas.drawRoundRect(segment*i,height-9*d,segment*(i+1)-1.7f*d,
                height-1*d,d,d,line)
        }
    }

    private fun drawSpectrum(canvas: Canvas, width: Float, top: Float, bottom: Float, d: Float) {
        val row = top+12*d
        val chartTop = row+7*d
        val base = bottom-13*d
        if (base <= chartTop+6*d) return
        val left = 32*d
        val right = width-6*d
        line.textAlign = Paint.Align.LEFT
        line.textSize = 11*d
        line.color = INK
        canvas.drawText("频谱",0f,row,line)
        line.color = MUTED
        line.textSize = 10*d
        val first = max(42*d, width - min(206*d,width-42*d))
        val cell = (width-first)/8
        line.textAlign = Paint.Align.CENTER
        val f = current
        for (i in harmonicLabels.indices) {
            val value = f?.harmonics?.get(i) ?: -120f
            line.color = if (value < -72) MUTED else if (i == 0) MINT else WARM
            canvas.drawText(harmonicLabels[i], first+(i+.5f)*cell, row, line)
        }
        line.textSize = 9.5f*d
        line.textAlign = Paint.Align.LEFT
        line.color = MUTED
        canvas.drawText("0",0f,chartTop+4*d,line)
        canvas.drawText("−72",0f,base,line)
        line.strokeWidth = d
        for (i in 0..4) {
            val x = left+(right-left)*i/4
            line.color = SURFACE
            canvas.drawLine(x, chartTop, x, base, line)
            line.color = MUTED
            line.textAlign = when (i) {
                0 -> Paint.Align.LEFT
                4 -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            canvas.drawText(labels[i],x,bottom,line)
        }
        line.color = SURFACE
        canvas.drawLine(left,base,right,base,line)
        canvas.drawLine(left,chartTop,right,chartTop,line)
        if (f == null) return
        val scale = (right-left)/f.spectrum.size
        silhouette.reset()
        silhouette.moveTo(left,base)
        for (i in f.spectrum.indices) {
            val x = left + (i+.5f)*scale
            val y = chartTop - f.spectrum[i].coerceIn(-72f,0f)/72f*(base-chartTop)
            silhouette.lineTo(x,y)
        }
        silhouette.lineTo(right,base)
        line.style = Paint.Style.FILL
        line.color = 0x384ECFFF
        canvas.drawPath(silhouette,line)
        line.style = Paint.Style.STROKE
        line.strokeWidth = 1.25f*d
        line.color = 0xFF7FC5EC.toInt()
        canvas.drawPath(silhouette,line)
        line.style = Paint.Style.FILL
        for (i in f.harmonics.indices) {
            if (f.harmonics[i] < -72f) continue
            val x = left+f.hz.toFloat()*(i+1)*(right-left)/8000f
            val y = chartTop - f.harmonics[i].coerceIn(-72f,0f)/72f*(base-chartTop)
            if (x > right || x < left) continue
            line.color = if (i==0) MINT else WARM
            canvas.drawCircle(x,y,if (i==0) 2.7f*d else 2f*d,line)
        }
    }
}
