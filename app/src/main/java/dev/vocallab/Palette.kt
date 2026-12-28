package dev.vocallab

/** Shared by the live desk, review and the off-screen MP4 renderer. */
internal const val DESK = 0xff101113.toInt()
internal const val PANEL = 0xff191a1e.toInt()
internal const val SURFACE = 0xff292b30.toInt()
internal const val EDGE = 0xff41444b.toInt()
internal const val STEEL = 0xff686d76.toInt()
internal const val SUBTLE = 0xffa4a9b2.toInt()
internal const val SILVER = 0xffc8cdd5.toInt()
internal const val INK = 0xffe8ebf0.toInt()
internal const val BRIGHT = 0xfff7f9fc.toInt()
internal const val RED = 0xffff182e.toInt()
// Extra luminance for small type on graphite.
internal const val ALERT = 0xffff8490.toInt()
internal const val PLAYHEAD = 0xcaff182e.toInt()

/** One lookup table for the spectrogram, its legend and exported video. */
internal object SpectrogramPalette {
    private val colors = IntArray(101).apply {
        // Reserve the blue range for weak and medium partials, before silver highlights.
        val stops = listOf(
            0 to DESK,
            25 to 0xff294c65.toInt(),
            68 to 0xff9eb5c8.toInt(),
            82 to SILVER,
            100 to 0xfffff3da.toInt()
        )
        for ((start, end) in stops.zipWithNext()) {
            val (lo, a) = start
            val (hi, b) = end
            val span = hi - lo
            for (level in lo..hi) {
                fun channel(shift: Int): Int {
                    val left = (a ushr shift) and 255
                    val right = (b ushr shift) and 255
                    return (left * (hi - level) + right * (level - lo) + span / 2) / span
                }
                this[level] = (255 shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
            }
        }
    }

    operator fun get(level: Int): Int = colors[level]
}
