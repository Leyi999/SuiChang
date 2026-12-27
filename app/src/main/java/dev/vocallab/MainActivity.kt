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
    private var session: TakeSession? = null
    private var source = Source.MIC
    private var local: File? = null
    private var cursor: VocalCursor? = null
    private var reviewFile: File? = null
    private var busy = false
    private var pendingConsent = false
    private var onResumeAction: (() -> Unit)? = null
    private var importFor: String? = null
    private val prefs by lazy { getSharedPreferences("practice", MODE_PRIVATE) }
    private lateinit var sourceButton: TextView
    private lateinit var songStatus: TextView
    private lateinit var mix: TextView
    private lateinit var scroller: ScrollView
    private var rendering: Thread? = null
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
        scroller = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        root.item(scroller,height=0,weight=1f)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16),dp(14),dp(16),dp(12))
        }
        scroller.addView(content, FrameLayout.LayoutParams(MATCH_PARENT,WRAP_CONTENT,Gravity.CENTER_HORIZONTAL))
        with(content) {
            row().apply {
                label("随唱",25f,INK,true)
                label("  /  练习室",14f,MUTED,weight=1f)
                state = label("准备就绪",13f,MINT,true)
            }
            column(true).apply {
                row().apply {
                    label("伴奏来源",13f,MUTED,weight=1f)
                    sourceButton = action("仅录人声 ▾",1.65f) { chooseSource() }
                }
                songStatus = label("选播放器或本地伴奏，即可分轨练习",12f,MUTED,top=6)
                row(12).apply {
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
                item(monitor,6,height=dp(269))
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
                selected = label("停止后自动保存原始人声",13f,MUTED,top=6)
                progression = SeekBar(this@MainActivity).apply {
                    max = 1000
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                            if (user) player?.let { it.seekTo((it.duration.toLong()*value/1000).toInt()) }
                        }
                        override fun onStartTrackingTouch(bar: SeekBar) { resetChart(); cursor?.seek() }
                        override fun onStopTrackingTouch(bar: SeekBar) { resetChart(); cursor?.seek() }
                    })
                }
                item(progression,top=4,height=dp(40))
                progression.visibility = View.GONE
                row(10).apply {
                    play = action("回听",1f) { playOrStop() }
                    mix = action("混音",1f,8) { showMix() }
                    details = action("详情",1f,8) { showDetails() }
                    output = action("导出",1f,8) { chooseExport() }
                }
            }
            label("音高与频谱只分析麦克风轨。录音时请保持随唱在前台。",12f,MUTED,top=12)
        }
        val bottomBar = root.column(true).apply {
            background = box(MIDNIGHT,0)
            setPadding(dp(16),dp(6),dp(16),dp(10))
            (layoutParams as LinearLayout.LayoutParams).topMargin = 0
        }
        record = bottomBar.action("开始录音") {
            if (busy) rendering?.interrupt() else if (session != null) stopTake() else requestTake()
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
        importFor = savedInstanceState?.getString("importFor")
        local = File(filesDir,"backing/current.wav").takeIf { it.isFile }
        source = Source.entries.find { it.name == prefs.getString("source","") } ?: Source.MIC
        if (source == Source.LOCAL && local == null) source = Source.MIC
        if (source == Source.CONTROL) source = Source.MIC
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
    }

    override fun onSaveInstanceState(state: Bundle) {
        super.onSaveInstanceState(state)
        state.putString("take",current?.name)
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
                val selectedMic = preferred
                if (Build.VERSION.SDK_INT >= 28) {
                    val address = selectedMic?.takeIf { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }?.address
                    prefs.edit().putString("mic",address ?: "").apply()
                }
                resetRoute()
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
        if (session != null || !visible) return
        refreshInputs()
        stopPlayer()
        scroller.smoothScrollTo(0,0)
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
        session = TakeSession(this, preferred,source,local,{ message ->
            songStatus.text = message
            songStatus.setTextColor(if (message.contains("静音") || message.contains("未")) WARM else MINT)
        }, { route ->
            actual.text = route.actual
            actual.setTextColor(if (route.warning.isEmpty()) MINT else WARM)
            routeMessage.setTextColor(if (route.warning.isEmpty()) MUTED else WARM)
            routeMessage.text = route.warning.ifEmpty { route.details }
            sampleFormat.text = route.format
        },::updateFrame,::finishTake)
        syncButtons()
        session?.start(data)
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
        session?.stop()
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
            songStatus.text = if (file.hasMusic()) "已保存人声与伴奏 · 可独立调节音量"
                else if (source == Source.MIC) "已保存原始人声"
                else "已保存人声 · 无有效伴奏，请查看录音详情"
            songStatus.setTextColor(if (source == Source.MIC || file.hasMusic()) MINT else WARM)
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
    private fun recordings() = takes.listFiles()?.filter { it.isFile && it.extension=="wav" && !it.name.endsWith(".music.wav") }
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
        val idle = session == null && !busy && !pendingConsent
        fun TextView.enable(flag: Boolean) {
            isEnabled = flag
            alpha = if (flag) 1f else .45f
        }
        choice.enable(idle)
        sourceButton.enable(idle)
        if (session == null) record.enable(!pendingConsent)
        for (v in listOf(play,history,details,output,mix)) v.enable(idle && current != null)
        selected.text = current?.let { takeLabel(it) } ?: "完成后可回听、混音和导出视频"
        play.text = if (player != null) "停止回听" else "回听"
    }

    private fun showTakes() {
        val files = recordings()
        AlertDialog.Builder(this).setTitle("本机录音")
            .setSingleChoiceItems(files.map { takeLabel(it) }.toTypedArray(),files.indexOf(current)) { dialog,index ->
                stopPlayer()
                current = files[index]
                syncButtons()
                dialog.dismiss()
            }.setNegativeButton("关闭",null).show()
    }

    private fun showDetails() {
        val file = current ?: return
        val info = File(takes,file.nameWithoutExtension+".txt")
        val report = file.report()
        AlertDialog.Builder(this).setTitle(title(file)).setMessage(report)
            .setNegativeButton("删除") { _,_ ->
                AlertDialog.Builder(this).setTitle("删除这段录音和详情？").setMessage(title(file))
                    .setPositiveButton("删除") { _,_ ->
                        stopPlayer()
                        if (file.delete()) {
                            info.delete()
                            listOf("music.wav","music.txt","sync","mix").forEach { file.related(it).delete() }
                            prefs.edit().remove(file.name).apply()
                            current = recordings().firstOrNull()
                        } else toast("未能删除录音")
                        syncButtons()
                    }.setNegativeButton("取消",null).show()
            }.setNeutralButton("导出详情") { _,_ -> export("txt") }
            .setPositiveButton("关闭",null).show()
    }


    private fun takeLabel(file: File) = title(file) + (if (file.hasMusic()) "   ·   双轨" else "   ·   人声")

    private fun resetChart() {
        monitor.reset()
        lastText = -200
        note.text = "—"
        hz.setText(R.string.frequency_empty)
        tuning.text = "— 音分"
        elapsed.setText(R.string.elapsed_empty)
        meter.text = getString(R.string.meter,"—","—")
        warning.visibility = View.GONE
    }

    private fun afterResume(action: () -> Unit) {
        if (isDestroyed || isFinishing) return
        if (visible) action() else onResumeAction = action
    }

    private fun updateSource() {
        sourceButton.text = getString(R.string.choice,source.title)
        songStatus.setTextColor(MUTED)
        songStatus.text = when (source) {
            Source.MIC -> "可选播放器或导入伴奏，分轨练习"
            Source.CONTROL -> "系统音频自检 · 轻噪声 6 秒，请调低音量"
            Source.LOCAL -> "录音时从头播放导入的本地伴奏"
            else -> "先播放获准录制的音乐，授权时请打开系统音频"
        }
        prefs.edit().putString("source", source.name).apply()
    }

    private fun chooseSource() {
        val options = Source.entries.filter { Build.VERSION.SDK_INT >= 29 || it.target == null }
        val labels = options.map {
            when (it) {
                Source.MIC -> "仅录人声"
                Source.LOCAL -> "导入本地伴奏…"
                Source.CONTROL -> "采集自检  ·  6 秒轻噪声"
                else -> it.title
            }
        }
        AlertDialog.Builder(this).setTitle("选择伴奏来源")
            .setSingleChoiceItems(labels.toTypedArray(),options.indexOf(source)) { d,i ->
                d.dismiss()
                stopPlayer()
                if (options[i] == Source.LOCAL) pickMusic(null)
                else { source = options[i]; updateSource() }
            }.setNegativeButton("取消",null).show()
    }

    private fun askForTrack() {
        if (busy || session != null || pendingConsent) return
        if (source.target == null) { beginTake(); return }
        if (Build.VERSION.SDK_INT < 29) return toast("内部音频采集需要 Android 10 或更高版本")
        val intent = runCatching { PlaybackCapture(this).consentIntent() }.getOrNull()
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
        val attached = forName?.let { File(takes,it) }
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

    private fun settings(file: File): MixSettings {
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
            val value = listOf(v.progress,m?.progress ?: 20,(shift?.progress ?: 500)-500)
            prefs.edit().putString(file.name,value.joinToString(",")).apply()
        }
        val dialog = AlertDialog.Builder(this).setTitle("混音 · 回听与导出")
            .setView(ScrollView(this).apply { addView(layout) })
            .setPositiveButton("保存") { _,_ -> save() }
            .setNegativeButton("取消",null)
        if (hasMusic) dialog.setNeutralButton("保存并回听") { _,_ -> save(); playOrStop() }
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
                songStatus.setTextColor(WARM)
                songStatus.text = "已取消系统分享，可改选仅录人声或本地伴奏"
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
        val vocal = File(takes,name.substringBefore('.')+".wav")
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
        record.text = getString(R.string.cancel_render,message)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        rendering = thread(name="Suichang-Render") {
            var last = -1
            val result = runCatching {
                work { percent ->
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    if (last != percent) {
                        last = percent
                        main.post { if (busy) record.text = getString(R.string.render_progress,message,percent) }
                    }
                }
            }
            main.post {
                if (isDestroyed) return@post
                rendering = null
                busy = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                state.text = "准备就绪"
                record.text = "开始录音"
                syncButtons()
                result.fold(done) {
                    val reason = if (it is InterruptedException || it is java.io.InterruptedIOException)
                        "已取消" else it.message ?: "操作失败，原始人声仍保留"
                    toast(reason)
                }
            }
        }
    }

    private val trackProgress = object : Runnable {
        override fun run() {
            val p = player ?: return
            val ms = p.currentPosition
            progression.progress = (ms * 1000L / maxOf(p.duration,1)).toInt()
            cursor?.show(ms)
            main.postDelayed(this,40)
        }
    }

    private fun playOrStop() {
        if (player != null) { stopPlayer(); return }
        val file = current ?: return
        val choice = settings(file)
        if (!file.hasMusic() && choice.vocal == 100) return startPlayer(file,file)
        background("准备混音", { progress ->
            val tmp = File.createTempFile("listen-",".wav",cacheDir)
            try {
                AudioMix.render(file,tmp,choice,progress)
                tmp
            } catch (e: Exception) { tmp.delete(); throw e }
        }) { mixed ->
            if (!visible) mixed.delete() else {
                reviewFile = mixed
                startPlayer(file,mixed)
            }
        }
    }

    private fun startPlayer(file: File, audible: File) {
        val p = MediaPlayer()
        player = p
        try {
            p.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            p.setDataSource(audible.absolutePath)
            p.setOnCompletionListener { if (it === player) stopPlayer() }
            p.setOnErrorListener { mp,_,_ ->
                if (mp === player) { stopPlayer(); toast("无法回听此录音") }
                true
            }
            p.setOnPreparedListener {
                if (it === player && visible && session == null) {
                    resetChart()
                    monitorTitle.text = "回放 · 人声音高"
                    cursor = VocalCursor(file,::updateFrame)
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
        cursor?.close()
        cursor = null
        reviewFile?.delete()
        reviewFile = null
        progression.visibility = View.GONE
        syncButtons()
    }

    override fun onDestroy() {
        rendering?.interrupt()
        super.onDestroy()
    }
}
