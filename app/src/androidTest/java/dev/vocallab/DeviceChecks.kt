package dev.vocallab

import android.app.Activity
import android.app.Instrumentation
import android.os.ParcelFileDescriptor
import android.os.Build
import android.content.Intent
import android.provider.MediaStore.MediaColumns
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityService
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.view.View
import android.view.ViewGroup
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.abs

/** On-device, no permissions. Only synthetic calibration signals. */
class DeviceChecks : Instrumentation() {
    private var testUi = false
    private var publish = false
    private var holdPreview = false

    override fun onCreate(arguments: Bundle?) {
        holdPreview = arguments?.getString("preview") == "true"
        testUi = arguments?.getString("ui") == "true"
        publish = arguments?.getString("publish") == "true" && Build.VERSION.SDK_INT>=29
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val report = StringBuilder()
        val result = runCatching {
            val dir = Files.createTempDirectory(targetContext.cacheDir.toPath(), "vl-check-").toFile()
            try {
                exercise(dir, report)
            } finally {
                check(dir.deleteRecursively()) { "Could not clean smoke-test directory" }
            }
        }
        val status = if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED
        finish(status, Bundle().apply {
            putString("stream", "\n" + report + (result.exceptionOrNull()?.let {
                "FAILED\n" + it.stackTraceToString().take(5000)
            } ?: "PASS") + "\n")
        })
    }

    private fun exercise(dir: File, report: StringBuilder) {
        val vocal = File(dir, "check.wav")
        val original = File(dir, "pulses.wav")
        val music = File(dir, "check.music.wav")
        val mix = File(dir, "mixed.wav")
        val video = File(dir, "check.mp4")
        val noise = java.util.Random(20261227L)
        val signal = ShortArray(96_000) { (noise.nextInt(4001) - 2000).toShort() }
        val pulses = ShortArray(88_200) { if (it % 22050 < 441) 12000 else 0 }
        WavFile(vocal, 48000).use { it.append(signal, signal.size) }
        WavFile(original, 44100).use { it.append(pulses, pulses.size) }
        MediaImport.backing(targetContext, Uri.fromFile(original), music)
        check(stereoFrames(music) == 96_000L) { "44.1 to 48 kHz conversion length mismatch" }
        report.appendLine("WAV import 44100 mono -> 48000 stereo, 96000 frames")
        val micTime = TrackTiming(1_000_000_000L, 3_000_000_000L, 96_000L, 48000)
        val musicTime = TrackTiming(1_010_000_000L, 3_010_000_000L, 96_000L, 48000)
        AudioMix.saveTiming(vocal, micTime, musicTime)
        AudioMix.render(vocal, mix, MixSettings(100, 20, 0))
        check(stereoFrames(mix) == 96_000L)
        RandomAccessFile(mix, "r").use {
            // First pulse falls after a 10 ms timestamp offset, spanning frames 480..959.
            for (i in listOf(0, 479, 550, 1040)) {
                it.seek(44L + 4 * i)
                val expected = signal[i].toInt() + if (i == 550) 2400 else 0
                repeat(2) { _ ->
                    check(abs(java.lang.Short.reverseBytes(it.readShort()).toInt() - expected) <= 1) {
                        "Bad gain or alignment at frame $i"
                    }
                }
            }
        }
        report.appendLine("Stereo mix, 10 ms offset, verified both channels")
        val library = Files.createTempDirectory(targetContext.filesDir.toPath(), "vl-store-check-").toFile()
        try {
            val buffer = PracticeBuffer(dir,library)
            check(buffer.dir.mkdirs())
            fun draft():File {
                val file = vocal.copyTo(File(buffer.dir, "calibration.wav"))
                music.copyTo(file.related("music.wav"))
                vocal.related("sync").copyTo(file.related("sync"))
                return file
            }
            val first = draft()
            check(library.list()!!.isEmpty())
            AudioMix.render(first, File(dir,"preview.wav"), MixSettings())
            buffer.clear(first)
            check(buffer.dir.list()!!.isEmpty() && library.list()!!.isEmpty())
            val saved = buffer.save(draft())
            check(buffer.dir.list()!!.isEmpty() && saved.length()==vocal.length())
            buffer.clear(draft())
            check(saved.isFile && saved.hasMusic() && saved.related("sync").isFile)
            report.appendLine("Draft preview, reset, explicit two-track save and library isolation")
        } finally {
            check(library.deleteRecursively())
        }
        checkDeskAxis(report)
        checkPitchAxis(report)
        PracticeVideo.render(vocal, mix, video) {}
        inspectVideo(video, report)
        checkSpectrogramVideo(video, report)
        val peakVideo=File(dir,"peak.mp4")
        PracticeVideo.render(vocal,mix,peakVideo,false,SpectrumOptions(8000,0,100)) {}
        report.appendLine("8 kHz frequency peaks")
        inspectVideo(peakVideo,report)

        // Exercise the compressed path on this device's own AAC encoder output.
        val roundTrip = File(dir, "decoded.wav")
        MediaImport.backing(targetContext, Uri.fromFile(video), roundTrip)
        val frames = stereoFrames(roundTrip)
        check(abs(frames - 96_000) <= 6144) { "Unexpected reimport length $frames" }
        report.appendLine("MP4 audio reimport, $frames frames")
        val sample = checkPracticeFiles(dir,video,report)
        if (publish) checkAudioExports(vocal,mix,report)
        if (testUi) checkTransport(vocal,sample,report)
    }

    /** A diagonal scrub and a sharp must leave every pixel in both note gutters unchanged. */
    private fun checkDeskAxis(report:StringBuilder) {
        val testPrefs="desk-axis-test"
        val context=object : android.content.ContextWrapper(targetContext) {
            override fun getSharedPreferences(name:String,mode:Int)=super.getSharedPreferences(testPrefs,mode)
        }
        val prefs=context.getSharedPreferences(testPrefs,0)
        prefs.edit().clear().commit()
        var result:Result<Unit>?=null
        runOnMainSync {
            result=runCatching {
                val d=context.resources.displayMetrics.density
                val w=(370*d).toInt()
                val h=(600*d).toInt()
                val desk=PitchDesk(context)
                desk.layout(0,0,w,h)
                val image=android.graphics.Bitmap.createBitmap(w,h,android.graphics.Bitmap.Config.ARGB_8888)
                try {
                    val frames=listOf(65.406,277.18,587.33).flatMapIndexed { i,hz->
                        (0L..2L).map { j -> VoiceAnalysis.Frame(hz,9000.0,6000.0,false,1000L*(i+1)+25L*j) }
                    }
                    fun sides(ms:Long):IntArray {
                        desk.display(ReviewTrack.Window(frames,6000,FloatArray(0),ms))
                        desk.draw(android.graphics.Canvas(image))
                        val gutter=((PitchRange.GUTTER-1)*d).toInt()
                        val lines=(350*d).toInt()
                        val both=IntArray(2*gutter*lines)
                        for (i in 0..1) image.getPixels(both,i*gutter*lines,gutter,
                            i*(w-gutter),(32*d).toInt(),gutter,lines)
                        return both
                    }
                    val before=sides(1000)
                    check(before.contentEquals(sides(2000)) && before.contentEquals(sides(3000)))
                    var position=0L
                    desk.seek={ position=it }
                    val start=android.os.SystemClock.uptimeMillis()
                    fun touch(action:Int,x:Int,y:Int,delay:Long) {
                        val event=android.view.MotionEvent.obtain(start,start+delay,action,x*d,y*d,0)
                        desk.onTouchEvent(event)
                        event.recycle()
                    }
                    touch(0,240,150,0)
                    touch(2,237,160,20)
                    touch(2,125,166,40)
                    touch(1,125,166,60)
                    check(position>4000 && before.contentEquals(sides(position))) { "Axis shifted during scrub" }
                    report.appendLine("C2 / C♯4 / D5 and diagonal scrub: both note gutters pixel-identical")
                    sides(2000)
                    val initial=desk.exportOptions.viewport
                    check(initial.rows>50 && abs(initial.center-55)<.1f)
                    // Only the note glyph can make a large white area here. The header is excluded.
                    var white=0
                    for(y in (110*d).toInt()..(220*d).toInt()) for(x in (196*d).toInt()..(288*d).toInt())
                        if (android.graphics.Color.red(image.getPixel(x,y))>225) white++
                    check(white>70*d*d) { "Missing C♯4 label near pitch point" }
                    val seekBefore=position
                    touch(0,180,138,500)
                    touch(2,183,177,550)
                    touch(2,226,215,600)
                    touch(1,226,215,650)
                    val moved=desk.exportOptions.viewport
                    check(abs(moved.center-initial.center-initial.rows*77/361)<.05 && moved.rows==initial.rows)
                    check(position==seekBefore && !before.contentEquals(sides(2000)))
                    check(PitchDesk(context).exportOptions.viewport==moved)
                    report.appendLine("Label beside C♯4. Vertical drag follows 77 dp at full scale, no seek, remembered.")

                    // Spread two pointers at a fixed, off-center focus. A pinch may never scrub.
                    val props=Array(2) { id -> android.view.MotionEvent.PointerProperties().apply {
                        this.id=id
                        toolType=android.view.MotionEvent.TOOL_TYPE_FINGER
                    }}
                    fun fingers(action:Int,radius:Int,delay:Long) {
                        val coords=Array(2) { id -> android.view.MotionEvent.PointerCoords().apply {
                            x=180*d
                            y=(165+if (id==0) -radius else radius)*d
                            size=1f
                            pressure=1f
                        }}
                        val event=android.view.MotionEvent.obtain(start+1200,start+delay,action,2,props,coords,
                            0,0,1f,1f,0,0,android.view.InputDevice.SOURCE_TOUCHSCREEN,0)
                        desk.onTouchEvent(event)
                        event.recycle()
                    }
                    touch(0,180,121,1200)
                    fingers(5 or (1 shl 8),44,1220)
                    fingers(2,68,1260)
                    fingers(2,90,1300)
                    fingers(2,112,1340)
                    fingers(6 or (1 shl 8),112,1380)
                    touch(1,180,53,1400)
                    val zoom=desk.exportOptions.viewport
                    val focus=135f/361
                    check(zoom.rows<moved.rows-5 && position==seekBefore)
                    check(abs(zoom.noteAt(focus)-moved.noteAt(focus))<.05) { "Pinch lost focus" }
                    touch(0,20,13,2000)
                    touch(1,20,13,2040)
                    check(desk.exportOptions.viewport==initial && position==seekBefore)
                    report.appendLine("Off-center pinch preserves pitch. Center restores visible phrase without seeking.")
                    touch(0,128,416,2600)
                    touch(1,128,416,2630)
                    check(desk.waterfall && before.contentEquals(sides(2000))) { "Obsolete tab is still interactive" }
                    touch(0,87,416,3200)
                    touch(1,87,416,3230)
                    check(!desk.waterfall && before.contentEquals(sides(2000)))
                    touch(0,34,416,3800)
                    touch(1,34,416,3830)
                    check(desk.waterfall && before.contentEquals(sides(2000)))
                    report.appendLine("Spectrum tabs: spectrogram and peaks only, pitch view unchanged")
                } finally { image.recycle() }
            }
        }
        prefs.edit().clear().commit()
        checkNotNull(result).getOrThrow()
    }

    /** Check the actual off-screen drawing at 1080p, including history after a big leap. */
    private fun checkPitchAxis(report: StringBuilder) {
        val bitmap=android.graphics.Bitmap.createBitmap(1080,1390,android.graphics.Bitmap.Config.ARGB_8888)
        val canvas=android.graphics.Canvas(bitmap)
        try {
            for (fps in listOf(30,60)) for (scale in listOf(PitchViewport(54.6f,47.8f),PitchViewport(57.5f,65f))) {
                val chart=VocalChart(fps,true,SpectrumOptions(viewport=scale))
                fun stroke(x:Int):List<Int> {
                    bitmap.eraseColor(DESK)
                    chart.draw(canvas,1080f,1390f,3f)
                    return (0..934).filter { android.graphics.Color.red(bitmap.getPixel(x,it))>150 }
                }
                for (i in 1..fps) chart.add(VoiceAnalysis.Frame(65.406,9000.0,6000.0,false,i*1000L/fps))
                val before=stroke(932)
                check(before.size in 2..4) { "Video line width ${before.size} px" }
                for (i in 1..fps) chart.add(VoiceAnalysis.Frame(587.33,9000.0,6000.0,false,1000+i*1000L/fps))
                val after=stroke(775)
                val high=stroke(932)
                check(after==before && high.size in 2..4 && high.last()<after.first()-500)
                val middle = (high.last()+after.first())/2
                check((850..860).none { android.graphics.Color.red(bitmap.getPixel(it,middle))>150 }) {
                    "Real octave jump bridged"
                }
                report.appendLine("Video axis: $fps fps, stable C2 to D5 on $scale, ${before.size} px pitch trace")
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun checkPracticeFiles(dir: File, video: File, report: StringBuilder): File {
        val library = File(dir,"library")
        val buffer = PracticeBuffer(dir,library)
        val sample = File(dir,"sweep.wav")
        val rate = 44100
        var phase = 0.0
        val sweep = ShortArray(rate*6) { i ->
            val t = i.toDouble()/rate
            phase += 2*Math.PI*(220+18*kotlin.math.sin(t*3)+3*kotlin.math.sin(t*34))/rate
            var sum = 0.0
            for (h in 1..18) sum += kotlin.math.sin(phase*h)/h
            (sum*7200).toInt().toShort()
        }
        WavFile(sample,rate).use { it.append(sweep,sweep.size) }
        val draft = MediaImport.practice(targetContext,Uri.fromFile(sample),buffer)
        check(draft.isImported() && !draft.hasMusic() && !library.exists())
        check(draft.length()==44+6*2*48000L)
        RandomAccessFile(draft,"r").use {
            val view=checkNotNull(ReviewReader(it).window(3000))
            check(view.duration==6000L && view.frames.any { f -> f.hz in 195.0..245.0 })
        }
        val previous=buffer.dir.list()!!.toSet()
        val invalid=File(dir,"invalid.mp4").apply { writeText("invalid") }
        check(runCatching { MediaImport.practice(targetContext,Uri.fromFile(invalid),buffer) }.isFailure)
        val interrupted=runCatching {
            MediaImport.practice(targetContext,Uri.fromFile(sample),buffer) {
                if (it>5) throw InterruptedException()
            }
        }
        check(interrupted.exceptionOrNull() is InterruptedException)
        check(buffer.dir.list()!!.toSet()==previous && draft.isFile)
        val saved=buffer.save(draft)
        check(saved.isImported() && saved.related("txt").isFile && !draft.exists())
        val track=MediaImport.practice(targetContext,Uri.fromFile(video),buffer)
        RandomAccessFile(track,"r").use {
            val view=checkNotNull(ReviewReader(it).window(1000))
            check(view.duration in 1800L..2200L && view.waveform.any { a -> a>0f })
        }
        buffer.clear(track)
        check(buffer.dir.list()!!.isEmpty() && video.isFile && sample.isFile && saved.isFile)
        report.appendLine("Practice: WAV pitch, MP4 audio, cancel, invalid file, explicit save and reset")
        return sample
    }

    /** Only the media rows created from our calibration clips are removed. */
    private fun checkAudioExports(vocal: File, mix: File, report: StringBuilder) {
        val resolver = targetContext.contentResolver
        for (kind in listOf(ExportKind.MIX,ExportKind.VOCAL,ExportKind.IMPORTED,ExportKind.SYSTEM,ExportKind.DETAILS)) {
            val result = MediaExport.render(targetContext,vocal,kind,MixSettings(),true) {}
            try {
                checkShared(kind,result.shareIntent())
                val bytes=checkNotNull(resolver.openInputStream(result.uri)).use { it.readBytes() }
                val expected=when(kind) {
                    ExportKind.MIX -> mix.readBytes()
                    ExportKind.VOCAL, ExportKind.IMPORTED -> vocal.readBytes()
                    ExportKind.SYSTEM -> vocal.related("music.wav").readBytes()
                    else -> vocal.report().toByteArray()
                }
                check(bytes.contentEquals(expected)) { "Incorrect track for $kind" }
                if (kind==ExportKind.MIX) {
                    val buffer=PracticeBuffer(vocal.parentFile!!, File(vocal.parentFile,"library"))
                    val track=MediaImport.practice(targetContext,result.uri,buffer)
                    check(track.length()==vocal.length())
                    buffer.clear(track)
                    report.appendLine("content URI: stereo WAV -> mono practice")
                }
                report.appendLine("Published $kind, verified path, MIME, read grant and ${bytes.size} bytes")
            } finally {
                check(resolver.delete(result.uri,null,null)==1)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun checkShared(kind:ExportKind, intent:Intent) {
        check(intent.action==Intent.ACTION_SEND && intent.type==kind.mime)
        val uri=checkNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        check(uri.scheme=="content" && uri==intent.clipData?.getItemAt(0)?.uri)
        check(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION!=0)
        check(intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION==0)
        if (Build.VERSION.SDK_INT>=29) {
            val columns=arrayOf(MediaColumns.DISPLAY_NAME,MediaColumns.RELATIVE_PATH,
                MediaColumns.IS_PENDING,MediaColumns.SIZE,MediaColumns.MIME_TYPE)
            checkNotNull(targetContext.contentResolver.query(uri,columns,null,null,null)).use { row ->
                check(row.moveToFirst())
                check(row.getString(0).startsWith("随唱_${kind.label}_"))
                check(row.getString(1)=="${kind.folder}/随唱/")
                check(row.getInt(2)==0 && row.getLong(3)>0L)
                check(row.getString(4).substringBefore('/')==kind.mime.substringBefore('/'))
            }
        }
    }

    /** Click the video entry, observe the system chooser, and back out without selecting any recipient. */
    @Suppress("DEPRECATION")
    private fun checkVideoShare(report: StringBuilder) {
        val sent=CountDownLatch(1)
        var payload:Intent?=null
        val intercept=object:ActivityMonitor() {
            override fun onStartActivity(intent:Intent): ActivityResult? {
                if (intent.action==Intent.ACTION_CHOOSER) {
                    payload=intent.getParcelableExtra(Intent.EXTRA_INTENT)
                    sent.countDown()
                }
                return null
            }
        }
        addMonitor(intercept)
        try {
            var tapped=false
            for (attempt in 0..29) {
                Thread.sleep(100)
                val root=uiAutomation.rootInActiveWindow ?: continue
                if (root.packageName!="dev.vocallab") continue
                val item=root.findAccessibilityNodeInfosByText("视频")
                    .firstOrNull { it.isClickable && it.contentDescription?.startsWith("视频，")==true }
                if (item!=null && item.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    tapped=true
                    break
                }
            }
            check(tapped) { "No video export option" }
            check(sent.await(60,TimeUnit.SECONDS)) { "No share intent after export" }
            val send=checkNotNull(payload)
            val uri=checkNotNull(send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            try {
                checkShared(ExportKind.VIDEO,send)
                check("/video/media/" in uri.path.orEmpty())
                val columns=arrayOf("width","height","duration")
                val resolver=targetContext.contentResolver
                checkNotNull(resolver.query(uri,columns,null,null,null)).use { row ->
                    check(row.moveToFirst() && row.getInt(0)>0 && row.getInt(1)>0 && row.getLong(2) in 1700..2300)
                    report.appendLine("Gallery video ${row.getInt(0)}x${row.getInt(1)} ${row.getLong(2)} ms")
                }
                for (attempt in 0..39) {
                    Thread.sleep(100)
                    val pkg=uiAutomation.rootInActiveWindow?.packageName?.toString()
                    if (pkg=="com.android.intentresolver" || pkg=="android") {
                        Thread.sleep(400)
                        if (uiAutomation.rootInActiveWindow?.packageName?.toString()==pkg) {
                            uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                            report.appendLine("System chooser opened ($pkg), dismissed without sending")
                            return
                        }
                    }
                }
                error("Could not observe the system chooser")
            } finally {
                check(targetContext.contentResolver.delete(uri,null,null)==1)
            }
        } finally {
            removeMonitor(intercept)
        }
    }

    /** Exercise the real buttons with a synthetic draft. No recording or audio playback. */
    private fun checkTransport(signal: File, sample: File, report: StringBuilder) {
        val library = File(targetContext.filesDir,"takes")
        val buffer = PracticeBuffer(targetContext.cacheDir,library)
        check(buffer.dir.list().isNullOrEmpty()) { "A pending practice exists" }
        val before = library.list().orEmpty().toSet()
        // The instrumented process can be backgrounded after installation.
        // Ask the instrumentation shell to open the test target and bound the wait.
        val monitor = addMonitor(MainActivity::class.java.name,null,false)
        val launch = uiAutomation.executeShellCommand("am start -n dev.vocallab/.MainActivity")
        ParcelFileDescriptor.AutoCloseInputStream(launch).bufferedReader().use { it.readText() }
        val activity = waitForMonitorWithTimeout(monitor,10000) as? MainActivity
            ?: error("Could not open the practice screen")
        waitForIdleSync()
        fun ui(block: () -> Unit) {
            var result: Result<Unit>? = null
            runOnMainSync { result = runCatching(block) }
            checkNotNull(result).getOrThrow()
            waitForIdleSync()
        }
        fun View.button(label:String):View? {
            if (contentDescription==label && isClickable) return this
            if (this is ViewGroup) for (i in 0 until childCount) {
                getChildAt(i).button(label)?.let { return it }
            }
            return null
        }
        fun key(label:String) = checkNotNull(activity.window.decorView.button(label)) { "Missing $label" }
        // Let Android deliver the picker result without exposing the user's documents.
        val picker=object:ActivityMonitor() {
            override fun onStartActivity(intent:Intent):ActivityResult? {
                if (intent.action!=Intent.ACTION_OPEN_DOCUMENT) return null
                check(intent.hasCategory(Intent.CATEGORY_OPENABLE))
                check(intent.getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.toSet()==setOf("audio/*","video/*"))
                return ActivityResult(Activity.RESULT_OK,Intent().setData(Uri.fromFile(sample)))
            }
        }
        addMonitor(picker)
        try {
            ui {
                check(key("选择伴奏 · 仅录人声").isEnabled)
                check(key("导入音频或视频").performClick())
            }
            var ready=false
            for (i in 1..100) {
                Thread.sleep(50)
                ui { ready=key("保存").isEnabled }
                if (ready) break
            }
            check(ready) { "Imported draft was not ready" }
            check(library.list().orEmpty().toSet()==before)
            if (holdPreview) Thread.sleep(12000)
            ui {
                check(key("回听").isEnabled && key("导出").isEnabled)
                check(key("重置").performClick() && !key("保存").isEnabled)
            }
            check(buffer.dir.list().isNullOrEmpty() && sample.isFile)
            report.appendLine("UI: mic default, audio/video picker result, review, reset without saving")
        } finally {
            removeMonitor(picker)
        }
        buffer.dir.mkdirs()
        val tmp = Files.createTempFile(buffer.dir.toPath(),"20000101_000000_000-", ".wav").toFile()
        val saved = File(library,tmp.name)
        check(!saved.exists())
        try {
            signal.copyTo(tmp,overwrite=true)
            ui {
                activity.acceptDraft(tmp,false)
                check(key("回听").isEnabled && key("保存").isEnabled && key("重置").isEnabled)
                check(tmp.isFile && !saved.exists())
                if (publish) check(key("导出").performClick())
            }
            if (publish) checkVideoShare(report)
            ui {
                check(tmp.isFile && !saved.exists())
                check(key("重置").performClick())
                check(!tmp.exists() && !saved.exists() && !key("保存").isEnabled)
            }
            signal.copyTo(tmp)
            ui {
                activity.acceptDraft(tmp,false)
                check(key("保存").performClick())
                check(!key("保存").isEnabled && !tmp.exists() && saved.length()==signal.length())
                check(library.list().orEmpty().toSet()==before+saved.name)
                check(key("重置").performClick())
                check(saved.isFile && !key("回听").isEnabled)
            }
            report.appendLine("UI: review enabled, unsaved reset, explicit save once, saved reset")
        } finally {
            ui { activity.finish() }
            tmp.delete()
            saved.delete()
        }
        check(library.list().orEmpty().toSet()==before)
    }

    private fun stereoFrames(file: File): Long {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        FileInputStream(file).use { input ->
            java.io.DataInputStream(input).readFully(header.array())
        }
        check(header.getInt(0) == 0x46464952 && header.getInt(8) == 0x45564157)
        check(header.getShort(20).toInt() == 1 && header.getShort(22).toInt() == 2)
        check(header.getInt(24) == 48000 && header.getShort(34).toInt() == 16)
        val size = header.getInt(40).toLong()
        check(size > 0 && size % 4 == 0L && file.length() == size + 44)
        return size / 4
    }

    /** Verify that the blue range survives the actual H.264 conversion and decoding. */
    private fun checkSpectrogramVideo(file: File, report: StringBuilder) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val frame = checkNotNull(retriever.getFrameAtTime(1_500_000L, MediaMetadataRetriever.OPTION_CLOSEST))
            try {
                // At 1.5 s the calibration noise fills the right quarter of the six-second plot.
                var blue = 0
                for (y in frame.height*65/100 until frame.height*80/100 step 4) {
                    for (x in frame.width*80/100 until frame.width*90/100 step 4) {
                        val pixel = frame.getPixel(x,y)
                        if (android.graphics.Color.blue(pixel) - android.graphics.Color.red(pixel) > 25) blue++
                    }
                }
                check(blue > 100) { "Missing blue spectrum in exported video" }
                report.appendLine("Decoded MP4: blue spectrogram confirmed ($blue samples)")
            } finally {
                frame.recycle()
            }
        } finally {
            retriever.release()
        }
    }

    private fun inspectVideo(file: File, report: StringBuilder) {
        val extractor = MediaExtractor()
        try {
            FileInputStream(file).use { extractor.setDataSource(it.fd) }
            val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            fun track(type: String) = tracks.indexOfFirst {
                it.getString(MediaFormat.KEY_MIME)?.startsWith(type) == true
            }.also { check(it >= 0) { "Missing $type track" } }
            val vi = track("video/")
            val ai = track("audio/")
            val width = tracks[vi].getInteger(MediaFormat.KEY_WIDTH)
            val height = tracks[vi].getInteger(MediaFormat.KEY_HEIGHT)
            check(width > 0 && height > 0)
            check(tracks[ai].getInteger(MediaFormat.KEY_SAMPLE_RATE) == 48000)
            check(tracks[ai].getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2)
            extractor.selectTrack(vi)
            extractor.selectTrack(ai)
            val counts = IntArray(tracks.size)
            val first = LongArray(tracks.size) { Long.MAX_VALUE }
            val last = LongArray(tracks.size) { Long.MIN_VALUE }
            val bytes = ByteBuffer.allocateDirect(4 * 1024 * 1024)
            while (extractor.sampleTrackIndex >= 0) {
                val key = extractor.sampleTrackIndex
                bytes.clear()
                check(extractor.readSampleData(bytes, 0) > 0) { "Empty media packet" }
                counts[key]++
                first[key] = minOf(first[key], extractor.sampleTime)
                last[key] = maxOf(last[key], extractor.sampleTime)
                if (!extractor.advance()) break
            }
            for (key in listOf(vi, ai)) {
                check(counts[key] > 10 && (last[key] - first[key]) in 1_700_000L..2_200_000L) {
                    "Unexpected track $key, packets ${counts[key]}, PTS ${first[key]}..${last[key]}"
                }
            }
            check(abs(last[vi] - last[ai]) < 150_000L) { "Video and audio differ by more than 150 ms" }
            report.appendLine("MP4 ${width}x$height, ${counts[vi]} video and ${counts[ai]} audio packets")
        } finally {
            extractor.release()
        }
    }
}
