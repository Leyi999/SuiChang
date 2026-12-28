package dev.vocallab

import android.graphics.*
import kotlin.math.abs
import kotlin.math.roundToInt

/** Fixed views leave room outside their edge labels. No input from the pitch detector. */
internal enum class PitchScale(val center: Float, val rows: Float, val title: String) {
    PRACTICE(55f, 50f, "G1–G5"),
    WIDE(57.5f, 65f, "D1–F6")
}

internal object PitchRange {
    const val GUTTER = 23f

    // Zooming out always returns to a known range, even after inspecting an extreme note.
    fun centered(request: Float, rows: Float): Float {
        val home = PitchScale.PRACTICE
        val wide = PitchScale.WIDE
        if (rows >= home.rows) {
            val fraction = ((rows-home.rows)/(wide.rows-home.rows)).coerceIn(0f,1f)
            return home.center + (wide.center-home.center)*fraction
        }
        val travel = (home.rows-rows)*.5f
        return request.coerceIn(maxOf(25f+rows/2, home.center-2*travel),
            minOf(90f-rows/2, home.center+2*travel))
    }

    // Independent of the current note. A sharp must never displace a scale label.
    fun label(midi: Int, step: Float): Boolean = when (midi % 12) {
        0 -> true
        7 -> step >= 2.4f
        4 -> step >= 3.3f
        2,9 -> step >= 4.1f
        5,11 -> step >= 4.7f
        else -> false
    }

    fun font(step: Float) = (step*1.05f).coerceIn(6.7f,9.4f)

    // Extra spacing between the glyphs for B/C and E/F at the smallest sizes.
    fun labelOffset(midi: Int, step: Float): Float {
        if (step < 4.7f || step >= 10f) return 0f
        val extra = minOf(step*.13f, (10f-step)*.31f)
        return when (midi % 12) {
            11,4 -> extra
            0,5 -> -extra
            else -> 0f
        }
    }

    // A momentary loss may be drawn across only if energy persisted at that note.
    // The missing frame itself keeps its unvoiced reading.
    fun joins(previous: Float, pitch: Float, elapsed: Long, gap: Boolean): Boolean =
        previous > 0 && elapsed in 1..55 && abs(previous - pitch) < (if (gap) 1.5f else 4.5f)
}

/** Labels and grid are painted separately from every moving element. Units are dp. */
internal class PitchAxis {
    private val names = Array(128) { VoiceAnalysis.note(it) }
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    fun draw(c: Canvas, w: Float, top: Float, bottom: Float, center: Float, rows: Float) {
        val left = PitchRange.GUTTER
        val right = w-left
        val mid = (top+bottom)*.5f
        val step = (bottom-top)/rows
        val size = PitchRange.font(step)
        pen.textSize = size
        pen.color = PANEL
        c.drawRect(0f,top,w,bottom,pen)
        pen.color = DESK
        c.drawRect(left,top,right,bottom,pen)
        val first = maxOf(0,kotlin.math.ceil(center-rows/2).toInt())
        val last = minOf(127,(center+rows/2).toInt())
        for (midi in first..last) {
            val y = mid-(midi-center)*step
            val octave = midi%12==0
            pen.strokeWidth = if (octave) .63f else .4f
            pen.color = if (octave) 0xff363940.toInt() else 0xff24262b.toInt()
            c.drawLine(left,y,right,y,pen)
            if (!PitchRange.label(midi,step)) continue
            val row = y+PitchRange.labelOffset(midi,step)
            if (row<top+size*.44f || row>bottom-size*.44f) continue
            pen.color = if (octave) INK else SUBTLE
            val baseline = row+size*.35f
            c.drawText(names[midi],left/2,baseline,pen)
            c.drawText(names[midi],w-left/2,baseline,pen)
        }
    }
}

/** Shared time and note projection for live practice, review and video. */
internal class PitchTrace {
    private val path = Path()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val backdrop by lazy { NoteBackdrop() }

    fun draw(canvas: Canvas, frames: Iterable<VoiceAnalysis.Frame>, now: Long, cursor: Float,
             pixelsPerMs: Float, mid: Float, center: Float, step: Float, width: Float,
             options: SpectrumOptions, fps: Int) {
        if (options.pitchBackdrop)
            backdrop.draw(canvas,frames,now,cursor,pixelsPerMs,mid,center,step,options.gain,fps)
        path.reset()
        var prev = 0f
        var last = 0L
        var gap = false
        for (frame in frames) {
            if (frame.hz <= 0) {
                if (prev > 0 && (frame.rmsDb < -50 || frame.noteDb[prev.roundToInt()] < -55)) prev = 0f
                gap = true
                continue
            }
            val note = VoiceAnalysis.midi(frame.hz).toFloat()
            val x = cursor + (frame.timeMs - now) * pixelsPerMs
            val y = mid - (note - center) * step
            if (PitchRange.joins(prev,note,frame.timeMs-last,gap)) path.lineTo(x,y)
            else path.moveTo(x,y)
            prev = note
            last = frame.timeMs
            gap = false
        }
        if (options.pitchBackdrop) {
            pen.color = 0xaa101113.toInt()
            pen.strokeWidth = width * 1.9f
            canvas.drawPath(path,pen)
        }
        pen.color = BRIGHT
        pen.strokeWidth = width
        canvas.drawPath(path,pen)
    }
}

/** Each row is centered exactly on a MIDI note. Time columns share the pitch cursor. */
private class NoteBackdrop {
    private val bitmap = Bitmap.createBitmap(640,128,Bitmap.Config.ARGB_8888)
    private val pixels = IntArray(bitmap.width * bitmap.height)
    private val pen = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 148 }
    private val src = Rect()
    private val dst = RectF()
    private val clip = Rect()
    private val colors = IntArray(101) { i ->
        (SpectrogramPalette[i] and 0xffffff) or ((i * 255 / 100) shl 24)
    }

    fun draw(c: Canvas, frames: Iterable<VoiceAnalysis.Frame>, now: Long, cursor: Float,
             scale: Float, mid: Float, center: Float, step: Float, gain: Int, fps: Int) {
        if (!c.getClipBounds(clip)) return
        val dx = scale * 1000 / fps
        val columns = (kotlin.math.ceil(clip.width()/dx).toInt()+2).coerceIn(1,bitmap.width)
        val left = cursor - kotlin.math.ceil((cursor-clip.left)/dx)*dx
        pixels.fill(0,0,columns*128)
        for (f in frames) {
            val col = ((cursor-left+(f.timeMs-now)*scale)/dx).roundToInt()
            if (col !in 0 until columns) continue
            for (note in f.noteDb.indices) {
                val level = ((f.noteDb[note]+gain+83)*1.38f).toInt().coerceIn(0,100)
                pixels[(127-note)*columns+col] = colors[level]
            }
        }
        bitmap.setPixels(pixels,0,columns,0,0,columns,128)
        src.set(0,0,columns,128)
        dst.set(left-dx/2,mid-(127.5f-center)*step,left+(columns-.5f)*dx,mid+(center+.5f)*step)
        c.drawBitmap(bitmap,src,dst,pen)
    }
}
