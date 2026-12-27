package dev.vocallab

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.media.*
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.*
import android.view.ViewGroup.LayoutParams.*
import android.widget.*
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.roundToInt

@Suppress("DEPRECATION")
class MainActivity : Activity() {
    companion object {
        // Activity recreation is allowed to keep the draft, process restart is not.
        private var started = false
    }

    private val audio by lazy { getSystemService(AudioManager::class.java)!! }
    private val takes by lazy { File(filesDir, "takes") }
    private val main = Handler(Looper.getMainLooper())
    private var candidates = emptyList<AudioDeviceInfo>()
    private var preferred: AudioDeviceInfo? = null
    private var session: TakeSession? = null
    private val scratch by lazy { PracticeBuffer(cacheDir,takes) }
    private var pending: File? = null
    private var temporaryMix: MixSettings? = null
    private enum class EndAction { REVIEW, SAVE, RESTART }
    private var stopping: EndAction? = null
    private lateinit var resetKey: Key
    private lateinit var saveKey: Key
    private var source = Source.MIC
    private var local: File? = null
    private val capture by lazy {
        PlaybackCapture(this) { if (!isDestroyed && ::sharing.isInitialized) showSharing() }
    }
    private var cursor: ReviewTrack? = null
    private var resumeAt = 0L
    private var prepared = false
    private var scrubbing = false
    private var route: Route? = null
    private var liveIssue = ""
    private var statusMessage = ""
    private lateinit var sharing: TextView
    private lateinit var settings: Key
    private lateinit var statusLine: TextView
    private lateinit var trackInfo: LinearLayout
    private lateinit var duration: TextView
    private lateinit var timeline: TakeWave
    private lateinit var monitor: PitchDesk
    private lateinit var record: Key
    private lateinit var play: Key
    private lateinit var sourceButton: Key
    private lateinit var history: Key
    private lateinit var output: Key
    private lateinit var mix: Key
    private var reviewFile: File? = null
    private var busy = false
    private var pendingConsent = false
    private var onResumeAction: (() -> Unit)? = null
    private var importFor: String? = null
    private val prefs by lazy { getSharedPreferences("practice", MODE_PRIVATE) }
    private var rendering: Thread? = null
    private var player: MediaPlayer? = null
    private var current: File? = null
    private var exportName: String? = null
    private var visible = false
    private var selecting: AlertDialog? = null
    private lateinit var state: TextView
    private lateinit var elapsed: TextView
    private val deviceEvents = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refreshInputs()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refreshInputs()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
    private fun box(color: Int, rad: Int = 16) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(rad).toFloat()
    }

    private fun TextView.fill(bg: Int, fg: Int) {
        setTextColor(fg)
        background = RippleDrawable(ColorStateList.valueOf(0x35FFFFFF), box(bg,13), null)
    }

    private fun LinearLayout.item(v: View, top: Int = 0, width: Int = MATCH_PARENT,
                                  height: Int = WRAP_CONTENT, weight: Float = 0f, gap: Int = 0) {
        addView(v,LinearLayout.LayoutParams(width,height,weight).apply {
            topMargin = dp(top)
            marginStart = dp(gap)
        })
    }

    private fun LinearLayout.row(top: Int = 0) = LinearLayout(this@MainActivity).also {
        it.gravity = Gravity.CENTER_VERTICAL
        it.isBaselineAligned = false
        item(it,top)
    }

    private fun LinearLayout.label(value: String, sp: Float = 14f, color: Int = INK,
            bold: Boolean = false, top: Int = 0, weight: Float = 0f, gap: Int = 0) =
        TextView(this@MainActivity).also {
            it.text = value
            it.textSize = sp
            it.setTextColor(color)
            it.includeFontPadding = false
            if (bold) it.typeface = Typeface.DEFAULT_BOLD
            item(it,top,if (weight > 0) 0 else if (orientation==LinearLayout.HORIZONTAL) WRAP_CONTENT else MATCH_PARENT,
                weight=weight,gap=gap)
        }

    private fun LinearLayout.action(title: String, weight: Float = 0f, gap: Int = 0, top: Int = 0,
            click: () -> Unit): TextView {
        return label(title,15f,INK,true,top,weight,gap).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(8),dp(8),dp(8),dp(8))
            isFocusable = true
            fill(SURFACE,INK)
            setOnClickListener { click() }
        }
    }

    private fun LinearLayout.key(symbol:Symbol, title:String, caption:Boolean, action:()->Unit):Key {
        val key=Key(this@MainActivity,symbol,caption).apply {
            contentDescription=title
            if(caption) text=title
            setOnClickListener { action() }
        }
        if(caption) item(key,width=0,height=MATCH_PARENT,weight=1f)
        else item(key,width=dp(45),height=MATCH_PARENT)
        return key
    }

    private fun drawUi() {
        if (Build.VERSION.SDK_INT>=30) window.setDecorFitsSystemWindows(false)
        val root=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setBackgroundColor(DESK)
        }
        if (Build.VERSION.SDK_INT>=30) root.setOnApplyWindowInsetsListener { v,insets ->
            val safe=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(safe.left,safe.top,safe.right,safe.bottom)
            insets
        }
        val head=root.row().apply {
            setPadding(dp(9),0,dp(5),0)
            item(Key(this@MainActivity,Symbol.LOGO),width=dp(32),height=dp(40))
            label("随唱",21f,INK,true,gap=3)
            state=label("",12f,SUBTLE,weight=1f,gap=12)
            state.isSingleLine=true
            state.ellipsize=android.text.TextUtils.TruncateAt.END
            sharing=label("结束共享",12f,SUN,true,gap=2)
            sharing.apply {
                minHeight=dp(40)
                setPadding(dp(6),0,dp(6),0)
                gravity=Gravity.CENTER
                visibility=View.GONE
                setOnClickListener {
                    if (session!=null) stopTake()
                    capture.end()
                    toast("共享已结束")
                }
            }
            history=key(Symbol.LIBRARY,"录音库",false) { showTakes() }
            settings=key(Symbol.SETTINGS,"练习设置",false) { showSettings() }
        }
        monitor=PitchDesk(this).apply { seek=::seekTo }
        root.item(monitor,height=0,weight=1f)
        root.item(View(this).apply { setBackgroundColor(SURFACE) },height=1)
        trackInfo=root.row().apply {
            setPadding(dp(16),0,dp(16),0)
            elapsed=label("00:00",12f,INK)
            elapsed.typeface=Typeface.MONOSPACE
            timeline=TakeWave(this@MainActivity).apply { seek=::seekTo }
            item(timeline,width=0,weight=1f,height=MATCH_PARENT,gap=10)
            duration=label("00:00",12f,SUBTLE,gap=10)
            duration.typeface=Typeface.MONOSPACE
            mix=key(Symbol.MIX,"混音",false) { showMix() }
            output=key(Symbol.SHARE,"导出",false) { chooseExport() }
        }
        statusLine=root.label("",13f,SUBTLE).apply {
            gravity=Gravity.CENTER
            setPadding(dp(10),0,dp(10),0)
            maxLines=2
            ellipsize=android.text.TextUtils.TruncateAt.END
        }
        val controls=root.row().apply {
            setPadding(dp(5),0,dp(5),dp(3))
            sourceButton=key(Symbol.SOURCE,"伴奏",true) { chooseSource() }
            play=key(Symbol.PLAY,"回听",true) { playOrStop() }
            record=Key(this@MainActivity,Symbol.RECORD).apply {
                contentDescription="开始录音"
                setOnClickListener { when {
                    busy -> rendering?.interrupt()
                    session != null -> stopTake()
                    else -> requestTake()
                } }
            }
            item(record,width=0,height=MATCH_PARENT,weight=1.2f)
            resetKey=key(Symbol.RESET,"重置",true) { resetTake() }
            saveKey=key(Symbol.SAVE,"保存",true) {
                if(session!=null) stopTake(EndAction.SAVE) else savePending()
            }
        }
        fun View.fixed(h:Int) {
            if (layoutParams.height != dp(h)) layoutParams=layoutParams.apply {height=dp(h)}
        }
        fun size(compact:Boolean) {
            head.fixed(if(compact) 36 else 47)
            trackInfo.fixed(if(compact) 30 else 42)
            statusLine.fixed(if(compact) 30 else 42)
            controls.fixed(if(compact) 57 else 78)
        }
        size(false)
        root.addOnLayoutChangeListener { v,_,_,_,_,_,_,_,_->
            size((v.height-v.paddingBottom-v.paddingTop) < dp(570))
        }
        setContentView(root)
    }

    private fun showSharing() {
        sharing.visibility=if(capture.active) View.VISIBLE else View.GONE
        if(session==null && !busy) {
            state.text=summary()
            state.setTextColor(if(capture.active || scratch.contains(current)) SUN else SUBTLE)
        }
    }

    private fun summary(): String = when {
        player!=null -> if (prepared && player?.isPlaying==true) "回听中" else "已暂停"
        scratch.contains(current) -> if(current!!.hasMusic()) "未保存 · 双轨" else "未保存 · 人声"
        capture.active && current==null -> "共享中"
        current==null -> "准备练习"
        else -> {
            val date=takeDate(current!!)
            date.substringBeforeLast(":")+"  "+if(current!!.hasMusic())"双轨" else "人声"
        }
    }

    private fun showSettings() {
        val items=mutableListOf(
            "麦克风     ${preferred.label()}",
            "伴奏来源     ${source.title}",
            "曲线操作与共享说明"
        )
        if(current!=null) items.add(if(scratch.contains(current)) "本段详情" else "当前录音详情与删除")
        val builder=AlertDialog.Builder(this).setTitle("练习设置")
        val options=LinearLayout(this).apply {
            orientation=LinearLayout.VERTICAL
            setPadding(dp(18),dp(13),dp(18),dp(4))
        }
        val dialog=builder.setView(ScrollView(this).apply { addView(options) })
            .setNegativeButton("关闭",null).create()
        with(options) {
            for((index,item) in items.withIndex()) {
                action(item,top=7) {
                    dialog.dismiss()
                    when(index) {
                        0 -> chooseInput()
                        1 -> chooseSource()
                        2 -> showGuide()
                        3 -> showDetails()
                    }
                }.apply {
                    if(session!=null && index!=2) { isEnabled=false; alpha=.55f }
                }
            }
            route?.let {
                label("实际输入  ${it.actual}\n${it.format}\n${it.warning.ifBlank { it.details }}",13f,MUTED,top=13)
            }
            if(capture.active) label("本次系统音频共享有效。停止录音即释放两路录音器，五分钟未继续录音会结束共享。",13f,SUN,top=12)
        }
        dialog.show()
    }

    private fun showGuide() {
        AlertDialog.Builder(this).setTitle("练唱与回听")
            .setMessage("点麦克风开始，停止后可以回听。点保存才会放入录音库。录音时点重置会从零继续，停止后重置会清空本段。下一段录完或退出练习会丢弃未保存的片段。\n\n每格一个半音。上下拖动查看音区，左右拖动回听进度。双指上下捏合调整音域，左右捏合调整时间跨度。双击图表复位。\n\n拖动两图分界的短横线调整比例。频峰图标出基频 H1 和泛音 H2–H8，声谱图显示它们随时间的变化。\n\n系统伴奏会录入允许共享的媒体声音，可能包含其他播放器。随唱不读取屏幕画面。每段结束即停止录音，留在本页可以继续录下一段。结束共享、切到后台、系统撤销或空闲五分钟后需重新授权。\n\n仅录人声和本地伴奏都不需要系统共享。")
            .setPositiveButton("知道了",null).show()
    }

    private fun preview(ms:Long = -1) {
        cursor?.close()
        cursor=null
        resumeAt=0L
        monitor.reset()
        timeline.samples=FloatArray(0)
        timeline.duration=0
        timeline.cursor=0
        timeline.invalidate()
        elapsed.setText(R.string.elapsed_empty)
        duration.setText(R.string.elapsed_empty)
        val file=current ?: return
        cursor=ReviewTrack(file) { window ->
            if (session==null && !isDestroyed && file==current) {
                monitor.display(window)
                timeline.samples=window.waveform
                timeline.duration=window.duration
                timeline.cursor=window.cursorMs
                timeline.invalidate()
                elapsed.text=clock(window.cursorMs)
                duration.text=clock(window.duration)
            }
        }.also { it.seek(ms) }
    }

    private val flushSeek=Runnable {
        if (prepared) player?.seekTo(resumeAt,MediaPlayer.SEEK_CLOSEST)
        scrubbing=false
    }

    private fun seekTo(position:Long) {
        if (busy || session!=null || current==null || timeline.duration<=0L) return
        resumeAt=position.coerceIn(0L,timeline.duration)
        cursor?.seek(resumeAt)
        timeline.cursor=resumeAt
        timeline.invalidate()
        if(prepared) {
            scrubbing=true
            main.removeCallbacks(flushSeek)
            main.postDelayed(flushSeek,55)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawUi()
        if (!started || savedInstanceState==null) scratch.discardStale()
        started=true
        pending=savedInstanceState?.getString("pending")?.let { File(scratch.dir,it) }?.takeIf { it.isFile }
        if (pending!=null) temporaryMix=savedInstanceState?.getIntArray("mix")?.let { MixSettings(it[0],it[1],it[2]) }
        current=savedInstanceState?.getString("take")?.let(::findTake)?.takeIf { it.isFile } ?: pending
        exportName = savedInstanceState?.getString("export")
        importFor = savedInstanceState?.getString("importFor")
        local = File(filesDir,"backing/current.wav").takeIf { it.isFile }
        val systemDefault=if(Build.VERSION.SDK_INT>=29) Source.SYSTEM else Source.MIC
        val rememberedMode=prefs.getString("source","")
        source=Source.entries.find { it.name==rememberedMode } ?: systemDefault
        if (source.requiresCapture && Build.VERSION.SDK_INT<29) source=Source.MIC
        if (source == Source.LOCAL && local == null) source = Source.MIC
        if (source == Source.CONTROL) source = systemDefault
        updateSource()
        pendingConsent = savedInstanceState?.getBoolean("consent") ?: false
        val id = savedInstanceState?.getInt("preferred")
        preferred = inputs().firstOrNull { it.id == id }
        val remembered = prefs.getString("mic","bottom")
        if (id == null && Build.VERSION.SDK_INT >= 28 && !remembered.isNullOrEmpty()) {
            preferred = inputs().firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address == remembered }
        }
        refreshInputs()
        syncButtons()
        preview()
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString("take",current?.name)
        state.putString("pending",pending?.name)
        temporaryMix?.let { state.putIntArray("mix",intArrayOf(it.vocal,it.music,it.delayMs)) }
        state.putString("export",exportName)
        state.putString("importFor",importFor)
        state.putBoolean("consent",pendingConsent)
        state.putInt("preferred",preferred?.id ?: -1)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        audio.registerAudioDeviceCallback(deviceEvents,main)
        refreshInputs()
    }

    override fun onResume() {
        super.onResume()
        val action = onResumeAction
        onResumeAction = null
        action?.invoke()
    }

    override fun onStop() {
        visible = false
        audio.unregisterAudioDeviceCallback(deviceEvents)
        selecting?.dismiss()
        if (stopping==EndAction.RESTART) stopping=EndAction.REVIEW
        stopTake()
        capture.end()
        stopPlayer()
        super.onStop()
    }

    private fun inputs() = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .filter { it.isSource && (it.isUsbMic() || it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET) }
        .sortedBy { if (it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) 0 else 1 }

    private fun refreshInputs() {
        val new=inputs()
        if (new.map { it.id } != candidates.map { it.id }) selecting?.dismiss()
        candidates=new
        if(session!=null) return
        if (preferred!=null && new.none { it.id==preferred?.id }) {
            preferred=null
            toast("所选麦克风已断开，已切换到系统默认")
        }
    }

    private fun chooseInput() {
        if (session != null) return
        refreshInputs()
        val options = listOf<AudioDeviceInfo?>(null) + candidates
        val labels = options.map { dev ->
            if (dev == null) "系统默认" else dev.inputName() + "  ·  " + dev.productName
        }.toTypedArray()
        selecting = AlertDialog.Builder(this).setTitle("选择录音输入")
            .setSingleChoiceItems(labels,options.indexOfFirst { it?.id == preferred?.id }) { d,index ->
                preferred = options[index]
                val selectedMic = preferred
                if (Build.VERSION.SDK_INT >= 28) {
                    val address = selectedMic?.takeIf { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.address
                    prefs.edit().putString("mic",address ?: "").apply()
                }
                route=null
                toast(preferred.label())
                d.dismiss()
                refreshInputs()
            }.setNegativeButton("取消",null).show()
    }

    private fun requestTake() {
        stopPlayer()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            askForTrack()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),100)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        if (code != 100 || isFinishing) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            afterResume { askForTrack() }
        } else {
            AlertDialog.Builder(this).setTitle("需要麦克风权限")
                .setMessage("录音和实时音高需要访问麦克风。你仍可回听或导出已保存的录音。")
                .setPositiveButton("打开设置") { _,_ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))
                }.setNegativeButton("取消",null).show()
        }
    }

    private fun beginTake(data: Intent? = null) {
        if (session!=null || !visible) return
        refreshInputs()
        stopPlayer()
        cursor?.close()
        cursor=null
        route=null
        resumeAt=0L
        monitor.reset(true)
        liveIssue=""
        statusMessage="正在启动…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        session=TakeSession(this,capture,preferred,source,local,{ message ->
            statusMessage=message
            updateStatus()
        },{ input ->
            route=input
            updateStatus()
        },{ frame ->
            monitor.add(frame)
            if (frame.timeMs/100!=(lastFrameMs/100) || lastFrameMs<0) {
                state.text=clock(frame.timeMs)
                liveIssue=if (frame.nearFull) "电平过高，请离麦克风远一点" else ""
                val first=lastFrameMs<0
                lastFrameMs=frame.timeMs
                if (first) syncButtons()
                updateStatus()
            }
        },::finishTake)
        lastFrameMs=-1L
        state.setText(R.string.elapsed_empty)
        state.setTextColor(RED)
        updateStatus()
        syncButtons()
        session?.start(data)
    }

    private var lastFrameMs=-1L

    private fun updateStatus() {
        if (stopping!=null) return
        val problem=liveIssue.ifEmpty { route?.warning.orEmpty() }
        statusLine.text=problem.ifEmpty { statusMessage }
        statusLine.setTextColor(when {
            problem.isNotEmpty() || statusMessage.contains("静音") || statusMessage.contains("未") -> SUN
            else -> SEA
        })
    }

    private fun stopTake(action:EndAction = EndAction.REVIEW) {
        val recording=session ?: return
        if (stopping!=null) return
        stopping=action
        syncButtons()
        statusLine.text=when(action) {
            EndAction.SAVE -> "正在保存…"
            EndAction.RESTART -> "正在重置…"
            EndAction.REVIEW -> "正在准备回听…"
        }
        recording.stop()
    }

    private fun finishTake(file:File?,issue:String?) {
        val action=stopping ?: EndAction.REVIEW
        session=null
        stopping=null
        if (isDestroyed || isFinishing) {
            if (file!=null) {
                if (action==EndAction.SAVE) runCatching { scratch.save(file) }
                else scratch.clear(file)
            }
            return
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (source==Source.CONTROL) { source=Source.SYSTEM; updateSource() }
        refreshInputs()
        if (action==EndAction.RESTART) {
            file?.let(scratch::clear)
            dropPending()
            current=null
            monitor.reset()
            syncButtons()
            if (visible && (!source.requiresCapture || capture.active)) beginTake()
            return
        }
        if (file!=null) acceptDraft(file, action==EndAction.SAVE)
        else {
            syncButtons()
            preview()
        }
        if (issue!=null && visible && issue!="已取消") toast(issue)
    }

    /** Called on the UI thread after the recorder closes both tracks. */
    internal fun acceptDraft(file: File, saveNow: Boolean) {
        require(scratch.contains(file) && session==null)
        dropPending()
        pending=file
        current=file
        if(saveNow) savePending()
        else {
            syncButtons()
            preview()
        }
    }

    private fun findTake(name:String) = pending?.takeIf { it.name==name } ?: File(takes,name)

    private fun dropPending() {
        pending?.let(scratch::clear)
        pending=null
        temporaryMix=null
    }

    private fun savePending() {
        val file=pending?.takeIf { it==current } ?: return
        stopPlayer()
        cursor?.close()
        cursor=null
        val position=resumeAt
        runCatching { scratch.save(file) }.onSuccess { saved ->
            current=saved
            pending=null
            temporaryMix?.let { setMix(saved,it) }
            temporaryMix=null
            toast(if (saved.hasMusic()) "人声和伴奏已保存到录音库" else "人声已保存到录音库")
        }.onFailure {
            toast("保存失败，可重试或导出本段")
        }
        syncButtons()
        preview(if(position>0L) position else -1L)
        resumeAt=position
    }

    private fun resetTake() {
        if(session!=null) {
            stopTake(EndAction.RESTART)
            return
        }
        stopPlayer()
        if (current==pending) dropPending()
        current=null
        route=null
        preview()
        syncButtons()
    }

    private fun toast(s: String) = Toast.makeText(this,s,Toast.LENGTH_LONG).show()
    private fun recordings() = takes.listFiles()?.filter { it.isFile && it.extension=="wav" && !it.name.endsWith(".music.wav") }
        ?.sortedByDescending { it.name }.orEmpty()

    private fun takeDate(file: File): String {
        val n = file.nameWithoutExtension
        return if (n.length < 15) n else
            "${n.substring(4,6)}/${n.substring(6,8)}   ${n.substring(9,11)}:${n.substring(11,13)}:${n.substring(13,15)}"
    }

    private fun takeLength(file: File): String = runCatching {
            RandomAccessFile(file,"r").use {
                it.seek(24)
                val rate = Integer.reverseBytes(it.readInt())
                clock((it.length()-44)*500/rate)
            }
        }.getOrDefault("—")

    private fun title(file: File) = takeDate(file)+"   ·   "+takeLength(file)

    private fun syncButtons() {
        val idle=session==null && !busy && !pendingConsent
        fun View.enable(flag:Boolean) {
            isEnabled=flag
            alpha=if(flag) 1f else .42f
        }
        settings.enable(!busy && !pendingConsent)
        history.enable(idle)
        sourceButton.enable(idle)
        record.enable(!pendingConsent && stopping==null)
        val recording=session!=null && stopping==null && lastFrameMs>=0
        resetKey.enable(recording || (idle && current!=null))
        val canSave=idle && current!=null && current==pending
        saveKey.enable(recording || canSave)
        saveKey.lit=canSave
        for(v in listOf(play,output,mix)) v.enable(idle && current!=null)
        val playing=prepared && player?.isPlaying==true
        play.symbol=if(playing) Symbol.PAUSE else Symbol.PLAY
        play.text=when { playing -> "暂停";player!=null -> "继续"; else -> "回听" }
        play.contentDescription=play.text
        record.symbol=when { busy->Symbol.CANCEL;session!=null->Symbol.STOP;else->Symbol.RECORD }
        record.contentDescription=when { busy->"取消处理";session!=null->"停止录音";else->"开始录音" }
        val canSeek=idle && current!=null
        trackInfo.visibility=if(canSeek) View.VISIBLE else View.GONE
        statusLine.visibility=if(canSeek) View.GONE else View.VISIBLE
        if (idle) {
            if(current==null) {
                statusLine.text="点麦克风开始，唱完再决定是否保存"
                statusLine.setTextColor(SUBTLE)
            }
        } else if (pendingConsent) {
            statusLine.text="请在系统分享面板打开音频"
            statusLine.setTextColor(SUN)
        }
        showSharing()
    }

    private inner class TakeRow: LinearLayout(this@MainActivity) {
        private val date=label("",14f,INK,weight=1f)
        private val length=label("",13f,SUBTLE,gap=4)
        private val track=label("",11f,SEA,true,gap=12)

        init {
            gravity=Gravity.CENTER_VERTICAL
            minimumHeight=dp(52)
            setPadding(dp(20),dp(7),dp(20),dp(7))
            length.typeface=Typeface.MONOSPACE
            track.setPadding(dp(8),dp(4),dp(8),dp(4))
        }

        fun bind(file: File) {
            val dual=file.hasMusic()
            date.text=takeDate(file)
            date.setTextColor(if (file==current) SEA else INK)
            length.text=takeLength(file)
            track.text=if (dual) "双轨" else "人声"
            track.setTextColor(if(dual) SEA else SUBTLE)
            track.background=box(if(dual) 0xff1c3d3c.toInt() else SURFACE,8)
        }
    }

    private fun showTakes() {
        val files=recordings()
        val dialog=AlertDialog.Builder(this).setTitle("录音库  ·  ${files.size}")
            .setNegativeButton("关闭",null)
        if (files.isEmpty()) {
            dialog.setMessage(if(pending!=null) "本段还没保存，点保存后才会出现在这里。" else "唱完点保存，就能在这里找到录音。")
        } else {
            dialog.setAdapter(object:BaseAdapter() {
                override fun getCount()=files.size
                override fun getItem(i:Int)=files[i]
                override fun getItemId(i:Int)=i.toLong()
                override fun getView(i:Int,recycled:View?,parent:ViewGroup): View =
                    ((recycled as? TakeRow) ?: TakeRow()).apply { bind(files[i]) }
            }) { _,i ->
                stopPlayer()
                current=files[i]
                preview()
                syncButtons()
            }
        }
        if(pending!=null && current!=pending) dialog.setNeutralButton("回到未保存片段") { _,_ ->
            stopPlayer()
            current=pending
            preview()
            syncButtons()
        } else if(current!=null) dialog.setNeutralButton("当前录音详情") { _,_ -> showDetails() }
        dialog.show()
    }

    private fun showDetails() {
        val file = current ?: return
        val info = file.related("txt")
        val report = file.report()
        if (scratch.contains(file)) {
            AlertDialog.Builder(this).setTitle("本段详情 · 未保存").setMessage(report)
                .setNeutralButton("导出详情") { _,_ -> export("txt") }
                .setPositiveButton("关闭",null).show()
            return
        }
        AlertDialog.Builder(this).setTitle(title(file)).setMessage(report)
            .setNegativeButton("删除") { _,_ ->
                AlertDialog.Builder(this).setTitle("删除这段录音和详情？").setMessage(title(file))
                    .setPositiveButton("删除") { _,_ ->
                        stopPlayer()
                        if (file.delete()) {
                            info.delete()
                            listOf("music.wav","music.txt","sync","mix").forEach { file.related(it).delete() }
                            prefs.edit().remove(file.name).apply()
                            current = pending ?: recordings().firstOrNull()
                            preview()
                        } else toast("未能删除录音")
                        syncButtons()
                    }.setNegativeButton("取消",null).show()
            }.setNeutralButton("导出详情") { _,_ -> export("txt") }
            .setPositiveButton("关闭",null).show()
    }

    private fun afterResume(action: () -> Unit) {
        if (isDestroyed || isFinishing) return
        if (visible) action() else onResumeAction = action
    }

    private fun updateSource() {
        if(!source.requiresCapture) capture.end()
        sourceButton.lit=source!=Source.MIC
        sourceButton.text=when (source) {
            Source.SYSTEM -> "系统伴奏"
            Source.MIC -> "仅人声"
            Source.LOCAL -> "本地伴奏"
            Source.CONTROL -> "自检"
        }
        sourceButton.contentDescription="选择伴奏 · ${source.title}"
        sourceButton.setTextColor(if(sourceButton.lit) SEA else SUBTLE)
        sourceButton.invalidate()
        prefs.edit().putString("source",source.name).apply()
    }

    private fun chooseSource() {
        val options=Source.entries.filter { Build.VERSION.SDK_INT>=29 || !it.requiresCapture }
            .sortedBy { if(it==Source.SYSTEM) 0 else 1 }
        val labels=options.map { when(it) {
            Source.MIC -> "仅录人声"
            Source.SYSTEM -> "系统伴奏  ·  跟随当前播放"
            Source.LOCAL -> "导入本地伴奏…"
            Source.CONTROL -> "采集自检  ·  6 秒轻噪声"
        } }
        AlertDialog.Builder(this).setTitle("伴奏")
            .setSingleChoiceItems(labels.toTypedArray(),options.indexOf(source)) { d,i ->
                d.dismiss()
                stopPlayer()
                if(options[i]==Source.LOCAL) pickMusic(null)
                else {
                    source=options[i]
                    updateSource()
                    if(source==Source.CONTROL) toast("自检会播放六秒轻噪声，请先调低音量")
                }
            }.setNegativeButton("取消",null).show()
    }

    private fun askForTrack() {
        if (busy || session != null || pendingConsent) return
        if (!source.requiresCapture || capture.active) { beginTake(); return }
        if (Build.VERSION.SDK_INT < 29) return toast("内部音频采集需要 Android 10 或更高版本")
        val intent = runCatching { capture.consentIntent() }.getOrNull()
            ?: return toast("无法启动音频授权，请选择本地伴奏或仅录人声")
        pendingConsent = true
        syncButtons()
        runCatching { startActivityForResult(intent,102) }.onFailure {
            pendingConsent = false
            syncButtons()
            toast("此设备无法请求系统音频授权")
        }
    }

    private fun pickMusic(forTake: File?) {
        importFor = forTake?.name
        val open = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("audio/*")
        runCatching { startActivityForResult(open,103) }.onFailure { toast("无法打开音频文件选择器") }
    }

    private fun importMusic(uri: Uri, forName: String?) {
        val attached = forName?.let(::findTake)
        background("正在导入", { update ->
            if (attached != null) {
                check(attached.isFile && !attached.hasMusic()) { "原录音已变更" }
                BackingImport.decode(this,uri,attached.related("music.wav"),update)
                attached.related("sync").delete()
                attached.related("music.txt").appendText("\n后期导入本地伴奏 · 以起点对齐，可手动调节\n")
                attached
            } else {
                val dir = File(filesDir,"backing").apply { mkdirs() }
                val next = File.createTempFile("import-", ".wav",dir)
                val destination = File(dir,"current.wav")
                try {
                    BackingImport.decode(this,uri,next,update)
                    android.system.Os.rename(next.absolutePath,destination.absolutePath)
                } finally { next.delete() }
                destination
            }
        }) { file ->
            if (attached == null) {
                local = file
                source = Source.LOCAL
                updateSource()
            } else {
                syncButtons()
                if (visible) showMix()
            }
        }
    }

    private fun setMix(file:File,value:MixSettings) {
        if (scratch.contains(file)) temporaryMix=value
        else prefs.edit().putString(file.name,listOf(value.vocal,value.music,value.delayMs).joinToString(",")).apply()
    }

    private fun settings(file: File): MixSettings {
        if (scratch.contains(file)) return temporaryMix ?: MixSettings()
        val stored = prefs.getString(file.name,null)?.split(",")?.mapNotNull { it.toIntOrNull() }
        return if (stored?.size == 3) MixSettings(stored[0],stored[1],stored[2]) else MixSettings()
    }

    private fun showMix() {
        val file = current ?: return
        stopPlayer()
        val hasMusic = file.hasMusic()
        val saved = settings(file)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22),dp(10),dp(22),dp(4))
        }
        fun slider(title: String, from: Int, to: Int, value: Int, unit: String): SeekBar {
            val display = layout.label("",15f,INK,true,top=10)
            val bar = SeekBar(this)
            fun text(n: Int) = "$title    $n$unit"
            bar.max = to-from
            bar.progress = value - from
            display.text = text(value)
            bar.contentDescription = title
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(v: SeekBar, n: Int, user: Boolean) { display.text = text(n+from) }
                override fun onStartTrackingTouch(v: SeekBar) {}
                override fun onStopTrackingTouch(v: SeekBar) {}
            })
            layout.item(bar,height=dp(42))
            return bar
        }
        val v = slider("人声",0,150,saved.vocal,"%")
        val m = if (hasMusic) slider("伴奏",0,150,saved.music,"%") else null
        val shift = if (hasMusic) slider("人声延后", -500,500,saved.delayMs," ms") else null
        if (hasMusic) {
            layout.label("负值让人声提前，正值让人声延后。",12f,MUTED)
            layout.row(10).apply {
                listOf("干声" to 0, "练习" to 20, "欣赏" to 60).forEachIndexed { i,preset ->
                    action(preset.first,1f,if (i==0) 0 else 5) { v.progress=100; m?.progress=preset.second }
                }
            }
        } else layout.label("此录音只有人声，可添加自己有权使用的本地伴奏。",13f,WARM,top=10)
        fun save() {
            setMix(file,MixSettings(v.progress,m?.progress ?: 20,(shift?.progress ?: 500)-500))
        }
        val dialog = AlertDialog.Builder(this).setTitle("混音 · 回听与导出")
            .setView(ScrollView(this).apply { addView(layout) })
            .setPositiveButton("应用") { _,_ -> save() }
            .setNegativeButton("取消",null)
        if (hasMusic) dialog.setNeutralButton("应用并回听") { _,_ -> save(); playOrStop() }
        else dialog.setNeutralButton("添加伴奏") { _,_ -> save(); pickMusic(file) }
        dialog.show()
    }

    private fun chooseExport() {
        val file = current ?: return
        stopPlayer()
        val actions = mutableListOf("原始人声 WAV" to "wav")
        if (file.hasMusic()) actions += "独立伴奏 WAV" to "music.wav"
        actions += "当前混音 WAV" to "mix.wav"
        actions += "音高与频谱视频 MP4" to "mp4"
        actions += "录音详情 TXT" to "txt"
        AlertDialog.Builder(this).setTitle("导出到文件")
            .setItems(actions.map { it.first }.toTypedArray()) { _,i -> export(actions[i].second) }
            .setNegativeButton("取消",null).show()
    }

    private fun export(ext: String) {
        val file = current ?: return
        val name = file.nameWithoutExtension + "." + ext
        val destination = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = when (ext) {
                "mp4" -> "video/mp4"
                "txt" -> "text/plain"
                else -> "audio/wav"
            }
            putExtra(Intent.EXTRA_TITLE,"随唱_$name")
        }
        exportName = name
        runCatching { startActivityForResult(destination,101) }.onFailure { toast("无法打开文件选择器") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode == 102) {
            pendingConsent = false
            syncButtons()
            if (resultCode == RESULT_OK && data != null) {
                afterResume { beginTake(data) }
            } else {
                toast("共享已取消。点左下角可切换到仅人声或本地伴奏。")
            }
            return
        }
        if (requestCode == 103) {
            val target = importFor
            importFor = null
            if (resultCode == RESULT_OK) data?.data?.let { uri -> afterResume { importMusic(uri,target) } }
            return
        }
        if (requestCode != 101) return
        val name = exportName ?: return
        exportName = null
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        afterResume { writeExport(name,uri) }
    }

    private fun writeExport(name: String, uri: Uri) {
        val vocal = findTake(name.substringBefore('.')+".wav")
        val kind = name.substringAfter('.')
        val choice = settings(vocal)
        background(if (kind=="mp4") "合成视频" else "正在导出",{ update ->
            val temps = mutableListOf<File>()
            fun temp(suffix: String) = File.createTempFile("export-",suffix,cacheDir).also { temps.add(it) }
            try {
                val sourceFile = when (kind) {
                    "wav" -> vocal
                    "music.wav" -> vocal.related("music.wav")
                    "txt" -> temp(".txt").apply { writeText(vocal.report()) }
                    "mix.wav" -> temp(".wav").also { AudioMix.render(vocal,it,choice,update) }
                    "mp4" -> {
                        val mix = temp(".wav")
                        AudioMix.render(vocal,mix,choice) { update(it/10) }
                        temp(".mp4").also { out ->
                            PracticeVideo.render(vocal,mix,out) { update(10+it*85/100) }
                        }
                    }
                    else -> error("导出类型无效")
                }
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                sourceFile.inputStream().use { input ->
                    checkNotNull(contentResolver.openOutputStream(uri,"wt")).use { dst -> input.copyTo(dst) }
                }
            } finally { temps.forEach { it.delete() } }
        }) { toast("导出完成") }
    }

    private fun <T> background(message: String, work: ((Int) -> Unit) -> T, done: (T) -> Unit) {
        if (busy || session != null) return
        stopPlayer()
        busy = true
        syncButtons()
        state.text = message
        state.setTextColor(MINT)
        statusLine.text = getString(R.string.cancel_render,message)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        rendering = thread(name="Suichang-Render") {
            var last = -1
            val result = runCatching {
                work { percent ->
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    if (last != percent) {
                        last = percent
                        main.post { if (busy) statusLine.text = getString(R.string.render_progress,message,percent) }
                    }
                }
            }
            main.post {
                if (isDestroyed) return@post
                rendering = null
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                state.text = "准备就绪"
                syncButtons()
                result.fold(done) {
                    val reason = if (it is InterruptedException || it is java.io.InterruptedIOException)
                        "已取消" else it.message ?: "操作失败，原始人声仍保留"
                    toast(reason)
                }
            }
        }
    }


    private val trackProgress = object: Runnable {
        override fun run() {
            val p=player ?: return
            if (!prepared || !p.isPlaying) return
            if (!scrubbing) {
                resumeAt=p.currentPosition.toLong()
                cursor?.seek(resumeAt)
            }
            main.postDelayed(this,30)
        }
    }

    private fun playOrStop() {
        player?.let {
            if (!prepared) return
            if(it.isPlaying) {
                it.pause()
                main.removeCallbacks(trackProgress)
            } else {
                it.start()
                main.post(trackProgress)
            }
            syncButtons()
            return
        }
        val file=current ?: return
        val choice=settings(file)
        if(!file.hasMusic() && choice.vocal==100) return startPlayer(file)
        background("准备混音", { progress ->
            val tmp=File.createTempFile("listen-",".wav",cacheDir)
            try {
                AudioMix.render(file,tmp,choice,progress)
                tmp
            } catch(e:Exception){ tmp.delete(); throw e }
        }) { mixed ->
            if(!visible) mixed.delete() else {
                reviewFile=mixed
                startPlayer(mixed)
            }
        }
    }

    private fun startPlayer(audible: File) {
        val p=MediaPlayer()
        player=p
        try {
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setDataSource(audible.absolutePath)
            p.setOnCompletionListener {
                if (it===player) {
                    cursor?.seek(it.duration.toLong())
                    resumeAt=0
                    stopPlayer()
                }
            }
            p.setOnErrorListener { mp,_,_ ->
                if(mp===player) { stopPlayer(); toast("无法回听此录音") }
                true
            }
            p.setOnPreparedListener {
                if (it===player && visible && session==null) {
                    prepared=true
                    if(resumeAt>=it.duration-50) resumeAt=0
                    if(resumeAt>0) it.seekTo(resumeAt,MediaPlayer.SEEK_CLOSEST)
                    it.start()
                    syncButtons()
                    main.post(trackProgress)
                }
            }
            p.prepareAsync()
            syncButtons()
        } catch (_:Exception) {
            stopPlayer()
            toast("无法打开录音")
        }
    }

    private fun stopPlayer() {
        main.removeCallbacks(trackProgress)
        main.removeCallbacks(flushSeek)
        scrubbing=false
        prepared=false
        player?.release()
        player=null
        reviewFile?.delete()
        reviewFile=null
        syncButtons()
    }

    override fun onDestroy() {
        cursor?.close()
        capture.end()
        rendering?.interrupt()
        if (isFinishing) dropPending()
        super.onDestroy()
    }
}
