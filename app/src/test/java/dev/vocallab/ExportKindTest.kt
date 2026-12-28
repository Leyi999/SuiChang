package dev.vocallab

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Date

class ExportKindTest {
    @get:Rule val temp=TemporaryFolder()

    @Test fun userFacingSourcesOnly() {
        assertEquals(setOf("系统伴奏","仅录人声","本地伴奏"),Source.entries.map { it.title }.toSet())
    }

    @Test fun videoPrecedesMixAndVocalWithoutAnEmptyBackingOrDiagnostics() {
        val dry=temp.newFile("take.wav")
        dry.related("music.wav").writeBytes(ByteArray(44))
        assertEquals(listOf(ExportKind.VIDEO,ExportKind.MIX,ExportKind.VOCAL),ExportKind.choices(dry))
    }

    @Test fun backingLabelFollowsTheTakeEvenAfterChangingSource() {
        val dry=temp.newFile("take.wav")
        dry.related("music.wav").writeBytes(ByteArray(64))
        assertEquals(listOf("视频","音频","人声","系统伴奏"),ExportKind.choices(dry).map { it.label })
        dry.related("music.txt").writeText("系统伴奏静音\n后期导入本地伴奏 · 以起点对齐")
        assertEquals(ExportKind.LOCAL,ExportKind.choices(dry).last())
    }

    @Test fun importedPrimaryIsNeverAdvertisedAsIsolatedVocals() {
        val file=temp.newFile("20261227_233000_777_import_123.wav")
        assertEquals("导入",file.trackLabel())
        assertEquals(listOf("视频","音频","原音"),ExportKind.choices(file).map { it.label })
        file.related("music.wav").writeBytes(ByteArray(64))
        file.related("music.txt").writeText("后期导入本地伴奏")
        assertEquals(listOf("视频","音频","原音","本地伴奏"),ExportKind.choices(file).map { it.label })
    }

    @Test fun timestampsAndTypesGiveSeparateShareableNames() {
        val stamp=Date(1234567890123L)
        val names=ExportKind.entries.map { it.fileName(stamp) }
        assertEquals(names.size,names.toSet().size)
        for (kind in ExportKind.entries) {
            val name=kind.fileName(stamp)
            assertTrue(name.startsWith("随唱_${kind.label}_"))
            assertTrue(name.endsWith("_123.${kind.suffix}"))
            assertNotEquals(name,kind.fileName(Date(stamp.time+1)))
        }
    }
}
