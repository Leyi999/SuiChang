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
    private val audio by lazy { getSystemService(AudioManager::class.java)!! }
    private val takes by lazy { File(filesDir, "takes") }
    private val main = Handler(Looper.getMainLooper())
    private var candidates = emptyList<AudioDeviceInfo>()
    private var preferred: AudioDeviceInfo? = null
    private var session: MicRecorder? = null
    private var player: MediaPlayer? = null
    private var current: File? = null
    private var exportName: String? = null
    private var visible = false
    private var selecting: AlertDialog? = null
    private var lastText = -200L
    private lateinit var state: TextView
    private lateinit var choice: TextView
    private lateinit var actual: TextView
    private lateinit var routeMessage: TextView
    private lateinit var sampleFormat: TextView
    private lateinit var note: TextView
    private lateinit var hz: TextView
    private lateinit var tuning: TextView
    private lateinit var meter: TextView
    private lateinit var warning: TextView
    private lateinit var elapsed: TextView
    private lateinit var record: TextView
    private lateinit var monitor: Monitor
    private lateinit var monitorTitle: TextView
    private lateinit var play: TextView
    private lateinit var output: TextView
    private lateinit var history: TextView
    private lateinit var details: TextView
    private lateinit var selected: TextView
    private lateinit var progression: SeekBar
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

    private fun LinearLayout.column(card: Boolean = false, gap: Int = 0) = LinearLayout(this@MainActivity).also {
        it.orientation = LinearLayout.VERTICAL
        if (card) {
            it.background = box(PANEL,20)
            it.setPadding(dp(16),dp(14),dp(16),dp(14))
            item(it,12)
        } else item(it,width=0,weight=1f,gap=gap)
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

    private fun drawUi() {
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        val root = LinearLayout(this).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MIDNIGHT)
        }
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(safe.left,safe.top,safe.right,safe.bottom)
                insets
            }
        }
        val scroller = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        root.item(scroller,height=0,weight=1f)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16),dp(14),dp(16),dp(12))
        }
        scroller.addView(content, FrameLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT,Gravity.CENTER_HORIZONTAL))
        with(content) {
            row().apply {
                label("VocalLab",25f,INK,true,weight=1f)
                state = label("准备就绪",13f,MINT,true)
            }
            column(true).apply {
                row().apply {
                    column().apply {
                        label("请求输入",12f,MUTED)
                        choice = action("系统默认 ▾",top=6) { chooseInput() }
                        choice.setAutoSizeTextTypeUniformWithConfiguration(12,15,1,android.util.TypedValue.COMPLEX_UNIT_SP)
                        choice.maxLines = 1
                    }
                    column(gap=12).apply {
                        label("实际输入",12f,MUTED)
                        actual = label("录音后显示",15f,MINT,true,top=6)
                        actual.minHeight = dp(48)
                        actual.gravity = Gravity.CENTER_VERTICAL
                    }
                }
                routeMessage = label("可选择麦克风，录音时会核对实际输入",12f,MUTED,top=9)
            }
            column(true).apply {
                row().apply {
                    monitorTitle = label("实时音高",14f,INK,true,weight=1f)
                    elapsed = label("00:00",15f,MUTED)
                    elapsed.typeface = Typeface.MONOSPACE
                }
                row(5).apply {
                    note = label("—",40f,MINT,true,weight=1f)
                    column(gap=6).apply {
                        hz = label(getString(R.string.frequency_empty),17f,INK,true)
                        tuning = label("— 音分",13f,MUTED,top=2)
                        hz.gravity = Gravity.END
                        tuning.gravity = Gravity.END
                    }
                }
                monitor = Monitor(this@MainActivity)
                item(monitor,6,height=dp(181))
                meter = label(getString(R.string.meter,"—","—"),12f,MUTED,top=7)
                warning = label("连续接近满幅，请离麦克风远一点",13f,CORAL,true,top=5)
                warning.visibility = View.GONE
                sampleFormat = label(getString(R.string.format_empty),12f,MUTED,top=6)
            }
            column(true).apply {
                row().apply {
                    label("练习录音",16f,INK,true,weight=1f)
                    history = action("全部录音") { showTakes() }
                }
                selected = label("停止后保存麦克风单轨，不含播放器伴奏",13f,MUTED,top=6)
                progression = SeekBar(this@MainActivity).apply {
                    max = 1000
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                            if (user) player?.let { it.seekTo((it.duration.toLong()*value/1000).toInt()) }
                        }
                        override fun onStartTrackingTouch(bar: SeekBar) {}
                        override fun onStopTrackingTouch(bar: SeekBar) {}
                    })
                }
                item(progression,top=4,height=dp(40))
                progression.visibility = View.GONE
                row(10).apply {
                    play = action("回听",1f) { playOrStop() }
                    details = action("录音详情",1f,8) { showDetails() }
                    output = action("导出 WAV",1f,8) { export("wav") }
                }
            }
            label("仅保存麦克风单轨，不含独立伴奏。切到后台会停止并保存。",12f,MUTED,top=12)
        }
        val bottomBar = root.column(true).apply {
            background = box(MIDNIGHT,0)
            setPadding(dp(16),dp(6),dp(16),dp(10))
            (layoutParams as LinearLayout.LayoutParams).topMargin = 0
        }
        record = bottomBar.action("开始录音") {
            if (session != null) stopTake() else requestTake()
        }
        record.minHeight = dp(54)
        record.textSize = 17f
        record.fill(MINT,MIDNIGHT)
        root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val w = minOf(v.width - v.paddingLeft - v.paddingRight,dp(610))
            if (w > 0 && w != content.layoutParams.width) {
                content.layoutParams = content.layoutParams.apply { width = w }
                bottomBar.layoutParams = bottomBar.layoutParams.apply { width = w }
            }
        }
        setContentView(root)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        drawUi()
        current = savedInstanceState?.getString("take")?.let { File(takes,it) }?.takeIf { it.isFile }
            ?: recordings().firstOrNull()
        exportName = savedInstanceState?.getString("export")
        val id = savedInstanceState?.getInt("preferred")
        preferred = inputs().firstOrNull { it.id == id }
        refreshInputs()
        syncButtons()
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString("take",current?.name)
        state.putString("export",exportName)
        state.putInt("preferred",preferred?.id ?: -1)
    }

    override fun onStart() {
        super.onStart()
        visible = true
        audio.registerAudioDeviceCallback(deviceEvents,main)
        refreshInputs()
    }

    override fun onStop() {
        visible = false
        audio.unregisterAudioDeviceCallback(deviceEvents)
        selecting?.dismiss()
        stopTake()
        stopPlayer()
        super.onStop()
    }

    private fun inputs() = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .filter { it.isSource && (it.isUsbMic() || it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC ||
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET) }
        .sortedBy { if (it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) 0 else 1 }

    private fun refreshInputs() {
        val new = inputs()
        if (new.map { it.id } != candidates.map { it.id }) selecting?.dismiss()
        candidates = new
        if (session != null) return
        val missing = preferred != null && new.none { it.id == preferred?.id }
        if (missing) preferred = null
        choice.text = getString(R.string.choice,preferred.label())
        if (missing) resetRoute()
        if (actual.text == "录音后显示") {
            routeMessage.setTextColor(if (missing) WARM else MUTED)
            routeMessage.text = when {
                missing -> "所选设备已断开，下次使用系统默认"
                new.any { it.isUsbMic() } -> "已发现 USB 输入，可切换到内置麦进行对比"
                else -> "未发现 USB 输入 · 可在插入耳机后选择"
            }
        }
    }

    private fun resetRoute() {
        actual.text = "录音后显示"
        actual.setTextColor(MUTED)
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
                resetRoute()
                d.dismiss()
                refreshInputs()
            }.setNegativeButton("取消",null).show()
    }

    private fun requestTake() {
        stopPlayer()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            beginTake()
        else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO),100)
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code,permissions,results)
        if (code != 100 || isFinishing) return
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (visible) beginTake()
        } else {
            AlertDialog.Builder(this).setTitle("需要麦克风权限")
                .setMessage("录音和实时音高需要访问麦克风。你仍可回听或导出已保存的录音。")
                .setPositiveButton("打开设置") { _,_ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:$packageName")))
                }.setNegativeButton("取消",null).show()
        }
    }

    private fun beginTake() {
        if (session != null || !visible) return
        refreshInputs()
        stopPlayer()
        monitor.reset()
        lastText = -200
        elapsed.setText(R.string.elapsed_empty)
        note.text = "—"
        hz.text = getString(R.string.frequency_empty)
        tuning.text = "— 音分"
        meter.text = getString(R.string.meter,"—","—")
        warning.visibility = View.GONE
        actual.text = "正在检测"
        state.text = "录音中"
        state.setTextColor(CORAL)
        monitorTitle.text = "实时音高"
        routeMessage.text = "正在核对输入设备"
        routeMessage.setTextColor(MUTED)
        sampleFormat.text = "正在启动麦克风"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        record.text = "停止并保存"
        record.fill(CORAL,MIDNIGHT)
        session = MicRecorder(takes,preferred,{ route ->
            actual.text = route.actual
            actual.setTextColor(if (route.warning.isEmpty()) MINT else WARM)
            routeMessage.setTextColor(if (route.warning.isEmpty()) MUTED else WARM)
            routeMessage.text = route.warning.ifEmpty { route.details }
            sampleFormat.text = route.format
        },::updateFrame,::finishTake)
        syncButtons()
        session?.start()
    }

    private fun updateFrame(frame: VoiceAnalysis.Frame) {
        monitor.add(frame)
        if (frame.timeMs - lastText < 95) return
        lastText = frame.timeMs
        elapsed.text = clock(frame.timeMs)
        meter.text = getString(R.string.meter,db(frame.peakDb),db(frame.rmsDb))
        warning.visibility = if (frame.nearFull) View.VISIBLE else View.GONE
        if (frame.hz > 0) {
            note.text = VoiceAnalysis.note(VoiceAnalysis.midi(frame.hz).roundToInt())
            hz.text = getString(R.string.frequency,decimal(frame.hz))
            val cents = VoiceAnalysis.cents(frame.hz)
            tuning.text = getString(R.string.cents,if (cents > 0) "+$cents" else cents.toString())
        } else {
            note.text = "—"
            hz.text = getString(R.string.frequency_empty)
            tuning.text = "— 音分"
        }
    }

    private fun stopTake() {
        if (session == null) return
        session?.requestStop()
        record.isEnabled = false
        record.text = "正在保存…"
    }

    private fun finishTake(file: File?, issue: String?) {
        session = null
        if (isDestroyed) return
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        record.isEnabled = true
        record.text = "开始录音"
        record.fill(MINT,MIDNIGHT)
        state.text = if (file == null) "录音结束" else "已保存"
        state.setTextColor(if (issue != null) WARM else MINT)
        monitorTitle.text = if (file == null) "实时音高" else "上次录音 · 末段"
        if (file != null) {
            current = file
            routeMessage.text = getString(R.string.previous,routeMessage.text)
        } else {
            resetRoute()
            sampleFormat.text = getString(R.string.format_empty)
        }
        refreshInputs()
        syncButtons()
        if (issue != null) toast(issue)
    }

    private fun toast(s: String) = Toast.makeText(this,s,Toast.LENGTH_LONG).show()
    private fun recordings() = takes.listFiles()?.filter { it.isFile && it.extension=="wav" }
        ?.sortedByDescending { it.name }.orEmpty()

    private fun title(file: File): String {
        val n = file.nameWithoutExtension
        val duration = runCatching {
            RandomAccessFile(file,"r").use {
                it.seek(24)
                val rate = Integer.reverseBytes(it.readInt())
                clock((it.length()-44)*500/rate)
            }
        }.getOrDefault("—")
        return if (n.length < 15) n else
            "${n.substring(4,6)}/${n.substring(6,8)}   ${n.substring(9,11)}:${n.substring(11,13)}:${n.substring(13,15)}    ·    $duration"
    }

    private fun syncButtons() {
        val idle = session == null
        fun TextView.enable(flag: Boolean) {
            isEnabled = flag
            alpha = if (flag) 1f else .45f
        }
        choice.enable(idle)
        for (v in listOf(play,history,details,output)) v.enable(idle && current != null)
        selected.text = current?.let { title(it) } ?: "停止后保存麦克风单轨，不含播放器伴奏"
        play.text = if (player != null) "停止回听" else "回听"
    }

    private fun showTakes() {
        val files = recordings()
        AlertDialog.Builder(this).setTitle("本机录音")
            .setSingleChoiceItems(files.map { title(it) }.toTypedArray(),files.indexOf(current)) { dialog,index ->
                stopPlayer()
                current = files[index]
                syncButtons()
                dialog.dismiss()
            }.setNegativeButton("关闭",null).show()
    }

    private fun showDetails() {
        val file = current ?: return
        val info = File(takes,file.nameWithoutExtension+".txt")
        val report = runCatching { info.readText() }.getOrDefault("没有找到路由记录")
        AlertDialog.Builder(this).setTitle(title(file)).setMessage(report)
            .setNegativeButton("删除") { _,_ ->
                AlertDialog.Builder(this).setTitle("删除这段录音和详情？").setMessage(title(file))
                    .setPositiveButton("删除") { _,_ ->
                        stopPlayer()
                        if (file.delete()) {
                            info.delete()
                            current = recordings().firstOrNull()
                        } else toast("未能删除录音")
                        syncButtons()
                    }.setNegativeButton("取消",null).show()
            }.setNeutralButton("导出详情") { _,_ -> export("txt") }
            .setPositiveButton("关闭",null).show()
    }

    private fun export(ext: String) {
        val file = current ?: return
        val name = file.nameWithoutExtension + "." + ext
        if (!File(takes,name).isFile) { toast("文件不存在"); return }
        val destination = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (ext=="wav") "audio/wav" else "text/plain"
            putExtra(Intent.EXTRA_TITLE,"VocalLab_$name")
        }
        exportName = name
        runCatching { startActivityForResult(destination,101) }.onFailure { toast("无法打开文件选择器") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode != 101) return
        val source = exportName?.let { File(takes,it) } ?: return
        exportName = null
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        thread(name="VocalLab-Export") {
            val result = runCatching {
                source.inputStream().use { input ->
                    checkNotNull(contentResolver.openOutputStream(uri,"wt")).use { input.copyTo(it) }
                }
            }
            main.post { toast(if (result.isSuccess) "已导出" else "导出失败，本机录音仍保留") }
        }
    }

    private val trackProgress = object : Runnable {
        override fun run() {
            val p = player ?: return
            progression.progress = (p.currentPosition * 1000L / maxOf(p.duration,1)).toInt()
            main.postDelayed(this,200)
        }
    }

    private fun playOrStop() {
        if (player != null) { stopPlayer(); return }
        val file = current ?: return
        val p = MediaPlayer()
        player = p
        try {
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setDataSource(file.absolutePath)
            p.setOnCompletionListener { if (it === player) stopPlayer() }
            p.setOnErrorListener { mp,_,_ ->
                if (mp === player) { stopPlayer(); toast("无法回听此录音") }
                true
            }
            p.setOnPreparedListener {
                if (it === player && visible && session == null) {
                    it.start()
                    progression.visibility = View.VISIBLE
                    main.post(trackProgress)
                }
            }
            p.prepareAsync()
            syncButtons()
        } catch (_: Exception) {
            stopPlayer()
            toast("无法打开录音")
        }
    }

    private fun stopPlayer() {
        main.removeCallbacks(trackProgress)
        player?.release()
        player = null
        progression.visibility = View.GONE
        syncButtons()
    }
}
