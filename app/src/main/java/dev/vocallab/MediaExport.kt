package dev.vocallab

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import java.io.File
import java.io.InterruptedIOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal enum class ExportKind(val label: String, val suffix: String, val mime: String) {
    VIDEO("视频", "mp4", "video/mp4"),
    MIX("音频", "wav", "audio/wav"),
    VOCAL("人声", "wav", "audio/wav"),
    IMPORTED("原音", "wav", "audio/wav"),
    SYSTEM("系统伴奏", "wav", "audio/wav"),
    LOCAL("本地伴奏", "wav", "audio/wav"),
    DETAILS("录音详情", "txt", "text/plain");

    val folder: String get() = when (this) {
        VIDEO -> Environment.DIRECTORY_DCIM
        DETAILS -> Environment.DIRECTORY_DOWNLOADS
        else -> Environment.DIRECTORY_MUSIC
    }

    fun fileName(time: Date): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(time)
        return "随唱_${label}_$stamp.$suffix"
    }

    companion object {
        fun choices(vocal: File): List<ExportKind> = buildList {
            add(VIDEO)
            add(MIX)
            add(if (vocal.isImported()) IMPORTED else VOCAL)
            if (vocal.hasMusic()) {
                val local = runCatching {
                    vocal.related("music.txt").useLines { lines -> lines.any { "本地伴奏" in it } }
                }.getOrDefault(false)
                add(if (local) LOCAL else SYSTEM)
            }
        }
    }
}

/** A published copy survives closing the chooser or discarding the private draft. */
internal data class SharedExport(val kind: ExportKind, val uri: Uri) {
    fun shareIntent(): Intent = Intent(Intent.ACTION_SEND).apply {
        type = kind.mime
        putExtra(Intent.EXTRA_STREAM,uri)
        clipData = ClipData.newRawUri(kind.label,uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
}

/** Render privately, publish one complete file, then hand its read-only URI to the chooser. */
internal object MediaExport {
    fun render(context: Context, vocal: File, kind: ExportKind, choice: MixSettings,
               waterfall: Boolean, options: SpectrumOptions = SpectrumOptions(), progress: (Int) -> Unit): SharedExport {
        val temps = mutableListOf<File>()
        fun temp(suffix: String) = File.createTempFile("export-",suffix,context.cacheDir).also { temps.add(it) }
        try {
            val file = when (kind) {
                ExportKind.VOCAL, ExportKind.IMPORTED -> vocal
                ExportKind.SYSTEM, ExportKind.LOCAL -> vocal.related("music.wav")
                ExportKind.DETAILS -> temp(".txt").apply { writeText(vocal.report()) }
                ExportKind.MIX -> temp(".wav").also { out ->
                    AudioMix.render(vocal,out,choice) { progress(it*90/100) }
                }
                ExportKind.VIDEO -> {
                    val mix = temp(".wav")
                    AudioMix.render(vocal,mix,choice) { progress(it/10) }
                    temp(".mp4").also { out ->
                        PracticeVideo.render(vocal,mix,out,waterfall,options) { progress(10+it*80/100) }
                    }
                }
            }
            val base = if (kind==ExportKind.MIX || kind==ExportKind.VIDEO) 90 else 0
            return publish(context,kind,file) { progress(base+it*(100-base)/100) }
        } finally {
            temps.forEach { it.delete() }
        }
    }

    fun publish(context: Context, kind: ExportKind, file: File, progress: (Int) -> Unit = {}): SharedExport {
        val size = file.length()
        check(size>0L) { "没有可导出的内容" }
        val name = kind.fileName(Date())
        fun copyTo(output: OutputStream) {
            var total = 0L
            var last = -1
            val block = ByteArray(128*1024)
            file.inputStream().use { input ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    val count = input.read(block)
                    if (count<0) break
                    output.write(block,0,count)
                    total+=count
                    val percent = (total*100/size).toInt().coerceAtMost(100)
                    if (last!=percent) { progress(percent); last=percent }
                }
            }
            check(total==size) { "文件写入不完整，请重新导出" }
        }
        if (Build.VERSION.SDK_INT<29) return legacy(context,kind,name,::copyTo)

        val resolver = context.contentResolver
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val collection = when (kind) {
            ExportKind.VIDEO -> MediaStore.Video.Media.getContentUri(volume)
            ExportKind.DETAILS -> MediaStore.Downloads.getContentUri(volume)
            else -> MediaStore.Audio.Media.getContentUri(volume)
        }
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME,name)
            put(MediaColumns.MIME_TYPE,kind.mime)
            put(MediaColumns.RELATIVE_PATH,"${kind.folder}/随唱/")
            put(MediaColumns.IS_PENDING,1)
            if (kind==ExportKind.VIDEO) put(MediaColumns.DATE_TAKEN,System.currentTimeMillis())
        }
        val uri = checkNotNull(resolver.insert(collection,values)) { "无法创建导出文件" }
        try {
            checkNotNull(resolver.openOutputStream(uri,"w")) { "无法写入导出文件" }.use(::copyTo)
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val ready = ContentValues().apply { put(MediaColumns.IS_PENDING,0) }
            check(resolver.update(uri,ready,null,null)==1) { "媒体库未能保存文件" }
            return SharedExport(kind,uri)
        } catch (e: Throwable) {
            runCatching { resolver.delete(uri,null,null) }
            throw e
        }
    }

    /** Android 8–9 has no IS_PENDING. Use a hidden temporary file until copying finishes. */
    @Suppress("DEPRECATION")
    private fun legacy(context: Context, kind: ExportKind, name: String, copy: (OutputStream) -> Unit): SharedExport {
        val folder = File(Environment.getExternalStoragePublicDirectory(kind.folder),"随唱")
        check(folder.isDirectory || folder.mkdirs()) { "无法创建随唱文件夹" }
        val temp = File.createTempFile(".suichang-", ".part", folder)
        val file = File(folder,name)
        try {
            temp.outputStream().use(copy)
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            java.nio.file.Files.move(temp.toPath(),file.toPath())
        } finally {
            temp.delete()
        }
        val scanned = CountDownLatch(1)
        var uri: Uri? = null
        MediaScannerConnection.scanFile(context,arrayOf(file.path),arrayOf(kind.mime)) { _, result ->
            uri=result
            scanned.countDown()
        }
        check(scanned.await(20,TimeUnit.SECONDS)) { "文件已保存，媒体库仍在扫描" }
        return SharedExport(kind,checkNotNull(uri) { "文件已保存，媒体库暂时无法分享" })
    }
}
