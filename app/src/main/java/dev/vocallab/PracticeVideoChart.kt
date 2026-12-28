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

/** The primary track always owns the pitch trace, even when it is muted in the exported mix. */
internal class PracticeVideoChart(
    private val voice: RandomAccessFile,
    private val rate: Int,
    private val fps: Int,
    private val waterfall: Boolean,
    private val options: SpectrumOptions
) {
    private val analyzer = VoiceAnalysis(rate)
    private val trace = VocalChart(fps,waterfall,options)
    private val samples = ShortArray(rate / fps + 2)
    private val raw = ByteArray(samples.size * 2)
    private val pcm = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var position = 0L
    private var previous: VoiceAnalysis.Frame? = null
    private val duration = (voice.length()-44)*500/rate
    private val end = time(duration)

    private fun time(ms: Long) = String.format(Locale.ROOT,"%02d:%02d",ms/60000,ms/1000%60)
    private fun db(value: Double) = if (value <= -119.0) "−∞" else String.format(Locale.ROOT,"%.1f",value)

    fun paint(image: Bitmap, frameIndex: Long) {
        val stop = minOf((frameIndex + 1)*rate/fps,(voice.length()-44)/2)
        val amount = (stop-position).toInt()
        if (amount > 0) {
            voice.readFully(raw,0,2*amount)
            pcm.position(0)
            pcm.get(samples,0,amount)
            position += amount
            val frame = analyzer.process(samples,amount)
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
        text("随唱",64f,111f,62f,INK,bold=true)
        text("练习回放",218f,109f,37f,SILVER)
        text(time(f.timeMs)+"  /  "+end,1016f,108f,40f,INK,true)
        paint.color = SURFACE
        canvas.drawRoundRect(64f,158f,1016f,168f,5f,5f,paint)
        paint.color = RED
        val fraction = (f.timeMs.toFloat()/maxOf(duration,1L)).coerceIn(0f,1f)
        canvas.drawRoundRect(64f,158f,64f+952f*fraction,168f,5f,5f,paint)

        text(if (midi < 0) "—" else VoiceAnalysis.note(midi),58f,390f,184f,BRIGHT,bold=true)
        val freq = if (midi < 0) "— Hz" else String.format(Locale.ROOT,"%.1f Hz",f.hz)
        val cents = if (midi < 0) "— 音分" else String.format(Locale.ROOT,"%+d 音分",VoiceAnalysis.cents(f.hz))
        text(freq,1016f,304f,72f,INK,true,true)
        text(cents,1016f,380f,47f,SILVER,true)

        paint.color = PANEL
        canvas.drawRoundRect(38f,464f,1042f,1748f,18f,18f,paint)
        text("音高",81f,555f,44f,INK,bold=true)
        text("A4 = 440 Hz",999f,552f,37f,SILVER,true)
        canvas.save()
        canvas.translate(81f,590f)
        trace.draw(canvas,918f,1024f,3.7f)
        canvas.restore()
        text("峰值  "+db(f.peakDb)+" dBFS",81f,1692f,39f,if (f.nearFull) ALERT else INK)
        text("RMS  "+db(f.rmsDb)+" dBFS",999f,1692f,39f,SILVER,true)
        if (waterfall) {
            text("声谱  ·  0–${khz(options.ceiling)} kHz",68f,1850f,37f,BRIGHT)
            text("颜色越亮，能量越强",1012f,1850f,37f,SILVER,true)
        } else {
            text("频峰  ·  0–${khz(options.ceiling)} kHz",68f,1850f,37f,SILVER)
            text("H  谐波",1012f,1850f,37f,SILVER,true)
        }
    }
}
