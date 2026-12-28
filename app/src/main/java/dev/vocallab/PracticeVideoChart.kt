package dev.vocallab

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.roundToInt

/** Both passes consume identical PCM boundaries, including partial frames at the end. */
internal class VideoVoice(private val voice:RandomAccessFile, private val rate:Int, private val fps:Int) {
    private val analyzer = VoiceAnalysis(rate)
    private val samples = ShortArray(rate / fps + 2)
    private val raw = ByteArray(samples.size * 2)
    private val pcm = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    private val count = (voice.length()-44)/2
    private var position = 0L

    init { voice.seek(44) }

    fun read(index:Long):VoiceAnalysis.Frame? {
        val stop=minOf((index+1)*rate/fps,count)
        val amount=(stop-position).toInt()
        if (amount<=0) return null
        voice.readFully(raw,0,2*amount)
        pcm.position(0)
        pcm.get(samples,0,amount)
        position=stop
        return analyzer.process(samples,amount)
    }
}

/** The primary track always owns the pitch trace, even when it is muted in the exported mix. */
internal class PracticeVideoChart(
    voice: RandomAccessFile,
    rate: Int,
    fps: Int,
    private val waterfall: Boolean,
    private val options: SpectrumOptions
) {
    private val input = VideoVoice(voice,rate,fps)
    private val trace = VocalChart(fps,waterfall,options)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var previous: VoiceAnalysis.Frame? = null
    private val duration = (voice.length()-44)*500/rate
    private val end = time(duration)

    private fun time(ms: Long) = String.format(Locale.ROOT,"%02d:%02d",ms/60000,ms/1000%60)
    private fun db(value: Double) = if (value <= -119.0) "−∞" else String.format(Locale.ROOT,"%.1f",value)

    fun paint(image: Bitmap, frameIndex: Long) {
        input.read(frameIndex)?.let { frame ->
            trace.add(frame)
            previous = frame
        }
        val f = checkNotNull(previous)
        val midi = if (f.hz > 0) VoiceAnalysis.midi(f.hz).roundToInt() else -1
        val canvas = Canvas(image)
        val ratio = image.width/1080f
        canvas.scale(ratio,ratio)
        canvas.drawColor(DESK)
        fun text(value: String,x: Float,y: Float,sp: Float,color: Int,
                 right: Boolean = false,bold: Boolean = false) {
            paint.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            paint.color = color
            paint.textSize = sp
            paint.textAlign = if (right) Paint.Align.RIGHT else Paint.Align.LEFT
            canvas.drawText(value,x,y,paint)
        }
        text("随唱",46f,86f,53f,INK,bold=true)
        text("练习回放",185f,82f,35f,SILVER)
        text(time(f.timeMs)+"  /  "+end,1034f,82f,38f,INK,true)
        paint.color = SURFACE
        canvas.drawRect(46f,121f,1034f,128f,paint)
        paint.color = RED
        val fraction = (f.timeMs.toFloat()/maxOf(duration,1L)).coerceIn(0f,1f)
        canvas.drawRect(46f,121f,46f+988f*fraction,128f,paint)

        text(if (midi < 0) "—" else VoiceAnalysis.note(midi),40f,286f,143f,BRIGHT)
        val freq = if (midi < 0) "— Hz" else String.format(Locale.ROOT,"%.1f Hz",f.hz)
        val cents = if (midi < 0) "— 音分" else String.format(Locale.ROOT,"%+d 音分",VoiceAnalysis.cents(f.hz))
        text(freq,1034f,224f,60f,INK,true)
        text(cents,1034f,286f,41f,SILVER,true)

        canvas.save()
        canvas.translate(0f,307f)
        trace.draw(canvas,1080f,1390f,3f)
        canvas.restore()
        text("峰值  "+db(f.peakDb)+" dBFS",46f,1770f,36f,if (f.nearFull) ALERT else INK)
        text("RMS  "+db(f.rmsDb)+" dBFS",1034f,1770f,36f,SILVER,true)
        text((if (waterfall) "声谱" else "频峰")+"  ·  0–${khz(options.ceiling)} kHz",46f,1850f,35f,SILVER)
        text(if (waterfall) "颜色越亮，能量越强" else "H  谐波",1034f,1850f,35f,SILVER,true)
    }
}
