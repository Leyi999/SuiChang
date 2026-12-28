package dev.vocallab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class SpectrogramPaletteTest {
    @Test fun everyLevelIsOpaqueAndBrighterThanTheLast() {
        fun linear(channel: Int): Double {
            val s = channel / 255.0
            return if (s <= .04045) s / 12.92 else ((s + .055) / 1.055).pow(2.4)
        }
        var previous = -1.0
        for (level in 0..100) {
            val color = SpectrogramPalette[level]
            assertEquals(255, color ushr 24)
            val luminance = .2126 * linear((color ushr 16) and 255) +
                .7152 * linear((color ushr 8) and 255) + .0722 * linear(color and 255)
            assertTrue("Brightness reversal or duplicate at $level", luminance > previous)
            previous = luminance
        }
    }

    @Test fun quietPartialsUseBlueAndStrongHighlightsTurnWarm() {
        assertEquals(DESK, SpectrogramPalette[0])
        assertEquals(0xff294c65.toInt(), SpectrogramPalette[25])
        assertEquals(0xff9eb5c8.toInt(), SpectrogramPalette[68])
        assertEquals(SILVER, SpectrogramPalette[82])
        assertEquals(0xfffff3da.toInt(), SpectrogramPalette[100])
    }
}
