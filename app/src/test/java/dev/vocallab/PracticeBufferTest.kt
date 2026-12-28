package dev.vocallab

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PracticeBufferTest {
    @get:Rule val temp=TemporaryFolder()

    private fun draft(buffer:PracticeBuffer):File {
        buffer.dir.mkdirs()
        return File(buffer.dir,"test.wav").apply {
            writeBytes(ByteArray(64) { it.toByte() })
            related("txt").writeText("voice")
            related("music.txt").writeText("audio")
            related("music.wav").writeBytes(ByteArray(80))
            related("sync").writeText("clock")
        }
    }

    @Test fun onlyExplicitSavePublishesBothTracksWithTheirReportsAndTiming() {
        val library=temp.newFolder()
        val buf=PracticeBuffer(temp.newFolder(),library)
        val take=draft(buf)
        val all=buf.dir.listFiles()!!.associate { it.name to it.readBytes() }
        assertEquals(0,library.list()!!.size)
        val saved=buf.save(take)
        assertEquals(library,saved.parentFile)
        assertTrue(saved.hasMusic())
        for ((name,data) in all) assertArrayEquals(data,File(library,name).readBytes())
        assertEquals(0,buf.dir.list()!!.size)
        assertThrows(IllegalArgumentException::class.java) { buf.clear(saved) }
        assertTrue(saved.exists())
    }

    @Test fun resetAndColdStartOnlyTouchScratchFiles() {
        val library=temp.newFolder()
        val old=File(library,"test.wav").apply { writeText("keep") }
        val buf=PracticeBuffer(temp.newFolder(),library)
        buf.clear(draft(buf))
        assertEquals(0,buf.dir.list()!!.size)
        draft(buf)
        File(buf.dir,"orphan.part").writeText("discard")
        buf.discardStale()
        assertEquals(0,buf.dir.list()!!.size)
        assertEquals("keep",old.readText())
    }

    @Test fun collisionRollsBackEveryNewFileAndLeavesTheDraftPlayable() {
        val library=temp.newFolder()
        val old=File(library,"test.wav").apply { writeText("keep") }
        val buf=PracticeBuffer(temp.newFolder(),library)
        val take=draft(buf)
        assertThrows(IllegalStateException::class.java) { buf.save(take) }
        assertEquals(listOf("test.wav"),library.list()!!.toList())
        assertEquals("keep",old.readText())
        assertEquals(5,buf.dir.list()!!.size)
        assertTrue(take.hasMusic())
        assertEquals(64L,take.length())
    }

    @Test fun updateCanResumeFinishedTakeWithoutPublishingIt() {
        val library=temp.newFolder()
        val buffer=PracticeBuffer(temp.newFolder(),library)
        val pending=draft(buffer)
        val partial=File(buffer.dir,"new.part").apply { writeText("not ready") }
        assertNull(buffer.resumeAfterUpdate(pending.lastModified()-1))
        assertEquals(pending, buffer.resumeAfterUpdate(pending.lastModified()))
        assertTrue(pending.isFile && pending.hasMusic() && pending.related("sync").isFile)
        assertFalse(partial.exists())
        assertEquals(0,library.list()!!.size)
        buffer.clear(pending)
        assertNull(buffer.resumeAfterUpdate(Long.MAX_VALUE))
    }

    @Test fun canSaveDryVoiceAlone() {
        val buf=PracticeBuffer(temp.newFolder(),temp.newFolder())
        buf.dir.mkdirs()
        val dry=File(buf.dir,"dry.wav").apply { writeBytes(ByteArray(64)) }
        val result=buf.save(dry)
        assertEquals(64L,result.length())
        assertFalse(result.hasMusic())
    }
}
