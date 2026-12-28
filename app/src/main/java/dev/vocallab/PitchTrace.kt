package dev.vocallab

import android.graphics.*
import kotlin.math.abs
import kotlin.math.roundToInt

/** A continuous, user-controlled vertical axis, measured in semitones. */
internal data class PitchViewport(val center: Float = 60f, val rows: Float = 32f) {
    fun noteAt(fraction: Float) = center + (.5f-fraction)*rows

    // Pin the pitch under the old finger midpoint to the new midpoint. Also handles pure pan.
    fun transform(from: Float, to: Float, scale: Float = 1f): PitchViewport {
        val span = (rows/scale).coerceIn(10f,65f)
        val next = noteAt(from) - (.5f-to)*span
        return bounded(next,span)
    }

    companion object {
        // One semitone of padding outside C1 and C7. Limit the two visible edges as
        // well as the center, leaving room to pan even at the widest zoom.
        fun bounded(center: Float, rows: Float): PitchViewport {
            val span=rows.coerceIn(10f,65f)
            val minCenter=maxOf(34f,23f+span/2)
            val maxCenter=minOf(88f,97f-span/2)
            return PitchViewport(center.coerceIn(minCenter,maxCenter),span)
        }
    }
}

/** Ignore isolated detector outliers when fitting the graph. No updates during playback. */
internal class PitchExtent {
    private var low = Float.POSITIVE_INFINITY
    private var high = Float.NEGATIVE_INFINITY
    private var prev = 0f
    private var last = 0L
    private var single = 0f
    private var gap = false

    fun add(frame:VoiceAnalysis.Frame) {
        if (frame.hz<=0) {
            gap=true
            return
        }
        val note=VoiceAnalysis.midi(frame.hz).toFloat()
        single=note
        if (PitchRange.joins(prev,note,frame.timeMs-last,gap)) {
            low=minOf(low,prev,note)
            high=maxOf(high,prev,note)
        }
        last=frame.timeMs
        prev=note
        gap=false
    }

    fun fitted():PitchViewport = when {
        low<=high -> PitchViewport.bounded((low+high)/2, ((high-low)*1.32f).coerceIn(18f,65f))
        single>0 -> PitchViewport.bounded(single,24f)
        else -> PitchViewport()
    }

    // A close inspection of one phrase should not crop the rest of the exported song.
    fun forVideo(view:PitchViewport):PitchViewport {
        if (low>high) return view
        if (low>=view.noteAt(1f)+.5f && high<=view.noteAt(0f)-.5f) return view
        val span=maxOf(view.rows,high-low+4f)
        val center=view.center.coerceIn(high+1f-span/2,low-1f+span/2)
        return PitchViewport.bounded(center,span)
    }
}

internal object PitchRange {
    const val GUTTER = 23f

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
