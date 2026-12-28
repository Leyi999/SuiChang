package dev.vocallab

import java.io.File
import java.nio.file.Files

/**
 * A pending take is never part of the library. The dry WAV is its publication
 * marker: create it last so partial, failed saves cannot appear in the list.
 * Use moves, as the device can reject hard links across cache and files.
 * A failed publication must leave the pending tracks available to retry.
 */
internal class PracticeBuffer(cache:File, private val library:File) {
    val dir=File(cache,"practice")
    private val extensions=listOf("music.wav","music.txt","sync","txt","wav")
    fun contains(file:File?)=file!=null && file.parentFile==dir

    fun clear(file: File) {
        require(contains(file))
        for(ext in extensions) file.related(ext).delete()
    }

    fun save(file:File):File {
        check(contains(file) && file.length()>44) { "临时录音已失效" }
        check(library.isDirectory || library.mkdirs())
        val result=File(library,file.name)
        val moved=mutableListOf<Pair<File, File>>()
        try {
            for(ext in extensions) {
                val from=file.related(ext)
                if(ext!="wav" && !from.isFile) continue
                val to=result.related(ext)
                check(!to.exists()) { "录音文件名重复" }
                Files.move(from.toPath(),to.toPath())
                moved.add(Pair(from,to))
            }
        } catch(e:Exception) {
            for ((from,to) in moved.asReversed()) {
                try { Files.move(to.toPath(),from.toPath()) }
                catch(rollback:Exception) { e.addSuppressed(rollback) }
            }
            throw e
        }
        return result
    }

    /** An APK update can kill the process while a finished take is still open.
     * Reuse its cache files once, without publishing or copying them to the library. */
    fun resumeAfterUpdate(installed: Long): File? {
        val files = dir.listFiles() ?: return null
        val take = files.filter {
            it.isFile && it.extension=="wav" && !it.name.endsWith(".music.wav") &&
                it.length()>44 && it.lastModified()<=installed && it.related("txt").isFile
        }.maxByOrNull { it.lastModified() } ?: return null
        val keep = extensions.map { take.related(it) }.toSet()
        files.filter { it.isFile && it !in keep }.forEach { it.delete() }
        return take
    }

    /** An ordinary cold start does not restore unsaved audio. */
    fun discardStale() {
        dir.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
    }
}
